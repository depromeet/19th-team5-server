package web

import (
	"cmp"
	"context"
	"errors"
	"fmt"
	"net/http"
	"slices"
	"strconv"
	"strings"
	"time"

	"github.com/depromeet/19th-team5-server/services/admin/internal/core"
)

type roomsData struct {
	Day   time.Time
	Today string
	// Week holds the days around Day.
	Week   []time.Time
	Status string
	// Filters counts the rooms of the day by status. It is empty if the day has
	// no rooms.
	Filters []roomFilter
	// Now is when the statuses were read.
	Now   time.Time
	Error string
	Rooms []*core.Room

	Create createDialog
}

// roomSlots are the hours that rooms start at (policy RSV-04).
var roomSlots = []string{"09", "10", "11", "14", "15", "16", "19", "20", "21"}

// bookingCloses is how long before a room starts its booking closes (policy
// RSV-05).
const bookingCloses = time.Hour

type createDialog struct {
	dialog
	// MinDate is the first day that still has an hour to choose.
	MinDate string
	// PageDate is the day of the page, which Taken is about.
	PageDate string
	Slots    []roomSlot
	Input    createForm
}

type roomSlot struct {
	Hour string
	// Taken reports whether the day of the page has a room at this hour.
	Taken bool
}

type createForm struct {
	OnDemand                                               bool
	Date, Hour, Title, OpensAt, Interviewees, Interviewers string
}

func newCreateDialog(r *http.Request, day time.Time, rooms []*core.Room, f *failure) createDialog {
	d := createDialog{
		dialog: newDialog("new", pageURL(r, ""), f),
		// The last room of a day starts at 21:00, three hours before the next.
		MinDate:  time.Now().Add(bookingCloses + 3*time.Hour).In(kst).Format(dateLayout),
		PageDate: day.Format(dateLayout),
	}
	d.Input = createForm{Date: max(d.PageDate, d.MinDate), Interviewees: "2", Interviewers: "2"}
	if d.Open {
		d.Input = createForm{
			OnDemand: f.form.Get("schedule") == core.OnDemand,
			Date:     cmp.Or(f.form.Get("day"), d.Input.Date), Hour: f.form.Get("hour"), Title: f.form.Get("title"), OpensAt: f.form.Get("opensAt"),
			Interviewees: f.form.Get("interviewees"), Interviewers: f.form.Get("interviewers"),
		}
	}
	for _, hour := range roomSlots {
		d.Slots = append(d.Slots, roomSlot{Hour: hour, Taken: slices.ContainsFunc(rooms, func(room *core.Room) bool {
			return room.Status != core.RoomCanceled && formatTime(room.StartsAt, "15:04") == hour+":00"
		})})
	}
	return d
}

// roomFilter is a choice of the status filter. An empty status means all rooms.
type roomFilter struct {
	Status string
	Count  int
}

// NotCreated reports whether the date is after the last day that has rooms.
func (d roomsData) NotCreated() bool { return d.Day.Format(dateLayout) > today(1) }

func (s *server) listRooms(w http.ResponseWriter, r *http.Request, sess *session) error {
	return s.renderRooms(w, r, sess, nil)
}

func (s *server) renderRooms(w http.ResponseWriter, r *http.Request, sess *session, f *failure) error {
	q := r.URL.Query()
	day, err := time.ParseInLocation(dateLayout, q.Get("date"), kst)
	if err != nil {
		day, _ = time.ParseInLocation(dateLayout, today(0), kst)
	}
	d := roomsData{Day: day, Today: today(0), Status: q.Get("status"), Now: time.Now()}
	for i := -3; i <= 3; i++ {
		d.Week = append(d.Week, day.AddDate(0, 0, i))
	}
	rooms, err := sess.operator.Rooms(r.Context(), day.Format(dateLayout))
	if d.Error, err = s.loadError(r.Context(), err); err != nil {
		return err
	}
	counts := map[string]int{}
	for _, room := range rooms {
		counts[string(room.Status)]++
		if d.Status == "" || d.Status == string(room.Status) {
			d.Rooms = append(d.Rooms, room)
		}
	}
	if len(rooms) > 0 {
		d.Filters = append(d.Filters, roomFilter{Count: len(rooms)})
		for _, status := range roomStatuses {
			if counts[status] > 0 || status == d.Status {
				d.Filters = append(d.Filters, roomFilter{Status: status, Count: counts[status]})
			}
		}
	}
	d.Create = newCreateDialog(r, day, rooms, f)
	s.render(w, sess, f.status(), "rooms", view{Title: "면접방", Menu: "/rooms", Data: d})
	return nil
}

