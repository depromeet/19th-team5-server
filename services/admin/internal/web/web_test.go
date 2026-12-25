package web

import (
	"encoding/json/v2"
	"fmt"
	"io"
	"log/slog"
	"maps"
	"net/http"
	"net/http/httptest"
	"net/url"
	"regexp"
	"strings"
	"sync"
	"testing"

	"github.com/depromeet/19th-team5-server/services/admin/internal/core"
	"github.com/google/go-cmp/cmp"
	"github.com/google/go-cmp/cmp/cmpopts"
)

// fakeCore answers with fixed responses and records the changes it is asked for.
type fakeCore struct {
	t         *testing.T
	mu        sync.Mutex
	responses map[string]response
	requests  []change
}

// change is a request to the admin API with its decoded body.
type change struct {
	Route string
	Body  any
}

// mustChange returns the change written as "POST /admin/... {JSON}".
func mustChange(t *testing.T, s string) change {
	t.Helper()
	i := strings.Index(s, "{")
	c := change{Route: strings.TrimSpace(s[:i])}
	if err := json.Unmarshal([]byte(s[i:]), &c.Body); err != nil {
		t.Fatalf("malformed body in %q: %v", s, err)
	}
	return c
}

type response struct {
	status int
	body   string
}

func (f *fakeCore) respond(route string, status int, body string) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.responses[route] = response{status, body}
}

// received returns the requests to the admin API since the last call, except
// GET requests.
func (f *fakeCore) received() []change {
	f.mu.Lock()
	defer f.mu.Unlock()
	got := f.requests
	f.requests = nil
	return got
}

func (f *fakeCore) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	f.mu.Lock()
	defer f.mu.Unlock()
	route := r.Method + " " + strings.TrimPrefix(r.URL.Path, "/api/v1")
	if r.Method != http.MethodGet && strings.Contains(route, "/admin/") {
		c := change{Route: route}
		if r.ContentLength != 0 {
			if err := json.UnmarshalRead(r.Body, &c.Body); err != nil {
				f.t.Errorf("%s has a malformed body: %v", route, err)
			}
		}
		f.requests = append(f.requests, c)
	}
	resp, ok := f.responses[route]
	if !ok {
		resp = response{http.StatusNotFound, `{"code":"NOT_FOUND","detail":"없음"}`}
	}
	if resp.status == 0 { // The connection breaks before an answer.
		panic(http.ErrAbortHandler)
	}
	if strings.HasPrefix(route, "POST /auth/") {
		http.SetCookie(w, &http.Cookie{Name: "refresh_token", Value: "r", MaxAge: 3600, Secure: true, HttpOnly: true, SameSite: http.SameSiteStrictMode})
	}
	w.WriteHeader(resp.status)
	// The client notices a response that is cut off.
	_, _ = io.WriteString(w, resp.body)
}

const (
	memberJSON = `{"memberId":7,"nickname":"모카","email":"mocha@example.com","role":"MEMBER","status":"RESTRICTED","createdAt":"2026-12-01T03:00:00Z",
		"warningCount":2,"restrictedUntil":"2026-12-31T02:11:00Z","ticketBalance":1,"auditLogCount":3}`
	seatsJSON = `"seats":{"INTERVIEWEE":{"total":2,"reserved":1},"INTERVIEWER":{"total":2,"reserved":1}}`
	emptyPage = `{"items":[],"nextPageToken":null}`
)

// client is a browser that is signed in to the server under test.
type client struct {
	t       *testing.T
	handler http.Handler
	cookie  *http.Cookie
}

func newServer(t *testing.T) (*fakeCore, *client) {
	t.Helper()
	f := &fakeCore{t: t, responses: map[string]response{}}
	f.respond("POST /auth/login", http.StatusOK, `{"accessToken":"a"}`)
	f.respond("POST /auth/logout", http.StatusNoContent, "")
	f.respond("GET /members/me", http.StatusOK, `{"nickname":"운영1","role":"ADMIN"}`)
	srv := httptest.NewServer(f)
	t.Cleanup(srv.Close)
	return f, &client{t: t, handler: NewHandler(core.NewClient(srv.URL), slog.New(slog.NewTextHandler(io.Discard, nil)))}
}

func newSignedIn(t *testing.T) (*fakeCore, *client) {
	t.Helper()
	f, c := newServer(t)
	if err := c.post("/login", url.Values{"email": {"admin@example.com"}, "password": {"pw"}}).redirect("/rooms"); err != nil {
		t.Fatal(err)
	}
	return f, c
}

func (c *client) get(target string) result {
	c.t.Helper()
	return c.do(httptest.NewRequestWithContext(c.t.Context(), http.MethodGet, target, nil))
}

func (c *client) post(target string, form url.Values) result {
	c.t.Helper()
	r := httptest.NewRequestWithContext(c.t.Context(), http.MethodPost, target, strings.NewReader(form.Encode()))
	r.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	return c.do(r)
}

func (c *client) do(r *http.Request) result {
	c.t.Helper()
	if c.cookie != nil {
		r.AddCookie(c.cookie)
	}
	w := httptest.NewRecorder()
	c.handler.ServeHTTP(w, r)
	for _, line := range w.Header().Values("Set-Cookie") {
		cookie, err := http.ParseSetCookie(line)
		if err != nil {
			c.t.Fatalf("server set a malformed cookie %q: %v", line, err)
		}
		c.cookie = cookie
		if cookie.MaxAge < 0 {
			c.cookie = nil
		}
	}
	return result{request: r.Method + " " + r.URL.String(), status: w.Code, header: w.Header(), html: w.Body.String()}
}

var (
	tags   = regexp.MustCompile(`<[^>]*>`)
	spaces = regexp.MustCompile(`\s+`)
)

// textOf returns the text of an HTML page on one line.
func textOf(html string) string {
	return spaces.ReplaceAllString(tags.ReplaceAllString(html, " "), " ")
}

// result is the response to a request of the client.
type result struct {
	request string
	status  int
	header  http.Header
	html    string
}

// redirect returns an error unless the response is a redirect to want.
func (r result) redirect(want string) error {
	if got := r.header.Get("Location"); r.status != http.StatusSeeOther || got != want {
		return fmt.Errorf("%s = %d to %q, want 303 to %q", r.request, r.status, got, want)
	}
	return nil
}

// page returns an error unless the response has the status and every part in
// its text or its HTML.
func (r result) page(status int, parts ...string) error {
	if r.status != status {
		return fmt.Errorf("%s = %d, want %d:\n%s", r.request, r.status, status, r.html)
	}
	text := textOf(r.html)
	for _, part := range parts {
		if !strings.Contains(text, part) && !strings.Contains(r.html, part) {
			return fmt.Errorf("%s does not contain %q:\n%s", r.request, part, r.html)
		}
	}
	return nil
}

