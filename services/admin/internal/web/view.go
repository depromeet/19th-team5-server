package web

import (
	"embed"
	"fmt"
	"html/template"
	"net/http"
	"time"
	"uuid"

	"github.com/depromeet/19th-team5-server/services/admin/internal/core"
)

const (
	dateLayout   = "2006-01-02"
	minuteLayout = "2006-01-02 15:04"
	secondLayout = "2006-01-02 15:04:05"

	// withdrawnNickname is the nickname core gives for a withdrawn member. It
	// is longer than any real nickname.
	withdrawnNickname = "탈퇴한 사용자"

	// noNickname stands for the nickname of a member before onboarding.
	noNickname = "온보딩 전"
)

// kst is the time zone of every date and time on the pages.
var kst = time.FixedZone("KST", 9*60*60)

//go:embed templates
var templateFiles embed.FS

// pages maps a page name to its template set, whose entry point is "layout".
var pages = mustParsePages("login", "message", "rooms", "room", "members", "member", "notices", "chat", "auditlogs")

func mustParsePages(names ...string) map[string]*template.Template {
	base := template.Must(template.New("").Funcs(template.FuncMap{
		"date":        func(t time.Time) string { return formatTime(t, dateLayout) },
		"minute":      func(t time.Time) string { return formatTime(t, minuteLayout) },
		"second":      func(t time.Time) string { return formatTime(t, secondLayout) },
		"clock":       func(t time.Time) string { return formatTime(t, "15:04") },
		"clockSecond": func(t time.Time) string { return formatTime(t, "15:04:05") },
		"roomMinute":  func(t time.Time) string { return formatRoomTime(t, minuteLayout) },
		"roomClock":   func(t time.Time) string { return formatRoomTime(t, "15:04") },
		"day":         formatDay,
		"weekday":     func(t time.Time) string { return weekdays[t.In(kst).Weekday()] },
		"label":       label,
		"color":       func(s core.Status) string { return statusColors[s] },
		"withdrawn":   func(m core.MemberRef) bool { return m.Nickname == withdrawnNickname },
		"destructive": isDestructiveAction,
		"change":      changeText,
		"add":         func(a, b int) int { return a + b },
		"menu":        newMenuItem,
	}).ParseFS(templateFiles, "templates/layout.html"))
	sets := map[string]*template.Template{}
	for _, name := range names {
		sets[name] = template.Must(template.Must(base.Clone()).ParseFS(templateFiles, "templates/"+name+".html"))
	}
	return sets
}

// view is what the layout shows around the data of a page.
type view struct {
	Title string
	// Menu is the path of the current menu.
	Menu     string
	Operator string
	Flash    string
	Alert    string
	Data     any
}

// menuItem is a link in the menu.
type menuItem struct {
	Path, Name, Icon string
	Current          bool
}

func newMenuItem(current, path, name, icon string) menuItem {
	return menuItem{Path: path, Name: name, Icon: icon, Current: path == current}
}

// dialog is the state that every dialog with a form shares.
type dialog struct {
	ID     string
	Action string
	// Open shows the dialog as soon as the page loads, with Error in it.
	Open      bool
	Error     string
	Reason    string
	RequestID string
}

// newDialog returns the dialog with the given ID. If f is a failure of this
// dialog, it keeps the submitted values, including the request ID: a new one
// would make core apply the change twice.
func newDialog(id, action string, f *failure) dialog {
	if f == nil || f.dialog != id {
		return dialog{ID: id, Action: action, RequestID: uuid.New().String()}
	}
	f.shown = true
	return dialog{
		ID:        id,
		Action:    action,
		Open:      true,
		Error:     f.message,
		Reason:    f.form.Get("reason"),
		RequestID: f.form.Get("requestId"),
	}
}

// alert returns the message of a failure whose dialog is no longer on the page,
// because the change is not possible any more.
func (f *failure) alert() string {
	if f == nil || f.shown {
		return ""
	}
	return f.message
}

// status returns the HTTP status of a page that shows f.
func (f *failure) status() int {
	if f == nil {
		return http.StatusOK
	}
	return http.StatusUnprocessableEntity
}

// pager links to the first and the next page of a list.
type pager struct {
	First, Next string
}

// newPager returns the links for the list that r is for, whose next page starts
// at token.
func newPager(r *http.Request, token string) pager {
	var p pager
	path, q := pagePath(r), r.URL.Query()
	if q.Has("pageToken") {
		q.Del("pageToken")
		p.First = path + "?" + q.Encode()
	}
	if token != "" {
		q.Set("pageToken", token)
		p.Next = path + "?" + q.Encode()
	}
	return p
}

// today returns the current date in Korea, shifted by days.
func today(days int) string {
	return time.Now().In(kst).AddDate(0, 0, days).Format(dateLayout)
}

func formatTime(t time.Time, layout string) string {
	if t.IsZero() {
		return "-"
	}
	return t.In(kst).Format(layout)
}

