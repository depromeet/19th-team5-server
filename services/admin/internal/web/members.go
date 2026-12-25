package web

import (
	"cmp"
	"fmt"
	"net/http"
	"net/url"
	"strconv"
	"strings"

	"github.com/depromeet/19th-team5-server/services/admin/internal/core"
)

type membersData struct {
	Query, Status string
	// Search is the ID of the search terms in Query.
	Search   string
	Statuses []string
	Error    string
	Members  []*core.Member
	Pager    pager
}

func (s *server) listMembers(w http.ResponseWriter, r *http.Request, sess *session) error {
	d := membersData{Status: r.FormValue("status"), Search: r.FormValue("search"), Statuses: []string{"", "ACTIVE", "RESTRICTED"}}
	d.Query = sess.search(d.Search).text
	page, err := sess.operator.SearchMembers(r.Context(), core.MemberQuery{
		Query:     d.Query,
		Status:    d.Status,
		PageToken: r.FormValue("pageToken"),
	})
	if d.Error, err = s.loadError(r.Context(), err); err != nil {
		return err
	}
	d.Members, d.Pager = page.Items, newPager(r, page.NextPageToken)
	s.render(w, sess, http.StatusOK, "members", view{Title: "회원", Menu: "/members", Data: d})
	return nil
}

func (s *server) searchMembers(w http.ResponseWriter, r *http.Request, sess *session) error {
	redirectToSearch(w, r, url.Values{
		"status": {r.PostFormValue("status")},
		"search": {sess.addSearch("", strings.TrimSpace(r.PostFormValue("query")))},
	})
	return nil
}

// redirectToSearch redirects to the list that a search form belongs to, leaving
// out empty conditions.
func redirectToSearch(w http.ResponseWriter, r *http.Request, q url.Values) {
	for name := range q {
		if q.Get(name) == "" {
			q.Del(name)
		}
	}
	u := url.URL{Path: listPath(r.URL.Path), RawQuery: q.Encode()}
	http.Redirect(w, r, u.String(), http.StatusSeeOther)
}

type memberData struct {
	*core.MemberDetail
	Tab          string
	Reservations []*core.Reservation
	Transactions []*core.TicketTransaction
	Logs         []*core.AuditLog
	Pager        pager

	Tickets ticketDialog
	// Warning is nil if there is no warning to take back.
	Warning *warningDialog
	// Lift is nil if the member is not restricted.
	Lift *dialog
}

type ticketDialog struct {
	dialog
	Revoke bool
	Count  string
}

type warningDialog struct {
	dialog
	Lifts bool
}

// liftsRestriction reports whether taking back one warning also ends the
// restriction of m, which happens when at most one warning is left.
func liftsRestriction(m *core.MemberDetail) bool {
	return m.Status == core.MemberRestricted && m.WarningCount <= 2
}

func (s *server) showMember(w http.ResponseWriter, r *http.Request, sess *session) error {
	return s.renderMember(w, r, sess, nil)
}

func (s *server) renderMember(w http.ResponseWriter, r *http.Request, sess *session, f *failure) error {
	id, err := pathID(r)
	if err != nil {
		return err
	}
	ctx, o := r.Context(), sess.operator
	m, err := o.Member(ctx, id)
	if err != nil {
		return err
	}
	d := memberData{
		MemberDetail: m,
		Tab:          r.URL.Query().Get("tab"),
		Tickets:      ticketDialog{dialog: newDialog("tickets", pageURL(r, "/adjust-tickets"), f), Count: "1"},
	}
	if d.Tickets.Open {
		d.Tickets.Revoke, d.Tickets.Count = f.form.Get("type") == revokeTickets, f.form.Get("count")
	}
	if m.WarningCount > 0 {
		d.Warning = &warningDialog{dialog: newDialog("warning", pageURL(r, "/cancel-warning"), f), Lifts: liftsRestriction(m)}
	}
	if m.Status == core.MemberRestricted {
		d.Lift = new(newDialog("lift", pageURL(r, "/lift-restriction"), f))
	}

	var next string
	token := r.URL.Query().Get("pageToken")
	switch d.Tab {
	case "tickets":
		page, perr := o.TicketTransactions(ctx, id, token)
		d.Transactions, next, err = page.Items, page.NextPageToken, perr
	case "admin-actions":
		page, perr := o.AuditLogs(ctx, core.AuditQuery{MemberID: fmt.Sprint(id), PageToken: token})
		d.Logs, next, err = page.Items, page.NextPageToken, perr
	default:
		d.Tab = "reservations"
		page, perr := o.Reservations(ctx, id, token)
		d.Reservations, next, err = page.Items, page.NextPageToken, perr
	}
	if err != nil {
		return err
	}
	d.Pager = newPager(r, next)
	s.render(w, sess, f.status(), "member", view{Title: cmp.Or(m.Nickname, noNickname), Menu: "/members", Alert: f.alert(), Data: d})
	return nil
}

const (
	grantTickets  = "GRANT"
	revokeTickets = "REVOKE"
)

func (s *server) adjustTickets(w http.ResponseWriter, r *http.Request, sess *session) error {
	// Core rejects the zero count of a malformed number.
	count, _ := strconv.Atoi(r.PostFormValue("count"))
	kind, done := grantTickets, "면접권 %d장을 지급했습니다."
	if r.PostFormValue("type") == revokeTickets {
		kind, done = revokeTickets, "면접권 %d장을 회수했습니다."
	}
	return s.changeMember(w, r, sess, "tickets", fmt.Sprintf(done, count), func(id int64) error {
		return sess.operator.AdjustTickets(r.Context(), id, core.TicketAdjustment{
			RequestID: r.PostFormValue("requestId"),
			Type:      kind,
			Count:     count,
			Reason:    multiline(r, "reason"),
		})
	})
}

func (s *server) cancelWarning(w http.ResponseWriter, r *http.Request, sess *session) error {
	return s.changeMember(w, r, sess, "warning", "노쇼 경고 1회를 취소했습니다.", func(id int64) error {
		return sess.operator.CancelWarning(r.Context(), id, r.PostFormValue("requestId"), multiline(r, "reason"))
	})
}

func (s *server) liftRestriction(w http.ResponseWriter, r *http.Request, sess *session) error {
	return s.changeMember(w, r, sess, "lift", "이용 제한을 해제했습니다.", func(id int64) error {
		return sess.operator.LiftRestriction(r.Context(), id, multiline(r, "reason"))
	})
}

func (s *server) changeMember(w http.ResponseWriter, r *http.Request, sess *session, dialog, done string, change func(id int64) error) error {
	id, err := pathID(r)
	if err != nil {
		return err
	}
	return s.finish(w, r, sess, change(id), dialog, done, func(f *failure) error {
		return s.renderMember(w, r, sess, f)
	})
}