func TestLoginSetsSessionCookie(t *testing.T) {
	_, c := newSignedIn(t)
	got := c.cookie
	if got.Value == "" || got.MaxAge < 3590 {
		t.Errorf("cookie value = %q, Max-Age = %d, want a value for about 3600", got.Value, got.MaxAge)
	}
	want := &http.Cookie{Name: "__Host-admin_session", Path: "/", Secure: true, HttpOnly: true, SameSite: http.SameSiteLaxMode}
	if diff := cmp.Diff(want, got, cmpopts.IgnoreFields(http.Cookie{}, "Value", "MaxAge", "Raw")); diff != "" {
		t.Errorf("cookie mismatch (-want +got):\n%s", diff)
	}
}

func TestLoginAgainEndsOldSession(t *testing.T) {
	_, c := newSignedIn(t)
	old := c.cookie
	c.post("/login", url.Values{"email": {"admin@example.com"}, "password": {"pw"}})
	if c.cookie.Value == old.Value {
		t.Error("signing in again kept the session ID")
	}
	c.cookie = old
	if err := c.get("/chat").redirect("/login?reason=expired&return=%2Fchat"); err != nil {
		t.Error(err)
	}
}

func TestLoginRejected(t *testing.T) {
	tests := []struct {
		name          string
		route         string
		resp          response
		wantStatus    int
		wantOnTheForm string
	}{
		{
			name: "wrong_password", route: "POST /auth/login", resp: response{401, `{"detail":"이메일 또는 비밀번호가 올바르지 않습니다."}`},
			wantStatus: http.StatusUnauthorized, wantOnTheForm: "이메일 또는 비밀번호가 올바르지 않습니다.",
		},
		{
			name: "not_an_operator", route: "GET /members/me", resp: response{200, `{"role":"MEMBER"}`},
			wantStatus: http.StatusForbidden, wantOnTheForm: "운영자 계정이 아닙니다.",
		},
		{
			name: "core_down", route: "POST /auth/login",
			wantStatus: http.StatusBadGateway, wantOnTheForm: "로그인에 실패했습니다.",
		},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			f, c := newServer(t)
			f.respond(tt.route, tt.resp.status, tt.resp.body)
			resp := c.post("/login", url.Values{"email": {"a@example.com"}, "return": {"/chat"}})
			if err := resp.page(tt.wantStatus, tt.wantOnTheForm, `value="a@example.com"`, `value="/chat"`); err != nil {
				t.Error(err)
			}
			if c.cookie != nil {
				t.Errorf("got cookie %v, want none", c.cookie)
			}
		})
	}
}

func TestReturnAfterLogin(t *testing.T) {
	tests := []struct{ name, target, want string }{
		{"page", "/members/7?tab=tickets", "/members/7?tab=tickets"},
		{"absolute_url", "https://evil.example/rooms", "/rooms"},
		{"other_host", "//evil.example/chat", "/rooms"},
		{"login", "/login", "/rooms"},
		{"change", "/rooms/1/cancel", "/rooms"},
		{"malformed", "/%zz", "/rooms"},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			_, c := newServer(t)
			if err := c.post("/login", url.Values{"return": {tt.target}}).redirect(tt.want); err != nil {
				t.Error(err)
			}
		})
	}
}

func TestSignedOut(t *testing.T) {
	_, c := newServer(t)
	if err := c.get("/").redirect("/rooms"); err != nil {
		t.Error(err)
	}
	if err := c.get("/members?status=ACTIVE").redirect("/login?return=%2Fmembers%3Fstatus%3DACTIVE"); err != nil {
		t.Error(err)
	}
	if err := c.post("/members/7/cancel-warning?tab=tickets", nil).redirect("/login?return=%2Fmembers%2F7%3Ftab%3Dtickets"); err != nil {
		t.Error(err)
	}
	if err := c.get("/login?reason=expired").page(http.StatusOK, "로그인이 만료되었습니다."); err != nil {
		t.Error(err)
	}
}

func TestLogout(t *testing.T) {
	f, c := newSignedIn(t)
	f.respond("POST /auth/logout", http.StatusInternalServerError, "")
	old := c.cookie
	if err := c.post("/logout", nil).redirect("/login"); err != nil {
		t.Error(err)
	}
	if c.cookie != nil {
		t.Error("the session cookie is still set after signing out")
	}
	c.cookie = old
	if err := c.get("/rooms").redirect("/login?reason=expired&return=%2Frooms"); err != nil {
		t.Error(err)
	}
}

func TestSessionLost(t *testing.T) {
	tests := []struct {
		name   string
		status int
		want   string
	}{
		{"tokens_refused", http.StatusUnauthorized, "/login?reason=expired&return=%2Fnotices"},
		{"role_revoked", http.StatusForbidden, "/login?reason=forbidden&return=%2Fnotices"},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			f, c := newSignedIn(t)
			f.respond("GET /notices", tt.status, "{}")
			f.respond("POST /admin/notices", tt.status, "{}")
			f.respond("POST /auth/reissue", http.StatusUnauthorized, "{}")
			signedIn := c.cookie
			if err := c.post("/notices", nil).redirect(tt.want); err != nil {
				t.Error(err)
			}
			c.cookie = signedIn
			if err := c.post("/login", nil).redirect("/rooms"); err != nil {
				t.Error(err)
			}
			if err := c.get("/notices").redirect(tt.want); err != nil {
				t.Error(err)
			}
			if c.cookie != nil {
				t.Error("the session cookie is still set")
			}
		})
	}
}

func TestSessionExpires(t *testing.T) {
	st := sessionStore{sessions: map[string]*session{}}
	expired := &core.Operator{} // Its sign-in ended at the zero time.
	r := httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/", nil)
	r.AddCookie(st.create(expired))
	if st.find(r) != nil {
		t.Error("find() returned an expired session")
	}
	st.create(expired)
	st.create(expired)
	if got := len(st.sessions); got != 1 {
		t.Errorf("the store has %d sessions, want only the latest", got)
	}
}

func TestHeaders(t *testing.T) {
	_, c := newSignedIn(t)
	h := c.get("/rooms").header
	if got := h.Get("Cache-Control"); got != "no-store" {
		t.Errorf("Cache-Control = %q, want no-store", got)
	}
	if got := h.Get("Content-Security-Policy"); !strings.Contains(got, "frame-ancestors 'none'") {
		t.Errorf("Content-Security-Policy = %q, want frame-ancestors 'none'", got)
	}
	if err := c.get("/static/admin.js").page(http.StatusOK, "showModal"); err != nil {
		t.Error(err)
	}
}

func TestCrossOriginPostRefused(t *testing.T) {
	f, c := newSignedIn(t)
	r := httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/rooms/31/cancel", nil)
	r.Header.Set("Sec-Fetch-Site", "same-site")
	resp := c.do(r)
	if err := resp.page(http.StatusForbidden); err != nil {
		t.Error(err)
	}
	if resp.header.Get("Content-Security-Policy") == "" {
		t.Errorf("%s has no Content-Security-Policy", resp.request)
	}
	if got := f.received(); got != nil {
		t.Errorf("core received %v, want nothing", got)
	}
}