func (s *server) createRoom(w http.ResponseWriter, r *http.Request, sess *session) error {
	var id int64
	in, err := roomInput(r)
	if err == nil { // if NO error
		id, err = sess.operator.CreateRoom(r.Context(), in)
	}
	if err != nil {
		return s.finish(w, r, sess, err, "new", "", func(f *failure) error {
			return s.renderRooms(w, r, sess, f)
		})
	}
	sess.setFlash("면접방을 만들었습니다.")
	http.Redirect(w, r, fmt.Sprintf("/rooms/%d", id), http.StatusSeeOther) //nolint:gosec // The path is one of this server's.
	return nil
}

// roomInput returns the room that the form of r describes.
func roomInput(r *http.Request) (core.RoomInput, error) {
	invalid := func(detail string) (core.RoomInput, error) {
		return core.RoomInput{}, &core.Error{Status: http.StatusBadRequest, Detail: detail}
	}
	// Core rejects the zero seats of a malformed number.
	interviewees, _ := strconv.Atoi(r.PostFormValue("interviewees"))
	interviewers, _ := strconv.Atoi(r.PostFormValue("interviewers"))
	title := strings.TrimSpace(r.PostFormValue("title"))
	if r.PostFormValue("schedule") == core.OnDemand {
		return core.RoomInput{
			Title:            cmp.Or(title, "시연 면접"),
			Type:             "PERSONALITY",
			ScheduleType:     core.OnDemand,
			IntervieweeSeats: interviewees,
			InterviewerSeats: interviewers,
		}, nil
	}
	startsAt, err := time.ParseInLocation(dateLayout+" 15", r.PostFormValue("day")+" "+r.PostFormValue("hour"), kst)
	if err != nil {
		return invalid("날짜와 시작 시각을 선택해 주세요.")
	}
	if time.Until(startsAt) <= bookingCloses {
		return invalid("예약이 마감된 시각입니다. 시작 1시간 전까지의 시각만 선택할 수 있습니다.")
	}
	in := core.RoomInput{
		Title:            cmp.Or(title, startsAt.Format("인성 면접 15:04")),
		Type:             "PERSONALITY",
		StartsAt:         startsAt,
		IntervieweeSeats: interviewees,
		InterviewerSeats: interviewers,
	}
	if v := r.PostFormValue("opensAt"); v != "" {
		if in.OpensAt, err = time.ParseInLocation("2006-01-02T15:04", v, kst); err != nil {
			return invalid("공개 시각을 올바르게 입력해 주세요.")
		}
	}
	return in, nil
}

type roomData struct {
	*core.RoomDetail
	// Now is when the room was read, used to show whether it is already public.
	Now time.Time
	// Start is nil if the room cannot be started.
	Start *dialog
	// Understaffed reports whether the room only lacks the reservations it needs
	// to start.
	Understaffed bool
	// Cancel is nil if the room cannot be canceled.
	Cancel *roomCancelDialog
	// Compensate is nil if the room cannot be compensated.
	Compensate *compensateDialog
}

// ListDay returns the day whose list has the room.
func (d roomData) ListDay() time.Time {
	if d.StartsAt.IsZero() {
		return d.OpensAt
	}
	return d.StartsAt
}

type roomCancelDialog struct {
	dialog
	// Interviewees counts those who get a ticket back.
	Reservations, Interviewees int
}

type compensateDialog struct {
	dialog
	Rows []compensateRow
}

// HasRecent reports whether any participant was already compensated since the
// room started.
func (d compensateDialog) HasRecent() bool {
	return slices.ContainsFunc(d.Rows, func(r compensateRow) bool { return r.Recent > 0 })
}

// compensateRow shows what a compensation changes for one participant.
type compensateRow struct {
	*core.Participant
	Member *core.MemberDetail
	// Recent counts the compensations since the room started.
	Recent int
}

// Lifts reports whether taking back one warning also ends the restriction.
func (r compensateRow) Lifts() bool { return liftsRestriction(r.Member) }

