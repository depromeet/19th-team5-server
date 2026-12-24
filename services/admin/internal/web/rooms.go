package web

import (
	"cmp"
	"context"
	"errors"
	"fmt"
	"net/http"
	"slices"
	"time"

	"github.com/depromeet/19th-team5-server/services/admin/internal/core"
)

type roomsData struct {
	Date, Prev, Next, Today string
	Status                  string
	// Now is when the statuses were read.
	Now   time.Time
	Error string
	Rooms []*core.Room
}

// NotCreated reports whether the date is after the last day that has rooms.
func (d roomsData) NotCreated() bool { return d.Date > today(1) }

func (s *server) listRooms(w http.ResponseWriter, r *http.Request, sess *session) error {
	day, err := time.ParseInLocation(dateLayout, r.FormValue("date"), kst)
	if err != nil {
		day = time.Now().In(kst)
	}
	d := roomsData{
		Date:   day.Format(dateLayout),
		Prev:   day.AddDate(0, 0, -1).Format(dateLayout),
		Next:   day.AddDate(0, 0, 1).Format(dateLayout),
		Today:  today(0),
		Status: r.FormValue("status"),
		Now:    time.Now(),
	}
	d.Rooms, err = sess.operator.Rooms(r.Context(), d.Date, d.Status)
	if d.Error, err = s.loadError(r.Context(), err); err != nil {
		return err
	}
	s.render(w, sess, http.StatusOK, "rooms", view{Title: "면접방 관리", Menu: "/rooms", Data: d})
	return nil
}

type roomData struct {
	*core.RoomDetail
	// Cancel is nil if the room cannot be canceled.
	Cancel *roomCancelDialog
	// Compensate is nil if the room cannot be compensated.
	Compensate *compensateDialog
}

type roomCancelDialog struct {
	dialog
	Reservations, Interviewees int
}

type compensateDialog struct {
	dialog
	Rows []compensateRow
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
	d := roomData{RoomDetail: room}
	if room.Status == core.RoomOpen || room.Status == core.RoomLocked {
		d.Cancel = &roomCancelDialog{dialog: newDialog("cancel", pageURL(r, "/cancel"), f)}
		for _, p := range room.Participants {
			if p.Status != core.ReservationMade {
				continue
			}
			d.Cancel.Reservations++
			if p.Role == core.Interviewee {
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
	return s.finish(w, r, sess, err, "compensate", "참가자 모두에게 장애 보상을 했습니다.", func(f *failure) error {
		return s.renderRoom(w, r, sess, f)
	})
}