func TestRooms(t *testing.T) {
	f, c := newSignedIn(t)
	f.respond("GET /admin/interview-rooms", http.StatusOK, `{"items":[
		{"id":31,"title":"A룸","startsAt":"2026-12-24T02:00:00Z","status":"CANCELED","cancelReason":"UNDERSTAFFED",`+seatsJSON+`,"noShowCount":4,"compensationStatus":"AVAILABLE"},
		{"id":32,"title":"B룸","startsAt":"2026-12-24T05:00:00Z","opensAt":"2999-01-01T00:00:00Z","status":"OPEN",`+seatsJSON+`,"compensationStatus":"NOT_ELIGIBLE"}]}`)
	if err := c.get("/rooms?date=2026-12-24").page(http.StatusOK, "2026년 12월 24일 목요일", "전체 2 예약 가능 1 취소 1", "11:00 A룸 취소 인원 미달 1/2 1/2 전원 노쇼", "14:00 B룸 예약 가능 공개 전 1/2 1/2", `href="/rooms?date=2026-12-23&amp;status="`, `href="/rooms?date=2026-12-31&amp;status="`); err != nil {
		t.Error(err)
	}
}

func TestCreateRoom(t *testing.T) {
	f, c := newSignedIn(t)
	day := today(1)
	f.respond("GET /admin/interview-rooms", http.StatusOK, `{"items":[
		{"id":31,"startsAt":"`+day+`T09:00:00+09:00","status":"OPEN",`+seatsJSON+`},
		{"id":32,"startsAt":"`+day+`T10:00:00+09:00","status":"CANCELED",`+seatsJSON+`}]}`)
	f.respond("POST /admin/interview-rooms", http.StatusCreated, `{"id":40}`)
	page := "/rooms?date=" + day
	if err := c.get(page).page(http.StatusOK, "09:00 방 있음 10:00 11:00", `name="day" min="`, `value="`+day+`" required`, `action="`+page+`"`); err != nil {
		t.Error(err)
	}

	form := func(changes ...string) url.Values {
		v := url.Values{"day": {day}, "hour": {"19"}, "interviewees": {"2"}, "interviewers": {"1"}}
		for i := 0; i < len(changes); i += 2 {
			v.Set(changes[i], changes[i+1])
		}
		return v
	}
	if err := c.post(page, form()).redirect("/rooms/40"); err != nil {
		t.Error(err)
	}
	if err := c.post(page, form("title", " 저녁 방 ", "opensAt", day+"T08:30", "interviewees", "1")).redirect("/rooms/40"); err != nil {
		t.Error(err)
	}
	want := []change{
		mustChange(t, `POST /admin/interview-rooms {"title":"인성 면접 19:00","roomType":"PERSONALITY","startsAt":"`+day+`T19:00:00+09:00","intervieweeSeats":2,"interviewerSeats":1}`),
		mustChange(t, `POST /admin/interview-rooms {"title":"저녁 방","roomType":"PERSONALITY","startsAt":"`+day+`T19:00:00+09:00","opensAt":"`+day+`T08:30:00+09:00","intervieweeSeats":1,"interviewerSeats":1}`),
	}
	if diff := cmp.Diff(want, f.received()); diff != "" {
		t.Errorf("requests mismatch (-want +got):\n%s", diff)
	}

	for _, tt := range []struct {
		form url.Values
		want string
	}{
		{form("hour", ""), "날짜와 시작 시각을 선택해 주세요."},
		{form("day", today(-1)), "예약이 마감된 시각입니다."},
		{form("opensAt", "x"), "공개 시각을 올바르게 입력해 주세요."},
	} {
		if err := c.post(page, tt.form).page(http.StatusUnprocessableEntity, tt.want, `<dialog id="new" aria-labelledby="new-title" data-open>`, `name="interviewers" value="1" checked`); err != nil {
			t.Error(err)
		}
	}
	if got := f.received(); got != nil {
		t.Errorf("core received %v for rejected input, want nothing", got)
	}
}

func TestOnDemandRoom(t *testing.T) {
	f, c := newSignedIn(t)
	f.respond("POST /admin/interview-rooms", http.StatusCreated, `{"id":40}`)
	form := url.Values{"schedule": {"ON_DEMAND"}, "interviewees": {"2"}, "interviewers": {"1"}}
	if err := c.post("/rooms", form).redirect("/rooms/40"); err != nil {
		t.Error(err)
	}
	want := []change{mustChange(t, `POST /admin/interview-rooms {"title":"시연 면접","roomType":"PERSONALITY","scheduleType":"ON_DEMAND","intervieweeSeats":2,"interviewerSeats":1}`)}
	if diff := cmp.Diff(want, f.received()); diff != "" {
		t.Errorf("requests mismatch (-want +got):\n%s", diff)
	}
	f.respond("POST /admin/interview-rooms", http.StatusBadRequest, `{"detail":"정원을 확인해 주세요."}`)
	if err := c.post("/rooms", form).page(http.StatusUnprocessableEntity, "정원을 확인해 주세요.", `name="schedule" value="ON_DEMAND" checked`); err != nil {
		t.Error(err)
	}
	f.received()

	f.respond("GET /admin/interview-rooms", http.StatusOK, `{"items":[{"id":40,"title":"시연 면접","startsAt":null,"opensAt":"2026-12-24T02:00:00Z","status":"OPEN",`+seatsJSON+`}]}`)
	if err := c.get("/rooms").page(http.StatusOK, "99:99 시연 면접 자유방 예약 가능"); err != nil {
		t.Error(err)
	}

	room := func(status, interviewees, interviewers string) string {
		return `{"id":40,"title":"시연 면접","startsAt":null,"opensAt":"2026-12-24T02:00:00Z","status":"` + status + `",
			"seats":{"INTERVIEWEE":{"total":2,"reserved":` + interviewees + `},"INTERVIEWER":{"total":2,"reserved":` + interviewers + `}},"participants":[
			{"member":{"memberId":7,"nickname":"모카"},"role":"INTERVIEWEE","status":"ATTENDED"}]}`
	}
	for _, tt := range []struct{ interviewees, interviewers, want string }{
		{"0", "0", "면접자와 면접관을 기다리고 있습니다."},
		{"0", "1", "면접자를 기다리고 있습니다."},
	} {
		f.respond("GET /admin/interview-rooms/40", http.StatusOK, room("OPEN", tt.interviewees, tt.interviewers))
		if err := c.get("/rooms/40").page(http.StatusOK, tt.want); err != nil {
			t.Errorf("with %s interviewees and %s interviewers: %v", tt.interviewees, tt.interviewers, err)
		}
	}
	f.respond("GET /admin/interview-rooms/40", http.StatusOK, room("OPEN", "1", "0"))
	resp := c.get("/rooms/40")
	if err := resp.page(http.StatusOK, `href="/rooms?date=2026-12-24"`, "면접 시각 99:99", "면접관을 기다리고 있습니다.", "예약 1건이 취소되고"); err != nil {
		t.Error(err)
	}
	for _, text := range []string{`action="/rooms/40/start"`, "환불"} {
		if strings.Contains(resp.html, text) {
			t.Errorf("the page of a room without an interviewer contains %q", text)
		}
	}

	f.respond("GET /admin/interview-rooms/40", http.StatusOK, room("OPEN", "1", "1"))
	f.respond("POST /admin/interview-rooms/40/start", http.StatusConflict, `{"detail":"시작할 수 없는 면접방입니다."}`)
	if err := c.post("/rooms/40/start", nil).page(http.StatusUnprocessableEntity, `<dialog id="start" aria-labelledby="start-title" data-open>`, "시작할 수 없는 면접방입니다."); err != nil {
		t.Error(err)
	}
	f.respond("POST /admin/interview-rooms/40/start", http.StatusNoContent, "")
	if err := c.post("/rooms/40/start", nil).redirect("/rooms/40"); err != nil {
		t.Error(err)
	}
	start := change{Route: "POST /admin/interview-rooms/40/start"}
	if diff := cmp.Diff([]change{start, start}, f.received()); diff != "" {
		t.Errorf("requests mismatch (-want +got):\n%s", diff)
	}
	f.respond("GET /admin/interview-rooms/40", http.StatusOK, room("IN_PROGRESS", "1", "1"))
	if resp := c.get("/rooms/40"); strings.Contains(resp.html, `action="/rooms/40/start"`) {
		t.Error("a started room can be started again")
	}
	if err := c.post("/rooms/abc/start", nil).page(http.StatusNotFound); err != nil {
		t.Error(err)
	}
}

