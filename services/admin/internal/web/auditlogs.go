package web

import (
	"net/http"
	"slices"

	"github.com/depromeet/19th-team5-server/services/admin/internal/core"
)

const defaultAuditDays = 30

// auditActions are the choices of the action filter.
var auditActions = []string{
	"ROOM_CANCEL", "OUTAGE_COMPENSATE", "ROOM_CREATE", "ROOM_START", "TICKET_GRANT", "TICKET_REVOKE", "WARNING_CANCEL",
	"RESTRICTION_LIFT", "NOTICE_CREATE", "NOTICE_UPDATE", "NOTICE_DELETE", "CHAT_DELETE",
}

type auditLogsData struct {
	core.AuditQuery
	Actions []string
	Error   string
	Logs    []auditLogRow
	Pager   pager
	// Filtered reports whether the operator changed the conditions.
	Filtered bool
}

type auditLogRow struct {
	*core.AuditLog
	// Day is the heading above the first log of a day, or empty.
	Day string
}

// HasLongChange reports whether the changes include the body of a notice.
func (l auditLogRow) HasLongChange() bool {
	return slices.ContainsFunc(l.Changes, func(c core.Change) bool { return c.Field == "content" })
}

func (s *server) listAuditLogs(w http.ResponseWriter, r *http.Request, sess *session) error {
	q := r.URL.Query()
	d := auditLogsData{
		From:      q.Get("from"),
		To:        q.Get("to"),
		AdminID:   q.Get("admin"),
		Action:    q.Get("type"),
		MemberID:  q.Get("target"),
		PageToken: q.Get("pageToken"),
		Actions:   auditActions,
		Filtered:  len(q) > 0,
	}
	// An empty date means no limit, so only a missing one gets the default.
	if !q.Has("from") {
		d.From = today(-defaultAuditDays)
	}
	if !q.Has("to") {
		d.To = today(0)
	}
	page, err := sess.operator.AuditLogs(r.Context(), d.AuditQuery)
	if d.Error, err = s.loadError(r.Context(), err); err != nil {
		return err
	}
	heading := dayHeadings()
	for _, l := range page.Items {
		d.Logs = append(d.Logs, auditLogRow{AuditLog: l, Day: heading(l.CreatedAt)})
	}
	d.Pager = newPager(r, page.NextPageToken)
	s.render(w, sess, http.StatusOK, "auditlogs", view{Title: "감사 로그", Menu: "/audit-logs", Data: d})
	return nil
}