// formatRoomTime formats when a room starts. An on-demand room has no such time.
func formatRoomTime(t time.Time, layout string) string {
	if t.IsZero() {
		return "99:99"
	}
	return formatTime(t, layout)
}

// formatDay returns the date of t as a heading.
func formatDay(t time.Time) string {
	t = t.In(kst)
	return fmt.Sprintf("%s %s요일", t.Format("2006년 1월 2일"), weekdays[t.Weekday()])
}

// dayHeadings returns a function for the times of a list in order. It returns a
// heading for the first time of each day and an empty string for the others.
func dayHeadings() func(t time.Time) string {
	last := ""
	return func(t time.Time) string {
		day := formatDay(t)
		if day == last {
			return ""
		}
		last = day
		return day
	}
}

var weekdays = [...]string{"일", "월", "화", "수", "목", "금", "토"}

var labels = map[string]string{
	"OPEN": "예약 가능", "LOCKED": "예약 마감", "WAITING": "대기실", "IN_PROGRESS": "면접 중", "FINISHED": "종료", "CANCELED": "취소",
	"OPERATOR": "운영자", "UNDERSTAFFED": "인원 미달",
	"RESERVED": "예약", "ATTENDED": "출석", "NO_SHOW": "노쇼", "DROPPED_OUT": "중도 이탈",
	"MEMBER": "본인 취소", "ROOM_CANCELED": "방 취소",
	"INTERVIEWEE": "면접자", "INTERVIEWER": "면접관", "PERSONALITY": "인성 면접", "REGULAR": "정규방", "ON_DEMAND": "자유방",
	"ACTIVE": "정상", "RESTRICTED": "이용 제한",

	"CARRYOVER": "이월", "SIGNUP": "가입", "RESERVE": "예약", "REFUND": "환불", "REFUND_REVERSAL": "환불 취소", "REWARD": "보상",
	"ADMIN_GRANT": "운영자 지급", "ADMIN_REVOKE": "운영자 회수",

	"ROOM_CANCEL": "면접방 취소", "OUTAGE_COMPENSATE": "장애 보상", "ROOM_CREATE": "면접방 등록", "ROOM_START": "면접 시작",
	"TICKET_GRANT": "면접권 지급", "TICKET_REVOKE": "면접권 회수", "WARNING_CANCEL": "노쇼 경고 취소", "RESTRICTION_LIFT": "이용 제한 해제",
	"NOTICE_CREATE": "공지사항 등록", "NOTICE_UPDATE": "공지사항 수정", "NOTICE_DELETE": "공지사항 삭제", "CHAT_DELETE": "메시지 삭제",

	"title": "제목", "content": "본문", "pinned": "고정 여부", "deleted": "삭제 여부", "status": "상태",
	"roomType": "면접 종류", "scheduleType": "운영 방식", "startsAt": "시작 시각", "opensAt": "공개 시각", "intervieweeSeats": "면접자 정원", "interviewerSeats": "면접관 정원",
	"roomRequestId": "개설 요청 ID", "ticketBalance": "면접권 잔액", "warningCount": "경고 횟수", "restrictedUntil": "제한 만료 시각",
}

// label returns the Korean name of a value from core, or the value itself if it
// has no name here.
func label(v any) string {
	s := fmt.Sprint(v)
	if l, ok := labels[s]; ok {
		return l
	}
	return s
}

// roomStatuses are the statuses of a room in the order it goes through them.
var roomStatuses = []string{"OPEN", "LOCKED", "WAITING", "IN_PROGRESS", "FINISHED", "CANCELED"}

// statusColors holds the statuses that stand out in a list. The others are gray.
var statusColors = map[core.Status]string{
	"OPEN": "violet", "WAITING": "sky", "IN_PROGRESS": "green",
	"RESERVED": "violet", "ATTENDED": "green", "NO_SHOW": "red", "DROPPED_OUT": "red",
	"RESTRICTED": "red",
}

// isDestructiveAction reports whether an audit action cannot be undone.
func isDestructiveAction(action string) bool {
	switch action {
	case "ROOM_CANCEL", "NOTICE_DELETE", "CHAT_DELETE":
		return true
	default:
		return false
	}
}

// changeText formats a value of a changed field in an audit log.
func changeText(field string, v any) string {
	switch v := v.(type) {
	case nil:
		return "-"
	case bool:
		on, off := "켜짐", "꺼짐"
		switch field {
		case "deleted":
			on, off = "삭제됨", "표시 중"
		case "pinned":
			on, off = "고정", "미고정"
		}
		if v {
			return on
		}
		return off
	case string:
		switch field {
		case "status", "roomType", "scheduleType":
			return label(v)
		case "startsAt", "opensAt", "restrictedUntil":
			if t, err := time.Parse(time.RFC3339, v); err == nil { // if NO error
				return formatTime(t, minuteLayout)
			}
		}
		return v
	default:
		unit := map[string]string{"ticketBalance": "장", "warningCount": "회", "intervieweeSeats": "명", "interviewerSeats": "명"}[field]
		return fmt.Sprint(v) + unit
	}
}