func TestRoomsByStatus(t *testing.T) {
	f, c := newSignedIn(t)
	f.respond("GET /admin/interview-rooms", http.StatusOK, `{"items":[
		{"id":31,"title":"A룸","status":"FINISHED",`+seatsJSON+`},{"id":32,"title":"B룸","status":"OPEN",`+seatsJSON+`}]}`)
	resp := c.get("/rooms?date=2026-12-24&status=OPEN")
	if err := resp.page(http.StatusOK, "전체 2 예약 가능 1 종료 1", "B룸"); err != nil {
		t.Error(err)
	}
	if strings.Contains(resp.html, "A룸") {
		t.Error("the list has a room with another status")
	}
	if err := c.get("/rooms?date=2026-12-24&status=CANCELED").page(http.StatusOK, "취소 0", "취소 상태의 면접방이 없습니다"); err != nil {
		t.Error(err)
	}
}

func TestStaticCache(t *testing.T) {
	_, c := newServer(t)
	if got := c.get("/static/fonts/pretendardRegular.woff2").header.Get("Cache-Control"); !strings.Contains(got, "immutable") {
		t.Errorf("Cache-Control of a font = %q, want immutable", got)
	}
	r := httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/static/admin.css", nil)
	r.Header.Set("If-None-Match", c.get("/static/admin.css").header.Get("ETag"))
	if got := c.do(r).status; got != http.StatusNotModified {
		t.Errorf("GET /static/admin.css with its ETag = %d, want 304", got)
	}
}

func TestRoomsEmpty(t *testing.T) {
	f, c := newSignedIn(t)
	f.respond("GET /admin/interview-rooms", http.StatusOK, `{"items":[]}`)
	if err := c.get("/rooms").page(http.StatusOK, "이 날짜에 예정된 면접방이 없습니다", `value="`+today(0)+`"`); err != nil {
		t.Error(err)
	}
	if err := c.get("/rooms?date="+today(2)).page(http.StatusOK, "면접방은 진행 하루 전에 자동으로 생성됩니다."); err != nil {
		t.Error(err)
	}
}

func TestListErrors(t *testing.T) {
	f, c := newSignedIn(t)
	lists := []struct{ page, route string }{
		{"/rooms", "GET /admin/interview-rooms"},
		{"/members", "POST /admin/members/search"},
		{"/notices", "GET /notices"},
		{"/chat", "POST /admin/chat-messages/search"},
		{"/audit-logs", "GET /admin/audit-logs"},
	}
	for _, l := range lists {
		f.respond(l.route, http.StatusInternalServerError, "")
		if err := c.get(l.page).page(http.StatusOK, "목록을 불러오지 못했습니다."); err != nil {
			t.Error(err)
		}
		f.respond(l.route, http.StatusForbidden, "")
		signedIn := c.cookie
		if err := c.get(l.page).redirect("/login?reason=forbidden&return=" + url.QueryEscape(l.page)); err != nil {
			t.Error(err)
		}
		c.cookie = signedIn
		if err := c.post("/login", nil).redirect("/rooms"); err != nil {
			t.Error(err)
		}
	}
	f.respond("GET /admin/audit-logs", http.StatusBadRequest, "{}")
	if err := c.get("/audit-logs?from=2026-12-25&to=2026-12-24").page(http.StatusOK, "검색 조건을 다시 확인해 주세요.", `value="2026-12-25"`); err != nil {
		t.Error(err)
	}
}

// waitingRoom has a reservation of each role, and one that the member canceled.
const waitingRoom = `{"id":31,"title":"A룸","startsAt":"2026-12-24T02:00:00Z","status":"OPEN",` + seatsJSON + `,"compensationStatus":"NOT_ELIGIBLE","participants":[
	{"member":{"memberId":7,"nickname":"모카"},"email":"mocha@example.com","role":"INTERVIEWEE","status":"RESERVED"},
	{"member":{"memberId":8,"nickname":"리오"},"email":"rio@example.com","role":"INTERVIEWER","status":"RESERVED"},
	{"member":{"memberId":9,"nickname":"준"},"email":"june@example.com","role":"INTERVIEWEE","status":"CANCELED","cancelReason":"MEMBER"}]}`

func TestRoom(t *testing.T) {
	f, c := newSignedIn(t)
	f.respond("GET /admin/interview-rooms/31", http.StatusOK, waitingRoom)
	resp := c.get("/rooms/31")
	if err := resp.page(http.StatusOK, "면접 시각 2026-12-24 11:00", "모카 #7 mocha@example.com 면접자 예약", "준 #9 june@example.com 면접자 취소 본인 취소", "예약 2건이 취소되고", "면접자 1명에게 면접권 1장이 환불됩니다.", `action="/rooms/31/cancel"`); err != nil {
		t.Error(err)
	}
	html := resp.html
	if strings.Contains(html, "data-open") {
		t.Error("a dialog is open on a fresh page")
	}
}

func TestRoomFinished(t *testing.T) {
	f, c := newSignedIn(t)
	f.respond("GET /admin/interview-rooms/31", http.StatusOK, `{"id":31,"status":"FINISHED",`+seatsJSON+`,"compensationStatus":"COMPENSATED",
		"compensation":{"at":"2026-12-24T03:00:00Z","admin":{"memberId":1,"nickname":"운영1"}},"participants":[]}`)
	resp := c.get("/rooms/31")
	if err := resp.page(http.StatusOK, "장애 보상 2026-12-24 12:00 운영1 #1", "예약한 회원이 없습니다"); err != nil {
		t.Error(err)
	}
	if strings.Contains(resp.html, "면접방 취소") {
		t.Error("a finished room can be canceled")
	}
}

