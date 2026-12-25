package core

import (
	"context"
	"encoding/json/v2"
	"net/http"
	"testing"
	"time"

	"github.com/google/go-cmp/cmp"
)

// TestRequests checks what each method sends. The responses are checked against
// a real core in test/e2e.
func TestRequests(t *testing.T) {
	tests := []struct {
		name     string
		call     func(ctx context.Context, o *Operator) error
		want     string
		wantBody any
	}{
		{
			name: "Rooms",
			call: func(ctx context.Context, o *Operator) error { _, err := o.Rooms(ctx, "2026-12-24"); return err },
			want: "GET /admin/interview-rooms?date=2026-12-24",
		},
		{
			name: "Room",
			call: func(ctx context.Context, o *Operator) error { _, err := o.Room(ctx, 7); return err },
			want: "GET /admin/interview-rooms/7",
		},
		{
			name: "CreateRoom",
			call: func(ctx context.Context, o *Operator) error {
				_, err := o.CreateRoom(ctx, RoomInput{
					Title: "A룸", Type: "PERSONALITY", StartsAt: time.Date(2026, 12, 25, 10, 0, 0, 0, time.UTC), IntervieweeSeats: 2, InterviewerSeats: 1,
				})
				return err
			},
			want:     "POST /admin/interview-rooms",
			wantBody: map[string]any{"title": "A룸", "roomType": "PERSONALITY", "startsAt": "2026-12-25T10:00:00Z", "intervieweeSeats": 2.0, "interviewerSeats": 1.0},
		},
		{
			name: "StartRoom",
			call: func(ctx context.Context, o *Operator) error { return o.StartRoom(ctx, 7) },
			want: "POST /admin/interview-rooms/7/start",
		},
		{
			name:     "CancelRoom",
			call:     func(ctx context.Context, o *Operator) error { return o.CancelRoom(ctx, 7, "점검") },
			want:     "POST /admin/interview-rooms/7/cancel",
			wantBody: map[string]any{"reason": "점검"},
		},
		{
			name:     "CompensateRoom",
			call:     func(ctx context.Context, o *Operator) error { return o.CompensateRoom(ctx, 7, "장애") },
			want:     "POST /admin/interview-rooms/7/compensate",
			wantBody: map[string]any{"reason": "장애"},
		},
		{
			name: "SearchMembers",
			call: func(ctx context.Context, o *Operator) error {
				_, err := o.SearchMembers(ctx, MemberQuery{Query: "하늘"})
				return err
			},
			want:     "POST /admin/members/search",
			wantBody: map[string]any{"query": "하늘"},
		},
		{
			name: "Member",
			call: func(ctx context.Context, o *Operator) error { _, err := o.Member(ctx, 7); return err },
			want: "GET /admin/members/7",
		},
		{
			name: "Reservations",
			call: func(ctx context.Context, o *Operator) error { _, err := o.Reservations(ctx, 7, "p2"); return err },
			want: "GET /admin/members/7/reservations?pageToken=p2",
		},
		{
			name: "TicketTransactions",
			call: func(ctx context.Context, o *Operator) error { _, err := o.TicketTransactions(ctx, 7, ""); return err },
			want: "GET /admin/members/7/ticket-transactions",
		},
		{
			name: "AdjustTickets",
			call: func(ctx context.Context, o *Operator) error {
				return o.AdjustTickets(ctx, 7, TicketAdjustment{RequestID: "id", Type: "GRANT", Count: 2, Reason: "보상"})
			},
			want:     "POST /admin/members/7/adjust-tickets",
			wantBody: map[string]any{"requestId": "id", "type": "GRANT", "count": float64(2), "reason": "보상"},
		},
		{
			name:     "CancelWarning",
			call:     func(ctx context.Context, o *Operator) error { return o.CancelWarning(ctx, 7, "id", "오류") },
			want:     "POST /admin/members/7/cancel-warning",
			wantBody: map[string]any{"requestId": "id", "reason": "오류"},
		},
		{
			name:     "LiftRestriction",
			call:     func(ctx context.Context, o *Operator) error { return o.LiftRestriction(ctx, 7, "오류") },
			want:     "POST /admin/members/7/lift-restriction",
			wantBody: map[string]any{"reason": "오류"},
		},
		{
			name: "Notices",
			call: func(ctx context.Context, o *Operator) error { _, err := o.Notices(ctx); return err },
			want: "GET /notices",
		},
		{
			name: "CreateNotice",
			call: func(ctx context.Context, o *Operator) error {
				return o.CreateNotice(ctx, NoticeInput{Title: "제목", Content: "본문"})
			},
			want:     "POST /admin/notices",
			wantBody: map[string]any{"title": "제목", "content": "본문", "pinned": false},
		},
		{
			name: "UpdateNotice",
			call: func(ctx context.Context, o *Operator) error {
				return o.UpdateNotice(ctx, 7, NoticeInput{Title: "제목", Content: "본문", Pinned: true})
			},
			want:     "PATCH /admin/notices/7",
			wantBody: map[string]any{"title": "제목", "content": "본문", "pinned": true},
		},
		{
			name:     "DeleteNotice",
			call:     func(ctx context.Context, o *Operator) error { return o.DeleteNotice(ctx, 7, "중복") },
			want:     "POST /admin/notices/7/delete",
			wantBody: map[string]any{"reason": "중복"},
		},
		{
			name: "SearchChat",
			call: func(ctx context.Context, o *Operator) error {
				_, err := o.SearchChat(ctx, ChatQuery{From: "2026-12-17", To: "2026-12-24", Deleted: new(false)})
				return err
			},
			want:     "POST /admin/chat-messages/search",
			wantBody: map[string]any{"from": "2026-12-17", "to": "2026-12-24", "deleted": false},
		},
		{
			name:     "DeleteChat_of_withdrawn_sender",
			call:     func(ctx context.Context, o *Operator) error { return o.DeleteChat(ctx, 7, "") },
			want:     "POST /admin/chat-messages/7/delete",
			wantBody: map[string]any{},
		},
		{
			name: "AuditLogs",
			call: func(ctx context.Context, o *Operator) error {
				_, err := o.AuditLogs(ctx, AuditQuery{Action: "ROOM_CANCEL", MemberID: "7"})
				return err
			},
			want: "GET /admin/audit-logs?action=ROOM_CANCEL&memberId=7",
		},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			f, c := newFakeAuth(t)
			var got string
			var gotBody any
			f.HandleFunc("/api/v1/", func(w http.ResponseWriter, r *http.Request) {
				got = r.Method + " " + r.URL.RequestURI()[len("/api/v1"):]
				if r.ContentLength != 0 {
					if err := json.UnmarshalRead(r.Body, &gotBody); err != nil {
						t.Errorf("%s has a malformed body: %v", got, err)
					}
				}
				write(w, "{}")
			})
			if err := tt.call(t.Context(), mustLogin(t, c)); err != nil {
				t.Fatalf("%s() failed: %v", tt.name, err)
			}
			if got != tt.want {
				t.Errorf("%s() sent %s, want %s", tt.name, got, tt.want)
			}
			if diff := cmp.Diff(tt.wantBody, gotBody); diff != "" {
				t.Errorf("%s() body mismatch (-want +got):\n%s", tt.name, diff)
			}
		})
	}
}

func TestNullFields(t *testing.T) {
	f, c := newFakeAuth(t)
	f.HandleFunc("GET /api/v1/admin/members/7", func(w http.ResponseWriter, _ *http.Request) {
		write(w, `{"memberId":7,"nickname":null,"createdAt":"2026-12-01T03:00:00Z","restrictedUntil":null}`)
	})
	got, err := mustLogin(t, c).Member(t.Context(), 7)
	if err != nil {
		t.Fatalf("Member() failed: %v", err)
	}
	want := &MemberDetail{MemberID: 7, CreatedAt: time.Date(2026, 12, 1, 3, 0, 0, 0, time.UTC)}
	if diff := cmp.Diff(want, got); diff != "" {
		t.Errorf("Member() mismatch (-want +got):\n%s", diff)
	}
}
