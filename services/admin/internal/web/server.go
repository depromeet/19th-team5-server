// Package web serves the admin pages. It renders every page on the server from
// what core returns and keeps the operators' sessions in memory.
package web

import (
	"bytes"
	"cmp"
	"context"
	"crypto/rand"
	"embed"
	"errors"
	"log/slog"
	"net/http"
	"net/url"
	"strconv"
	"strings"

	"github.com/depromeet/19th-team5-server/services/admin/internal/core"
)

const (
	homePath = "/rooms"

	// nip.io is not a public suffix, so other hosts under it count as the same
	// site and SameSite cookies do not stop them from framing these pages.
	contentSecurityPolicy = "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self'; font-src 'self'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'"

	unknownOutcome = "처리 결과를 확인하지 못했습니다. 페이지를 새로고침해 반영 여부를 확인해 주세요."
)

//go:embed static
var staticFiles embed.FS

// server handles the requests of every page.
type server struct {
	core     *core.Client
	logger   *slog.Logger
	sessions sessionStore
	mux      *http.ServeMux
}

// NewHandler returns the handler of the admin pages.
func NewHandler(client *core.Client, logger *slog.Logger) http.Handler {
	s := &server{
		core:     client,
		logger:   logger,
		sessions: sessionStore{sessions: map[string]*session{}},
		mux:      http.NewServeMux(),
	}

	s.mux.Handle("GET /static/", newStaticHandler())
	s.mux.Handle("GET /{$}", http.RedirectHandler(homePath, http.StatusSeeOther))
	s.mux.HandleFunc("GET /login", s.showLogin)
	s.mux.HandleFunc("POST /login", s.login)
	s.mux.HandleFunc("POST /logout", s.logout)

	s.page("GET /rooms", s.listRooms)
	s.page("POST /rooms", s.createRoom)
	s.page("GET /rooms/{id}", s.showRoom)
	s.page("POST /rooms/{id}/start", s.startRoom)
	s.page("POST /rooms/{id}/cancel", s.cancelRoom)
	s.page("POST /rooms/{id}/compensate", s.compensateRoom)
	s.page("GET /members", s.listMembers)
	s.page("POST /members/search", s.searchMembers)
	s.page("GET /members/{id}", s.showMember)
	s.page("POST /members/{id}/adjust-tickets", s.adjustTickets)
	s.page("POST /members/{id}/cancel-warning", s.cancelWarning)
	s.page("POST /members/{id}/lift-restriction", s.liftRestriction)
	s.page("GET /notices", s.listNotices)
	s.page("POST /notices", s.createNotice)
	s.page("POST /notices/{id}", s.updateNotice)
	s.page("POST /notices/{id}/delete", s.deleteNotice)
	s.page("GET /chat", s.listChat)
	s.page("POST /chat/search", s.searchChat)
	s.page("POST /chat/{id}/delete", s.deleteChat)
	s.page("GET /audit-logs", s.listAuditLogs)

	var csrf http.CrossOriginProtection
	h := csrf.Handler(s.mux)
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Security-Policy", contentSecurityPolicy)
		h.ServeHTTP(w, r)
	})
}

// newStaticHandler serves the embedded files. They have no modification time,
// so an ETag of this process lets browsers keep them until the next restart.
func newStaticHandler() http.Handler {
	etag := strconv.Quote(rand.Text())
	files := http.FileServerFS(staticFiles)
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		cache := "no-cache"
		if strings.HasPrefix(r.URL.Path, "/static/fonts/") {
			// A changed font gets a new name.
			cache = "public, max-age=31536000, immutable"
		}
		w.Header().Set("Cache-Control", cache)
		w.Header().Set("ETag", etag)
		files.ServeHTTP(w, r)
	})
}

// pageFunc handles a request of a signed-in operator. An error it returns is
// from core and has not been answered yet.
type pageFunc func(w http.ResponseWriter, r *http.Request, sess *session) error

// page registers a handler that requires a signed-in operator.
func (s *server) page(pattern string, h pageFunc) {
	s.mux.HandleFunc(pattern, func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		sess := s.sessions.find(r)
		if sess == nil {
			reason := ""
			if _, err := r.Cookie(sessionCookieName); err == nil { // if NO error
				reason = "expired"
			}
			s.redirectToLogin(w, r, reason)
			return
		}
		if err := h(w, r, sess); err != nil {
			s.fail(w, r, sess, err)
		}
	})
}