func TestRoomNotFound(t *testing.T) {
	_, c := newSignedIn(t)
	for _, target := range []string{"/rooms/99", "/rooms/abc"} {
		if err := c.get(target).page(http.StatusNotFound, "찾을 수 없습니다", `href="/rooms"`); err != nil {
			t.Error(err)
		}
	}
	if err := c.post("/rooms/abc/cancel", nil).page(http.StatusNotFound); err != nil {
		t.Error(err)
	}
	if err := c.post("/rooms/abc/compensate", nil).page(http.StatusNotFound); err != nil {
		t.Error(err)
	}
}

func TestCancelRoom(t *testing.T) {
	f, c := newSignedIn(t)
	f.respond("GET /admin/interview-rooms/31", http.StatusOK, waitingRoom)
	f.respond("POST /admin/interview-rooms/31/cancel", http.StatusNoContent, "")
	if err := c.post("/rooms/31/cancel", url.Values{"reason": {"서버\r\n점검"}}).redirect("/rooms/31"); err != nil {
		t.Error(err)
	}
	if diff := cmp.Diff([]change{mustChange(t, `POST /admin/interview-rooms/31/cancel {"reason":"서버\n점검"}`)}, f.received()); diff != "" {
		t.Errorf("requests mismatch (-want +got):\n%s", diff)
	}
	if err := c.get("/rooms/31").page(http.StatusOK, "면접방을 취소했습니다."); err != nil {
		t.Error(err)
	}
	if html := c.get("/rooms/31").html; strings.Contains(html, "면접방을 취소했습니다.") {
		t.Error("the message is shown twice")
	}
}

// TestCancelRoomTooLate checks a change that is not possible any more: the new
// page has no dialog, so the reason is on the page itself.
func TestCancelRoomTooLate(t *testing.T) {
	f, c := newSignedIn(t)
	f.respond("GET /admin/interview-rooms/31", http.StatusOK, `{"id":31,"status":"WAITING",`+seatsJSON+`}`)
	f.respond("POST /admin/interview-rooms/31/cancel", http.StatusConflict, `{"detail":"이미 시작한 면접방은 바꿀 수 없습니다."}`)
	if err := c.post("/rooms/31/cancel", nil).page(http.StatusUnprocessableEntity, "이미 시작한 면접방은 바꿀 수 없습니다."); err != nil {
		t.Error(err)
	}
}

func TestCompensateRoom(t *testing.T) {
	f, c := newSignedIn(t)
	f.respond("GET /admin/interview-rooms/31", http.StatusOK, `{"id":31,"title":"A룸","startsAt":"2026-12-24T02:00:00Z","status":"CANCELED",`+seatsJSON+`,
		"compensationStatus":"AVAILABLE","participants":[
		{"member":{"memberId":8,"nickname":"리오"},"role":"INTERVIEWER","status":"NO_SHOW"},
		{"member":{"memberId":7,"nickname":"모카"},"role":"INTERVIEWEE","status":"NO_SHOW"},
		{"member":{"memberId":9,"nickname":"준"},"role":"INTERVIEWEE","status":"CANCELED"},
		{"member":{"memberId":10,"nickname":"솔"},"role":"INTERVIEWEE","status":"NO_SHOW"}]}`)
	f.respond("GET /admin/members/7", http.StatusOK, memberJSON)
	f.respond("GET /admin/members/8", http.StatusOK, `{"memberId":8,"status":"ACTIVE","warningCount":0}`)
	f.respond("GET /admin/audit-logs", http.StatusOK, `{"items":[
		{"createdAt":"2026-12-24T03:00:00Z","action":"TICKET_GRANT"},
		{"createdAt":"2026-12-24T03:00:00Z","action":"CHAT_DELETE"},
		{"createdAt":"2026-12-24T01:00:00Z","action":"WARNING_CANCEL"}]}`)
	resp := c.get("/rooms/31")
	if err := resp.page(http.StatusOK, "모카 #7 면접자 이 방 이후 보상 1건 1장 → 2장 2회 → 1회 이용 제한 해제 리오 #8 면접관 이 방 이후 보상 1건 - 0회 (변동 없음)", "중복 보상 여부를 확인해 주세요."); err != nil {
		t.Error(err)
	}
	html := resp.html
	if _, dialog, _ := strings.Cut(html, `<dialog id="compensate"`); strings.Contains(dialog, "솔") {
		t.Error("the preview has a member who withdrew")
	}

	f.respond("POST /admin/interview-rooms/31/compensate", http.StatusNoContent, "")
	if err := c.post("/rooms/31/compensate", url.Values{"reason": {"장애"}}).redirect("/rooms/31"); err != nil {
		t.Error(err)
	}

	f.respond("POST /admin/interview-rooms/31/compensate", http.StatusConflict, `{"detail":"이미 보상한 면접방입니다."}`)
	if err := c.post("/rooms/31/compensate", url.Values{"reason": {"장애"}}).page(http.StatusUnprocessableEntity, "이미 보상한 면접방입니다.", `<dialog id="compensate" class="wide" aria-labelledby="compensate-title" data-open>`); err != nil {
		t.Error(err)
	}

	f.respond("GET /admin/members/7", http.StatusInternalServerError, "")
	if err := c.get("/rooms/31").page(http.StatusBadGateway, "불러오지 못했습니다", `href="/rooms/31"`); err != nil {
		t.Error(err)
	}
	f.respond("GET /admin/audit-logs", http.StatusInternalServerError, "")
	if err := c.get("/rooms/31").page(http.StatusBadGateway, "불러오지 못했습니다"); err != nil {
		t.Error(err)
	}
}