func (s *server) showRoom(w http.ResponseWriter, r *http.Request, sess *session) error {
	return s.renderRoom(w, r, sess, nil)
}

func (s *server) renderRoom(w http.ResponseWriter, r *http.Request, sess *session, f *failure) error {
	id, err := pathID(r)
	if err != nil {
		return err
	}
	room, err := sess.operator.Room(r.Context(), id)
	if err != nil {
		return err
	}
	d := roomData{RoomDetail: room, Now: time.Now()}
	onDemand := room.StartsAt.IsZero()
	if onDemand && room.Status == core.RoomOpen {
		if room.Seats["INTERVIEWEE"].Reserved > 0 && room.Seats["INTERVIEWER"].Reserved > 0 {
			d.Start = new(newDialog("start", pageURL(r, "/start"), f))
		} else {
			d.Understaffed = true
		}
	}
	if room.Status == core.RoomOpen || room.Status == core.RoomLocked {
		d.Cancel = &roomCancelDialog{dialog: newDialog("cancel", pageURL(r, "/cancel"), f)}
		for _, p := range room.Participants {
			// Members attend an on-demand room before it starts.
			if p.Status != core.ReservationMade && p.Status != core.Attended {
				continue
			}
			d.Cancel.Reservations++
			if p.Role == core.Interviewee && !onDemand {
				d.Cancel.Interviewees++
			}
		}
	}
	if room.CompensationStatus == core.CompensationAvailable {
		rows, err := compensateRows(r.Context(), sess.operator, room)
		if err != nil {
			return err
		}
		d.Compensate = &compensateDialog{dialog: newDialog("compensate", pageURL(r, "/compensate"), f), Rows: rows}
	}
	s.render(w, sess, f.status(), "room", view{Title: room.Title, Menu: "/rooms", Alert: f.alert(), Data: d})
	return nil
}

func compensateRows(ctx context.Context, o *core.Operator, room *core.RoomDetail) ([]compensateRow, error) {
	var rows []compensateRow
	for _, p := range room.Participants {
		if p.Status != core.NoShow {
			continue
		}
		m, err := o.Member(ctx, p.Member.MemberID)
		if e, ok := errors.AsType[*core.Error](err); ok && e.Status == http.StatusNotFound {
			// The member withdrew just now, which excludes them.
			continue
		}
		if err != nil {
			return nil, err
		}
		logs, err := o.AuditLogs(ctx, core.AuditQuery{
			From:     formatTime(room.StartsAt, dateLayout),
			MemberID: fmt.Sprint(p.Member.MemberID),
		})
		if err != nil {
			return nil, err
		}
		row := compensateRow{Participant: p, Member: m}
		for _, l := range logs.Items {
			if l.CreatedAt.After(room.StartsAt) && slices.Contains([]string{core.ActionCompensate, core.ActionGrantTickets, core.ActionCancelWarning}, l.Action) {
				row.Recent++
			}
		}
		rows = append(rows, row)
	}
	slices.SortStableFunc(rows, func(a, b compensateRow) int { return cmp.Compare(a.Role, b.Role) })
	return rows, nil
}

func (s *server) startRoom(w http.ResponseWriter, r *http.Request, sess *session) error {
	id, err := pathID(r)
	if err != nil {
		return err
	}
	err = sess.operator.StartRoom(r.Context(), id)
	return s.finish(w, r, sess, err, "start", "면접을 시작했습니다.", func(f *failure) error {
		return s.renderRoom(w, r, sess, f)
	})
}

func (s *server) cancelRoom(w http.ResponseWriter, r *http.Request, sess *session) error {
	id, err := pathID(r)
	if err != nil {
		return err
	}
	err = sess.operator.CancelRoom(r.Context(), id, multiline(r, "reason"))
	return s.finish(w, r, sess, err, "cancel", "면접방을 취소했습니다.", func(f *failure) error {
		return s.renderRoom(w, r, sess, f)
	})
}

func (s *server) compensateRoom(w http.ResponseWriter, r *http.Request, sess *session) error {
	id, err := pathID(r)
	if err != nil {
		return err
	}
	err = sess.operator.CompensateRoom(r.Context(), id, multiline(r, "reason"))
	return s.finish(w, r, sess, err, "compensate", "참가자 전원에게 장애 보상을 완료했습니다.", func(f *failure) error {
		return s.renderRoom(w, r, sess, f)
	})
}