// fail answers a request that could not load its page.
func (s *server) fail(w http.ResponseWriter, r *http.Request, sess *session, err error) {
	e, answered := errors.AsType[*core.Error](err)
	switch {
	case errors.Is(err, core.ErrSignedOut):
		s.endSession(w, r, sess)
		s.redirectToLogin(w, r, "expired")
	case errors.Is(err, core.ErrNotAdmin):
		s.endSession(w, r, sess)
		s.redirectToLogin(w, r, "forbidden")
	case answered && e.Status == http.StatusNotFound:
		title, text, link := "페이지를 찾을 수 없습니다", "요청한 정보를 찾을 수 없습니다.", "목록으로"
		switch listPath(r.URL.Path) {
		case "/rooms":
			title, text, link = "면접방을 찾을 수 없습니다", "존재하지 않거나 삭제된 면접방입니다.", "면접방 목록으로"
		case "/members":
			title, text, link = "회원을 찾을 수 없습니다", "존재하지 않거나 탈퇴한 회원입니다.", "회원 목록으로"
		}
		s.render(w, sess, http.StatusNotFound, "message", view{Title: title, Data: message{
			Text: text,
			Back: listPath(r.URL.Path),
			Link: link,
		}})
	default:
		s.logger.ErrorContext(r.Context(), "load page failed", "path", r.URL.Path, "err", err)
		text := "잠시 후 다시 시도해 주세요."
		if e, ok := errors.AsType[*changeError](err); ok {
			text = e.message
		}
		s.render(w, sess, http.StatusBadGateway, "message", view{Title: "불러오지 못했습니다", Data: message{
			Text: text,
			Back: pageURL(r, ""),
			Link: "다시 시도",
		}})
	}
}

// changeError reports that the page could not be loaded again after a change
// failed with message.
type changeError struct {
	message string
	err     error
}

func (e *changeError) Error() string { return e.err.Error() }
func (e *changeError) Unwrap() error { return e.err }

// message is the data of a page that only tells something.
type message struct {
	Text, Back, Link string
}

// loadError splits the error of a list into a message to show in place of the
// list and an error that the whole page fails with.
func (s *server) loadError(ctx context.Context, err error) (string, error) {
	if err == nil { // if NO error
		return "", nil
	}
	if errors.Is(err, core.ErrSignedOut) || errors.Is(err, core.ErrNotAdmin) {
		return "", err
	}
	if e, ok := errors.AsType[*core.Error](err); ok && e.Status == http.StatusBadRequest {
		return "검색 조건을 다시 확인해 주세요.", nil
	}
	s.logger.ErrorContext(ctx, "load list failed", "err", err)
	return "목록을 불러오지 못했습니다. 잠시 후 다시 시도해 주세요.", nil
}

// failure is a rejected or unanswered change. The page is shown again with the
// dialog open and its values filled in.
type failure struct {
	dialog  string
	message string
	form    url.Values
	shown   bool
}

// finish answers a request for a change that returned err. On success it
// redirects to the page that the form was on. Otherwise it calls show, which
// renders that page with the failure.
func (s *server) finish(w http.ResponseWriter, r *http.Request, sess *session, err error, dialog, done string, show func(f *failure) error) error {
	if err == nil { // if NO error
		sess.setFlash(done)
		http.Redirect(w, r, pageURL(r, ""), http.StatusSeeOther) //nolint:gosec // The path is one of this server's.
		return nil
	}
	if errors.Is(err, core.ErrSignedOut) || errors.Is(err, core.ErrNotAdmin) {
		return err
	}
	f := &failure{dialog: dialog, message: unknownOutcome, form: r.PostForm}
	if e, ok := errors.AsType[*core.Error](err); ok && e.Status < http.StatusInternalServerError {
		f.message = e.Detail
	} else {
		s.logger.ErrorContext(r.Context(), "change failed", "path", r.URL.Path, "err", err)
	}
	if err := show(f); err != nil {
		return &changeError{message: f.message, err: err}
	}
	return nil
}

func (s *server) showLogin(w http.ResponseWriter, r *http.Request) {
	notice := map[string]string{
		"expired":   "로그인이 만료되었습니다. 다시 로그인하면 보던 화면으로 돌아갑니다.",
		"forbidden": "운영자 권한이 없어 로그아웃되었습니다.",
	}[r.FormValue("reason")]
	s.renderLogin(w, http.StatusOK, loginForm{Return: r.FormValue("return"), Notice: notice})
}

type loginForm struct {
	Email, Return, Notice, Error string
}

func (s *server) renderLogin(w http.ResponseWriter, status int, f loginForm) {
	s.render(w, nil, status, "login", view{Title: "로그인", Data: f})
}