func TestMembers(t *testing.T) {
	f, c := newSignedIn(t)
	f.respond("POST /admin/members/search", http.StatusOK, `{"items":[
		{"memberId":1,"nickname":"운영1","email":"admin@example.com","role":"ADMIN","status":"ACTIVE","createdAt":"2026-11-20T00:00:00Z"},
		{"memberId":12,"nickname":null,"email":"new@example.com","role":"MEMBER","status":"RESTRICTED","createdAt":"2026-12-24T00:00:00Z"}],"nextPageToken":"p2"}`)
	if err := c.get("/members").page(http.StatusOK, "운영1 운영자 admin@example.com 정상 2026-11-20 1", "온보딩 전 new@example.com 이용 제한 2026-12-24 12"); err != nil {
		t.Error(err)
	}
	f.received()

	if err := c.post("/members/search", url.Values{"query": {" "}, "status": {""}}).redirect("/members"); err != nil {
		t.Error(err)
	}
	resp := c.post("/members/search", url.Values{"query": {" 하늘 "}, "status": {"ACTIVE"}})
	list := resp.header.Get("Location")
	if !regexp.MustCompile(`^/members\?search=\w+&status=ACTIVE$`).MatchString(list) {
		t.Fatalf("search redirects to %q, want the list with a search ID", list)
	}
	next := strings.Replace(list, "?", "?pageToken=p2&amp;", 1)
	next = strings.Replace(next, "&status", "&amp;status", 1)
	if err := c.get(list).page(http.StatusOK, `value="하늘"`, `href="`+next+`"`); err != nil {
		t.Error(err)
	}
	if err := c.get(list+"&pageToken=p2").page(http.StatusOK, `href="`+strings.ReplaceAll(list, "&", "&amp;")+`"`); err != nil {
		t.Error(err)
	}
	want := []change{
		mustChange(t, `POST /admin/members/search {"query":"하늘","status":"ACTIVE"}`),
		mustChange(t, `POST /admin/members/search {"query":"하늘","status":"ACTIVE","pageToken":"p2"}`),
	}
	if diff := cmp.Diff(want, f.received()); diff != "" {
		t.Errorf("requests mismatch (-want +got):\n%s", diff)
	}

	f.respond("POST /admin/members/search", http.StatusOK, emptyPage)
	if err := c.get("/members?search=unknown").page(http.StatusOK, "등록된 회원이 없습니다"); err != nil {
		t.Error(err)
	}
	if err := c.get("/members?status=RESTRICTED").page(http.StatusOK, "검색 결과가 없습니다"); err != nil {
		t.Error(err)
	}
}

func TestSearchesAreLimited(t *testing.T) {
	s := &session{}
	first := s.addSearch("", "0")
	for i := range maxSearches {
		s.addSearch("", fmt.Sprint(i+1))
	}
	if got := s.search(first).text; got != "" {
		t.Errorf("the oldest search is still kept: %q", got)
	}
}

func TestMemberTabs(t *testing.T) {
	f, c := newSignedIn(t)
	f.respond("GET /admin/members/7", http.StatusOK, memberJSON)
	f.respond("GET /admin/members/7/reservations", http.StatusOK, `{"items":[
		{"roomId":31,"roomTitle":"A룸","startsAt":"2026-12-24T02:00:00Z","role":"INTERVIEWEE","status":"CANCELED","cancelReason":"ROOM_CANCELED"}]}`)
	f.respond("GET /admin/members/7/ticket-transactions", http.StatusOK, `{"items":[
		{"createdAt":"2026-12-24T02:00:00Z","type":"RESERVE","amount":-1,"balance":1,"room":{"id":31,"title":"A룸"}}],"nextPageToken":"p2"}`)
	f.respond("GET /admin/audit-logs", http.StatusOK, `{"items":[
		{"createdAt":"2026-12-24T02:00:00Z","admin":{"memberId":1,"nickname":"운영1"},"action":"TICKET_GRANT","reason":"보상"}]}`)
	if err := c.get("/members/7").page(http.StatusOK, "면접권 1장", "노쇼 경고 2회", "2026-12-31 11:11까지", "제한 해제", "2026-12-24 11:00 A룸 면접자 취소 방 취소"); err != nil {
		t.Error(err)
	}
	if err := c.get("/members/7?tab=tickets").page(http.StatusOK, "2026-12-24 11:00 예약 A룸 -1 1", `href="/members/7?pageToken=p2&amp;tab=tickets"`, `action="/members/7/adjust-tickets?tab=tickets"`); err != nil {
		t.Error(err)
	}
	if err := c.get("/members/7?tab=admin-actions").page(http.StatusOK, "2026-12-24 11:00 면접권 지급 보상 운영1 #1", `href="/audit-logs?from=&amp;to=&amp;target=7"`); err != nil {
		t.Error(err)
	}

	f.respond("GET /admin/audit-logs", http.StatusInternalServerError, "")
	if err := c.get("/members/7?tab=admin-actions").page(http.StatusBadGateway, "불러오지 못했습니다"); err != nil {
		t.Error(err)
	}
	if err := c.get("/members/8").page(http.StatusNotFound, "찾을 수 없습니다"); err != nil {
		t.Error(err)
	}
	if err := c.get("/members/x").page(http.StatusNotFound, "찾을 수 없습니다"); err != nil {
		t.Error(err)
	}
}

func TestMemberBeforeOnboarding(t *testing.T) {
	f, c := newServer(t)
	f.respond("GET /members/me", http.StatusOK, `{"nickname":null,"role":"ADMIN"}`)
	c.post("/login", nil)
	f.respond("GET /admin/members/7", http.StatusOK, `{"memberId":7,"nickname":null,"status":"ACTIVE"}`)
	f.respond("GET /admin/members/7/reservations", http.StatusOK, emptyPage)
	resp := c.get("/members/7")
	if err := resp.page(http.StatusOK, "<title>온보딩 전", `<h1><span class="mut">온보딩 전</span></h1>`, "예약 이력이 없습니다"); err != nil {
		t.Error(err)
	}
	html := resp.html
	if strings.Contains(html, `<dialog id="warning"`) || strings.Contains(html, `<dialog id="lift"`) {
		t.Error("the page has dialogs for changes that are not possible")
	}
}

func TestMemberChanges(t *testing.T) {
	const id = "0198f3a0-0000-7000-8000-000000000000"
	tests := []struct {
		name string
		path string
		form url.Values
		want string
		done string
	}{
		{
			name: "grant", path: "/adjust-tickets", form: url.Values{"type": {"GRANT"}, "count": {"2"}},
			want: `{"requestId":"` + id + `","type":"GRANT","count":2,"reason":"보상"}`, done: "면접권 2장을 지급했습니다.",
		},
		{
			name: "revoke", path: "/adjust-tickets", form: url.Values{"type": {"REVOKE"}, "count": {"1"}},
			want: `{"requestId":"` + id + `","type":"REVOKE","count":1,"reason":"보상"}`, done: "면접권 1장을 회수했습니다.",
		},
		{name: "cancel_warning", path: "/cancel-warning", want: `{"requestId":"` + id + `","reason":"보상"}`, done: "노쇼 경고 1회를 취소했습니다."},
		{name: "lift_restriction", path: "/lift-restriction", want: `{"reason":"보상"}`, done: "이용 제한을 해제했습니다."},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			f, c := newSignedIn(t)
			f.respond("GET /admin/members/7", http.StatusOK, memberJSON)
			f.respond("GET /admin/members/7/ticket-transactions", http.StatusOK, emptyPage)
			route := "POST /admin/members/7" + tt.path
			f.respond(route, http.StatusNoContent, "")
			form := url.Values{"requestId": {id}, "reason": {"보상"}}
			maps.Copy(form, tt.form)
			if err := c.post("/members/7"+tt.path+"?tab=tickets", form).redirect("/members/7?tab=tickets"); err != nil {
				t.Error(err)
			}
			if diff := cmp.Diff([]change{mustChange(t, route+" "+tt.want)}, f.received()); diff != "" {
				t.Errorf("requests mismatch (-want +got):\n%s", diff)
			}
			if err := c.get("/members/7?tab=tickets").page(http.StatusOK, tt.done); err != nil {
				t.Error(err)
			}
		})
	}
	_, c := newSignedIn(t)
	if err := c.post("/members/x/cancel-warning", nil).page(http.StatusNotFound); err != nil {
		t.Error(err)
	}
}

// TestUnansweredChange checks that a change without an answer can be sent again
// with the same request ID, so that core applies it only once.
func TestUnansweredChange(t *testing.T) {
	f, c := newSignedIn(t)
	f.respond("GET /admin/members/7", http.StatusOK, memberJSON)
	f.respond("GET /admin/members/7/reservations", http.StatusOK, emptyPage)
	f.respond("POST /admin/members/7/adjust-tickets", 0, "")
	form := url.Values{"requestId": {"same-id"}, "type": {"REVOKE"}, "count": {"3"}, "reason": {"회수 <사유>"}}
	resp := c.post("/members/7/adjust-tickets", form)
	if err := resp.page(http.StatusUnprocessableEntity, "처리 결과를 확인하지 못했습니다.", `<dialog id="tickets" aria-labelledby="tickets-title" data-open>`, `name="requestId" value="same-id"`, `value="REVOKE" checked`, `value="3"`, "회수 &lt;사유&gt;"); err != nil {
		t.Error(err)
	}
	html := resp.html
	if got := strings.Count(html, "data-open"); got != 1 {
		t.Errorf("%d dialogs are open, want 1", got)
	}

	f.respond("GET /admin/members/7", 0, "")
	if err := c.post("/members/7/adjust-tickets", form).page(http.StatusBadGateway, "처리 결과를 확인하지 못했습니다.", `href="/members/7"`); err != nil {
		t.Error(err)
	}
}

const noticesJSON = `{"items":[
	{"id":3,"title":"최신","content":"셋","pinned":false,"createdAt":"2026-12-23T00:00:00Z"},
	{"id":2,"title":"고정","content":"둘\n줄","pinned":true,"createdAt":"2026-12-22T00:00:00Z"}]}`

func TestNotices(t *testing.T) {
	f, c := newSignedIn(t)
	f.respond("GET /notices", http.StatusOK, noticesJSON)
	resp := c.get("/notices")
	if err := resp.page(http.StatusOK, "고정 고정 로비 배너 둘 줄 2026-12-22 09:00"); err != nil {
		t.Error(err)
	}
	html := resp.html
	for id, want := range map[string]string{
		"new":      "저장 후 로비 배너 이 공지 저장 후 로비 배너 고정",
		"edit-2":   "저장 후 로비 배너 이 공지 저장 후 로비 배너 최신",
		"delete-2": "삭제 후 로비 배너는 ‘최신’ 공지로 바뀝니다.",
	} {
		_, dialog, _ := strings.Cut(html, `<dialog id="`+id+`"`)
		dialog, _, _ = strings.Cut(dialog, "</dialog>")
		text := textOf(dialog)
		if !strings.Contains(text, want) {
			t.Errorf("dialog %s does not contain %q:\n%s", id, want, text)
		}
	}

	f.respond("GET /notices", http.StatusInternalServerError, "")
	if resp := c.get("/notices"); strings.Contains(resp.html, "저장 후") {
		t.Errorf("%s predicts the banner without knowing the notices", resp.request)
	}

	f.respond("GET /notices", http.StatusOK, `{"items":[]}`)
	if err := c.get("/notices").page(http.StatusOK, "등록된 공지사항이 없습니다"); err != nil {
		t.Error(err)
	}
}

func TestNoticeChanges(t *testing.T) {
	f, c := newSignedIn(t)
	f.respond("GET /notices", http.StatusOK, noticesJSON)
	f.respond("POST /admin/notices", http.StatusCreated, "{}")
	f.respond("PATCH /admin/notices/2", http.StatusOK, "{}")
	f.respond("POST /admin/notices/2/delete", http.StatusNoContent, "")
	form := url.Values{"title": {"제목"}, "content": {"본\r\n문"}}
	if err := c.post("/notices", form).redirect("/notices"); err != nil {
		t.Error(err)
	}
	if err := c.post("/notices/2", url.Values{"title": {"제목"}, "content": {"본문"}, "pinned": {"true"}}).redirect("/notices"); err != nil {
		t.Error(err)
	}
	if err := c.post("/notices/2/delete", url.Values{"reason": {"중복"}}).redirect("/notices"); err != nil {
		t.Error(err)
	}
	want := []change{
		mustChange(t, `POST /admin/notices {"title":"제목","content":"본\n문","pinned":false}`),
		mustChange(t, `PATCH /admin/notices/2 {"title":"제목","content":"본문","pinned":true}`),
		mustChange(t, `POST /admin/notices/2/delete {"reason":"중복"}`),
	}
	if diff := cmp.Diff(want, f.received()); diff != "" {
		t.Errorf("requests mismatch (-want +got):\n%s", diff)
	}

	f.respond("POST /admin/notices", http.StatusBadRequest, `{"detail":"요청 값이 올바르지 않습니다."}`)
	form.Set("pinned", "true")
	if err := c.post("/notices", form).page(http.StatusUnprocessableEntity, `<dialog id="new" class="wide" aria-labelledby="new-title" data-open`, "요청 값이 올바르지 않습니다.", `value="제목"`, `value="true" checked`); err != nil {
		t.Error(err)
	}

	if err := c.post("/notices/x", nil).page(http.StatusNotFound); err != nil {
		t.Error(err)
	}
	if err := c.post("/notices/x/delete", nil).page(http.StatusNotFound); err != nil {
		t.Error(err)
	}
	f.respond("GET /notices", http.StatusForbidden, "")
	if err := c.post("/notices", form).redirect("/login?reason=forbidden&return=%2Fnotices"); err != nil {
		t.Error(err)
	}
}

const chatJSON = `{"items":[
	{"messageId":102,"sentAt":"2026-12-24T05:10:22Z","sender":{"memberId":7,"nickname":"모카"},"senderEmail":"mocha@example.com","text":"<b>안녕","deleted":false,
	 "replyTarget":{"sender":{"memberId":5,"nickname":"리오"},"text":"원본","deleted":true}},
	{"messageId":101,"sentAt":"2026-12-24T05:00:00Z","sender":{"memberId":5,"nickname":"리오"},"senderEmail":"rio@example.com","text":"원본","deleted":true},
	{"messageId":100,"sentAt":"2026-12-24T04:00:00Z","sender":{"memberId":6,"nickname":"탈퇴한 사용자"},"senderEmail":null,"text":"옛 글","deleted":false}]}`