func (s *server) login(w http.ResponseWriter, r *http.Request) {
	form := loginForm{Email: strings.TrimSpace(r.PostFormValue("email")), Return: r.PostFormValue("return")}
	o, err := s.core.Login(r.Context(), form.Email, r.PostFormValue("password"))
	if err != nil {
		status := http.StatusBadGateway
		form.Error = "로그인에 실패했습니다. 잠시 후 다시 시도해 주세요."
		if errors.Is(err, core.ErrNotAdmin) {
			status, form.Error = http.StatusForbidden, "운영자 계정이 아닙니다."
		} else if e, ok := errors.AsType[*core.Error](err); ok && e.Status < http.StatusInternalServerError {
			status, form.Error = e.Status, e.Detail
		} else {
			s.logger.ErrorContext(r.Context(), "sign-in failed", "err", err)
		}
		s.renderLogin(w, status, form)
		return
	}
	if old := s.sessions.find(r); old != nil {
		s.endSession(w, r, old)
	}
	http.SetCookie(w, s.sessions.create(o))
	http.Redirect(w, r, s.returnPath(form.Return), http.StatusSeeOther)
}

func (s *server) logout(w http.ResponseWriter, r *http.Request) {
	if sess := s.sessions.find(r); sess != nil {
		s.endSession(w, r, sess)
	}
	http.Redirect(w, r, "/login", http.StatusSeeOther)
}

// endSession signs out of this server even if core cannot be reached.
func (s *server) endSession(w http.ResponseWriter, r *http.Request, sess *session) {
	s.sessions.remove(sess)
	http.SetCookie(w, sessionCookie("", -1))
	if err := sess.operator.Logout(r.Context()); err != nil {
		s.logger.WarnContext(r.Context(), "core sign-out failed", "err", err)
	}
}

func (s *server) redirectToLogin(w http.ResponseWriter, r *http.Request, reason string) {
	q := url.Values{"return": {pageURL(r, "")}}
	if reason != "" {
		q.Set("reason", reason)
	}
	http.Redirect(w, r, "/login?"+q.Encode(), http.StatusSeeOther)
}

// pageURL returns the page that r is for, which is r itself or the page with
// the form that r submits, with suffix added to its path. Forms keep the query
// of their page, so that it survives a change.
func pageURL(r *http.Request, suffix string) string {
	return (&url.URL{Path: pagePath(r) + suffix, RawQuery: r.URL.RawQuery}).String()
}

func pagePath(r *http.Request) string {
	path := listPath(r.URL.Path)
	if path == "/rooms" || path == "/members" {
		path = strings.TrimSuffix(path+"/"+r.PathValue("id"), "/")
	}
	return path
}

// listPath returns the first segment of path, which is the page of its menu.
func listPath(path string) string {
	first, _, _ := strings.Cut(strings.TrimPrefix(path, "/"), "/")
	return "/" + first
}

// returnPath returns target if it is a page of this server and the home page
// otherwise, so that a crafted link cannot send an operator elsewhere.
func (s *server) returnPath(target string) string {
	u, err := url.Parse(target)
	if err != nil || u.IsAbs() || u.Host != "" {
		return homePath
	}
	_, pattern := s.mux.Handler(&http.Request{Method: http.MethodGet, URL: u})
	switch pattern {
	case "", "GET /{$}", "GET /login", "GET /static/":
		return homePath
	}
	return u.RequestURI()
}

func (s *server) render(w http.ResponseWriter, sess *session, status int, name string, v view) {
	if sess != nil {
		v.Operator = cmp.Or(sess.operator.Name(), noNickname)
		v.Flash = sess.takeFlash()
	}
	var b bytes.Buffer
	if err := pages[name].ExecuteTemplate(&b, "layout", v); err != nil {
		s.logger.Error("render page failed", "page", name, "err", err)
		http.Error(w, http.StatusText(http.StatusInternalServerError), http.StatusInternalServerError)
		return
	}
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	w.WriteHeader(status)
	// It fails only if the browser is gone.
	_, _ = b.WriteTo(w)
}

// pathID returns the ID in the path of r. A malformed ID names nothing, so the
// error is the one core gives for an unknown ID.
func pathID(r *http.Request) (int64, error) {
	id, err := strconv.ParseInt(r.PathValue("id"), 10, 64)
	if err != nil {
		return 0, &core.Error{Status: http.StatusNotFound}
	}
	return id, nil
}

// multiline returns a text area's value with the line breaks that core accepts.
// Browsers submit CRLF.
func multiline(r *http.Request, name string) string {
	return strings.ReplaceAll(r.PostFormValue(name), "\r\n", "\n")
}