func TestChat(t *testing.T) {
	f, c := newSignedIn(t)
	f.respond("POST /admin/chat-messages/search", http.StatusOK, chatJSON)
	resp := c.get("/chat")
	if err := resp.page(http.StatusOK, "2026년 12월 24일 목요일 14:10:22 모카 #7 mocha@example.com 리오: 원본 (삭제됨) &lt;b&gt;안녕", "<del>원본</del>", `<span class="mut">탈퇴한 사용자</span>`); err != nil {
		t.Error(err)
	}
	html := resp.html
	if strings.Contains(html, `id="delete-101"`) {
		t.Error("a deleted message can be deleted again")
	}
	if strings.Contains(html, `id="delete-100-reason"`) {
		t.Error("deleting a withdrawn member's message asks for a reason")
	}
	if diff := cmp.Diff([]change{mustChange(t, `POST /admin/chat-messages/search {"from":"`+today(-7)+`","to":"`+today(0)+`"}`)}, f.received()); diff != "" {
		t.Errorf("requests mismatch (-want +got):\n%s", diff)
	}

	f.respond("POST /admin/chat-messages/search", http.StatusOK, emptyPage)
	if err := c.get("/chat").page(http.StatusOK, "채팅 내역이 없습니다"); err != nil {
		t.Error(err)
	}
}

func TestDeleteChatKeepsSearch(t *testing.T) {
	f, c := newSignedIn(t)
	f.respond("POST /admin/chat-messages/search", http.StatusOK, chatJSON)
	f.respond("POST /admin/chat-messages/102/delete", http.StatusNoContent, "")
	list := c.post("/chat/search", url.Values{
		"from": {"2026-12-20"}, "to": {"2026-12-24"}, "author": {"모카"}, "text": {"안녕"}, "deleted": {"false"},
	}).header.Get("Location")
	query := strings.TrimPrefix(list, "/chat")
	const search = `POST /admin/chat-messages/search {"from":"2026-12-20","to":"2026-12-24","author":"모카","text":"안녕","deleted":false}`

	if err := c.post("/chat/102/delete"+query, url.Values{"reason": {"비하"}}).redirect(list); err != nil {
		t.Error(err)
	}
	if err := c.get(list).page(http.StatusOK, "메시지를 삭제했습니다.", `action="/chat/102/delete`+strings.ReplaceAll(query, "&", "&amp;")+`"`); err != nil {
		t.Error(err)
	}

	f.respond("POST /admin/chat-messages/102/delete", http.StatusConflict, `{"detail":"이미 삭제된 메시지입니다."}`)
	if err := c.post("/chat/102/delete"+query, url.Values{"reason": {"비하"}}).page(http.StatusUnprocessableEntity, "이미 삭제된 메시지입니다.", `value="모카"`, `value="안녕"`); err != nil {
		t.Error(err)
	}
	want := []change{
		mustChange(t, `POST /admin/chat-messages/102/delete {"reason":"비하"}`),
		mustChange(t, search),
		mustChange(t, `POST /admin/chat-messages/102/delete {"reason":"비하"}`),
		mustChange(t, search),
	}
	if diff := cmp.Diff(want, f.received()); diff != "" {
		t.Errorf("requests mismatch (-want +got):\n%s", diff)
	}
	if err := c.post("/chat/x/delete", nil).page(http.StatusNotFound); err != nil {
		t.Error(err)
	}
}

func TestAuditLogs(t *testing.T) {
	f, c := newSignedIn(t)
	f.respond("GET /admin/audit-logs", http.StatusOK, `{"items":[
		{"createdAt":"2026-12-24T04:00:00Z","admin":{"memberId":1,"nickname":"운영1"},"action":"OUTAGE_COMPENSATE","member":{"memberId":6,"nickname":"탈퇴한 사용자"},
		 "room":{"id":31,"title":"A룸","startsAt":"2026-12-24T02:00:00Z"},"reason":null,
		 "changes":[{"field":"ticketBalance","before":1,"after":2},{"field":"restrictedUntil","before":"2026-12-31T02:11:00Z","after":null}]},
		{"createdAt":"2026-12-24T03:00:00Z","admin":{"memberId":1,"nickname":"운영1"},"action":"NOTICE_UPDATE","notice":{"title":"점검"},
		 "changes":[{"field":"content","before":"전","after":"후"},{"field":"pinned","before":false,"after":true}]},
		{"createdAt":"2026-12-24T02:00:00Z","admin":{"memberId":1,"nickname":"운영1"},"action":"CHAT_DELETE","member":{"memberId":7,"nickname":"모카"},
		 "chatMessage":{"sentAt":"2026-12-24T01:00:00Z"},"reason":"비하","changes":[{"field":"deleted","before":false,"after":true}]},
		{"createdAt":"2026-12-24T01:00:00Z","admin":{"memberId":1,"nickname":"운영1"},"action":"NEW_ACTION","changes":[{"field":"status","before":"OPEN","after":"CANCELED"}]},
		{"createdAt":"2026-12-24T00:30:00Z","admin":{"memberId":1,"nickname":"운영1"},"action":"ROOM_CREATE","room":{"id":40,"title":"시연 면접","startsAt":null},
		 "changes":[{"field":"scheduleType","before":null,"after":"ON_DEMAND"}]}]}`)
	if err := c.get("/audit-logs").page(http.StatusOK, "2026년 12월 24일 목요일 13:00 장애 보상 탈퇴한 사용자 #6 A룸 2026-12-24 11:00 면접권 잔액 1장 → 2장 제한 만료 시각 2026-12-31 11:11 → - 회원 탈퇴로 삭제됨 운영1 #1 12:00 공지사항 수정 점검 변경 내용 본문 이전: 전 변경: 후 고정 여부 미고정 → 고정", "메시지 삭제 2026-12-24 10:00:00 메시지 모카 #7 삭제 여부 표시 중 → 삭제됨 비하", "NEW_ACTION 상태 예약 가능 → 취소", "면접방 등록 시연 면접 99:99 운영 방식 - → 자유방", `value="`+today(-30)+`"`); err != nil {
		t.Error(err)
	}
	f.respond("GET /admin/audit-logs", http.StatusOK, emptyPage)
	if err := c.get("/audit-logs?from=&to=&type=ROOM_CANCEL").page(http.StatusOK, "조건에 맞는 감사 로그가 없습니다", `name="from" aria-label="시작일" value=""`, `value="ROOM_CANCEL" selected`); err != nil {
		t.Error(err)
	}
}

// TestRejectedChangeWithoutPage checks a change that core refused before the
// page itself failed to load: the reason is known, so it is not left open.
func TestRejectedChangeWithoutPage(t *testing.T) {
	f, c := newSignedIn(t)
	f.respond("POST /admin/interview-rooms/31/cancel", http.StatusConflict, `{"detail":"이미 시작한 면접방은 바꿀 수 없습니다."}`)
	f.respond("GET /admin/interview-rooms/31", http.StatusInternalServerError, "")
	if err := c.post("/rooms/31/cancel", nil).page(http.StatusBadGateway, "이미 시작한 면접방은 바꿀 수 없습니다."); err != nil {
		t.Error(err)
	}
}
