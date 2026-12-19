package room

import (
	"context"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"log/slog"
	"maps"
	"slices"
	"strings"
	"sync"
	"testing"
	"testing/synctest"
	"time"

	"github.com/google/go-cmp/cmp"
)

type fakeConn struct {
	mu     sync.Mutex
	sent   []string
	closed bool
	code   int
	reason string
}

func (c *fakeConn) send(msg []byte) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.sent = append(c.sent, string(msg))
}

func (c *fakeConn) close(code int, reason string) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.closed = true
	c.code = code
	c.reason = reason
}

func (c *fakeConn) messages() []string {
	c.mu.Lock()
	defer c.mu.Unlock()
	out := make([]string, len(c.sent))
	copy(out, c.sent)
	return out
}

func (c *fakeConn) closeState() (bool, int, string) {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.closed, c.code, c.reason
}

type fakeStore struct {
	mu       sync.Mutex
	members  []Member
	schedule Schedule
	err      error
	calls    int
	block    chan struct{}
}

func (s *fakeStore) Reservation(ctx context.Context, _ string) (Reservation, error) {
	s.mu.Lock()
	s.calls++
	block := s.block
	res := Reservation{Members: s.members, Schedule: s.schedule}
	err := s.err
	s.mu.Unlock()

	if block != nil {
		select {
		case <-block:
		case <-ctx.Done():
			return Reservation{}, ctx.Err()
		}
	}
	return res, err
}

func defaultMembers() []Member {
	return []Member{
		{MemberID: "m1", Nickname: "Alice", Role: RoleInterviewer, Avatar: "boy"},
		{MemberID: "m2", Nickname: "Bob", Role: RoleInterviewee, Avatar: "girl"},
	}
}

func wireMessage(typ string, payload any) string {
	return string(marshalServerMessage(typ, payload))
}

func wantError(cause, field string) string {
	return wireMessage(typeError, (&parseError{cause: cause, field: field}).payload())
}

func TestParseContractsAndErrors(t *testing.T) {
	tests := []struct {
		name  string
		input string
		cause string
		field string
	}{
		{
			name:  "invalid_utf8",
			input: "{\"type\":\"room.join\",\"payload\":{\"interviewId\":\"\xff\"}}",
			cause: causeInvalidJSON,
		},
		{
			name:  "duplicate_field",
			input: `{"type":"room.join","type":"room.leave"}`,
			cause: causeDuplicateField,
		},
		{
			name:  "payload_not_object",
			input: `{"type":"room.join","payload":[]}`,
			cause: causePayloadNotObject,
			field: "/payload",
		},
		{
			name:  "unknown_type",
			input: `{"type":"room.unknown"}`,
			cause: causeUnknownType,
			field: "/type",
		},
		{
			name:  "wrong_field_type",
			input: `{"type":"room.join","payload":{"interviewId":123}}`,
			cause: causeWrongFieldType,
			field: "/payload/interviewId",
		},
		{
			name:  "case_sensitive_field",
			input: `{"type":"room.join","payload":{"InterviewId":"i1"}}`,
			cause: causeMissingField,
			field: "/payload/interviewId",
		},
		{
			name:  "null_payload_on_join",
			input: `{"type":"room.join","payload":null}`,
			cause: causeMissingField,
			field: "/payload/interviewId",
		},
		{
			name:  "leave_before_join",
			input: `{"type":"room.leave"}`,
			cause: causeNotJoined,
		},
		{
			name:  "set_ready_before_join",
			input: `{"type":"room.setReady","payload":{"ready":true}}`,
			cause: causeNotJoined,
		},
	}

	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			h := newHub(&fakeStore{members: defaultMembers()}, slog.New(slog.DiscardHandler))
			c := &fakeConn{}
			s := h.newSession("m1", c)
			s.handleMessage(t.Context(), []byte(tc.input))

			want := []string{wantError(tc.cause, tc.field)}
			if diff := cmp.Diff(want, c.messages()); diff != "" {
				t.Errorf("handleMessage(%s) diff (-want +got):\n%s", tc.input, diff)
			}
		})
	}
}

func TestRoomJoinIgnoresUnknownFieldsAndRejectsAlreadyJoined(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		h := newHub(&fakeStore{members: defaultMembers()}, slog.New(slog.DiscardHandler))
		c := &fakeConn{}
		s := h.newSession("m1", c)

		s.handleMessage(ctx, []byte(`{"type":"room.join","payload":{"interviewId":"i1","extra":true}}`))
		synctest.Wait()

		s.handleMessage(ctx, []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`))
		synctest.Wait()

		want := []string{
			wireMessage(typeJoined, joinedPayload{ParticipantID: "p1"}),
			wireMessage(typeParticipants, participantsPayload{
				Participants: []participantPayload{
					{ParticipantID: "p1", Nickname: "Alice", Role: RoleInterviewer, Avatar: "boy", State: StateConnected},
				},
			}),
			wantError(causeAlreadyJoined, ""),
		}
		if diff := cmp.Diff(want, c.messages()); diff != "" {
			t.Errorf("handleMessage(room.join, room.join) sent messages diff (-want +got):\n%s", diff)
		}
	})
}

func TestRoomJoinCloseCodes(t *testing.T) {
	tests := []struct {
		name       string
		storeErr   error
		memberID   string
		wantCode   int
		wantReason string
	}{
		{
			name:       "forbidden_member",
			memberID:   "outsider",
			wantCode:   closeForbidden,
			wantReason: "FORBIDDEN",
		},
		{
			name:       "room_not_open",
			storeErr:   ErrNotOpen,
			memberID:   "m1",
			wantCode:   closeRoomNotOpen,
			wantReason: "ROOM_NOT_OPEN",
		},
		{
			name:       "not_found",
			storeErr:   ErrNotFound,
			memberID:   "m1",
			wantCode:   closeForbidden,
			wantReason: "FORBIDDEN",
		},
		{
			name:       "store_failure",
			storeErr:   errors.New("core unavailable"),
			memberID:   "m1",
			wantCode:   closeTryAgainLater,
			wantReason: "Try Again Later",
		},
	}

	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				ctx := t.Context()
				store := &fakeStore{members: defaultMembers(), err: tc.storeErr}
				h := newHub(store, slog.New(slog.DiscardHandler))
				c := &fakeConn{}
				s := h.newSession(tc.memberID, c)

				s.handleMessage(ctx, []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`))
				synctest.Wait()

				closed, code, reason := c.closeState()
				if !closed || code != tc.wantCode || reason != tc.wantReason {
					t.Errorf("handleMessage(room.join) close = (%t, %d, %q), want (true, %d, %q)", closed, code, reason, tc.wantCode, tc.wantReason)
				}
				h.mu.Lock()
				remaining := len(h.rooms)
				h.mu.Unlock()
				if remaining != 0 {
					t.Errorf("len(h.rooms) after the load failed = %d, want 0", remaining)
				}
			})
		})
	}
}

func TestRoomDisconnectReconnectAndGraceExpiry(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		store := &fakeStore{members: defaultMembers()}
		h := newHub(store, slog.New(slog.DiscardHandler))

		c1, c2 := &fakeConn{}, &fakeConn{}
		s1, s2 := h.newSession("m1", c1), h.newSession("m2", c2)
		s1.handleMessage(ctx, []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`))
		synctest.Wait()
		s2.handleMessage(ctx, []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`))
		synctest.Wait()

		// m1 disconnects -> RECONNECTING.
		s1.disconnect(ctx)
		synctest.Wait()

		// m1 reconnects within grace period -> keeps p1 and CONNECTED.
		c1New := &fakeConn{}
		s1New := h.newSession("m1", c1New)
		s1New.handleMessage(ctx, []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`))
		synctest.Wait()

		// Advance past grace period and also post a stale grace-expiry event
		// (simulating a timer callback queued right before reconnect stopped it).
		time.Sleep(defaultGracePeriod + time.Second)
		h.mu.Lock()
		r := h.rooms["i1"]
		h.mu.Unlock()
		r.post(func() { r.handleGraceExpired(ctx, "m1", 1) })
		synctest.Wait()

		// m1 disconnects again and lets grace period expire -> removed from list.
		s1New.disconnect(ctx)
		synctest.Wait()
		time.Sleep(defaultGracePeriod + time.Second)
		synctest.Wait()

		// Verify m1 got p1 again on reconnect.
		var joined joinedPayload
		var env struct {
			Type    string         `json:"type"`
			Payload jsontext.Value `json:"payload"`
		}
		msgs := c1New.messages()
		if len(msgs) < 1 {
			t.Fatalf("c1New.messages() is empty, want room.joined first")
		}
		if err := json.Unmarshal([]byte(msgs[0]), &env); err != nil {
			t.Fatalf("json.Unmarshal(room.joined) failed: %v", err)
		}
		if err := json.Unmarshal(env.Payload, &joined); err != nil {
			t.Fatalf("json.Unmarshal(room.joined payload) failed: %v", err)
		}
		if joined.ParticipantID != "p1" {
			t.Errorf("handleMessage(room.join) after reconnect: participantId = %q, want p1", joined.ParticipantID)
		}

		// Verify c2 saw: [p1,p2 CONN] -> [p1 RECONN, p2 CONN] -> [p1 CONN, p2 CONN] -> [p1 RECONN, p2 CONN] -> [p2 CONN].
		c2Msgs := c2.messages()
		last := c2Msgs[len(c2Msgs)-1]
		wantLast := wireMessage(typeParticipants, participantsPayload{
			Participants: []participantPayload{
				{ParticipantID: "p2", Nickname: "Bob", Role: RoleInterviewee, Avatar: "girl", State: StateConnected},
			},
		})
		if diff := cmp.Diff(wantLast, last); diff != "" {
			t.Errorf("handleGraceExpired(): last room.participants to c2 diff (-want +got):\n%s", diff)
		}

		// m2 leaves -> room is removed, next join re-fetches participants.
		s2.handleMessage(ctx, []byte(`{"type":"room.leave"}`))
		synctest.Wait()
		closed, code, _ := c2.closeState()
		if !closed || code != closeNormal {
			t.Errorf("c2 closeState() = (%t, %d), want (true, %d)", closed, code, closeNormal)
		}
		h.mu.Lock()
		remaining := len(h.rooms)
		h.mu.Unlock()
		if remaining != 0 {
			t.Errorf("len(h.rooms) after all left = %d, want 0", remaining)
		}
		if store.calls != 1 {
			t.Errorf("Reservation() calls = %d, want 1", store.calls)
		}
	})
}

func TestRoomReplaceExistingConnection(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		h := newHub(&fakeStore{members: defaultMembers()}, slog.New(slog.DiscardHandler))

		c1 := &fakeConn{}
		s1 := h.newSession("m1", c1)
		s1.handleMessage(ctx, []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`))
		synctest.Wait()

		c2 := &fakeConn{}
		s2 := h.newSession("m1", c2)
		s2.handleMessage(ctx, []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`))
		synctest.Wait()

		closed, code, reason := c1.closeState()
		if !closed || code != closeReplaced || reason != "REPLACED" {
			t.Errorf("c1 closeState() = (%t, %d, %q), want (true, %d, REPLACED)", closed, code, reason, closeReplaced)
		}

		// Late disconnect of replaced connection must not affect the new connection.
		s1.disconnect(ctx)
		synctest.Wait()
		time.Sleep(defaultGracePeriod + time.Second)
		synctest.Wait()

		h.mu.Lock()
		remaining := len(h.rooms)
		h.mu.Unlock()
		if remaining != 1 {
			t.Errorf("len(h.rooms) after the replaced conn disconnected = %d, want 1", remaining)
		}
	})
}

func TestRoomRejoinAfterLeaveIsListedLast(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		h := newHub(&fakeStore{members: defaultMembers()}, slog.New(slog.DiscardHandler))
		c1, c2 := &fakeConn{}, &fakeConn{}
		s1 := h.newSession("m1", c1)
		s1.handleMessage(ctx, []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`))
		synctest.Wait()
		h.newSession("m2", c2).handleMessage(ctx, []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`))
		synctest.Wait()
		s1.handleMessage(ctx, []byte(`{"type":"room.leave"}`))
		synctest.Wait()

		// m1 keeps p1 but joins after p2.
		h.newSession("m1", &fakeConn{}).handleMessage(ctx, []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`))
		synctest.Wait()

		want := wireMessage(typeParticipants, participantsPayload{Participants: []participantPayload{
			{ParticipantID: "p2", Nickname: "Bob", Role: RoleInterviewee, Avatar: "girl", State: StateConnected},
			{ParticipantID: "p1", Nickname: "Alice", Role: RoleInterviewer, Avatar: "boy", State: StateConnected},
		}})
		msgs := c2.messages()
		if diff := cmp.Diff(want, msgs[len(msgs)-1]); diff != "" {
			t.Errorf("handleMessage(room.join) after leave: room.participants to c2 diff (-want +got):\n%s", diff)
		}
	})
}

func TestRoomShutdownClosesVoice(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		var vr *fakeVoiceRoom
		h := newHub(&fakeStore{members: defaultMembers()}, slog.New(slog.DiscardHandler))
		h.newVoiceRoom = func(send func(ctx context.Context, participantID string, msg []byte)) VoiceRoom {
			vr = &fakeVoiceRoom{send: send}
			return vr
		}
		h.newSession("m1", &fakeConn{}).handleMessage(ctx, []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`))
		synctest.Wait()

		h.shutdown(ctx)

		if diff := cmp.Diff([]string{"close"}, vr.snapshot()); diff != "" {
			t.Errorf("shutdown(): VoiceRoom calls diff (-want +got):\n%s", diff)
		}
	})
}

func TestRoomLoadingWaitsForConcurrentJoinAndDropsDisconnectedWaiter(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		block := make(chan struct{})
		store := &fakeStore{members: defaultMembers(), block: block}
		h := newHub(store, slog.New(slog.DiscardHandler))

		// First client joins with a cancellable context and disconnects while loading.
		ctx1, cancel1 := context.WithCancel(t.Context())
		c1 := &fakeConn{}
		s1 := h.newSession("m1", c1)
		s1.handleMessage(ctx1, []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`))
		synctest.Wait()

		// Second client joins while room is still loading.
		c2 := &fakeConn{}
		s2 := h.newSession("m2", c2)
		s2.handleMessage(t.Context(), []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`))
		synctest.Wait()

		// First client disconnects and cancels its context before core responds.
		cancel1()
		s1.disconnect(ctx1)
		synctest.Wait()

		// Core responds.
		close(block)
		synctest.Wait()

		if len(c1.messages()) != 0 {
			t.Errorf("handleReservationLoaded() sent %v to the disconnected waiter c1, want none", c1.messages())
		}
		wantC2 := []string{
			wireMessage(typeJoined, joinedPayload{ParticipantID: "p1"}),
			wireMessage(typeParticipants, participantsPayload{
				Participants: []participantPayload{
					{ParticipantID: "p1", Nickname: "Bob", Role: RoleInterviewee, Avatar: "girl", State: StateConnected},
				},
			}),
		}
		if diff := cmp.Diff(wantC2, c2.messages()); diff != "" {
			t.Errorf("handleReservationLoaded(): messages to c2 diff (-want +got):\n%s", diff)
		}
		if store.calls != 1 {
			t.Errorf("Reservation() calls = %d, want 1", store.calls)
		}
	})
}

type fakeVoiceRoom struct {
	mu     sync.Mutex
	send   func(ctx context.Context, participantID string, msg []byte)
	events []string
	groups []map[string]string
}

func (v *fakeVoiceRoom) record(e string) {
	v.mu.Lock()
	defer v.mu.Unlock()
	v.events = append(v.events, e)
}

func (v *fakeVoiceRoom) Receive(_ context.Context, pid string, data []byte) {
	v.record("receive:" + pid + ":" + string(data))
}

func (v *fakeVoiceRoom) Leave(_ context.Context, pid string) {
	v.record("leave:" + pid)
}

func (v *fakeVoiceRoom) Disconnect(_ context.Context, pid string) {
	v.record("disconnect:" + pid)
}

func (v *fakeVoiceRoom) Reconnect(_ context.Context, pid string) {
	v.record("reconnect:" + pid)
}

func (v *fakeVoiceRoom) SetGroups(_ context.Context, groups map[string]string) {
	v.mu.Lock()
	defer v.mu.Unlock()
	v.groups = append(v.groups, maps.Clone(groups))
}

func (v *fakeVoiceRoom) Close(context.Context) {
	v.record("close")
}

func (v *fakeVoiceRoom) snapshot() []string {
	v.mu.Lock()
	defer v.mu.Unlock()
	out := make([]string, len(v.events))
	copy(out, v.events)
	return out
}

func (v *fakeVoiceRoom) groupCalls() []map[string]string {
	v.mu.Lock()
	defer v.mu.Unlock()
	out := make([]map[string]string, len(v.groups))
	copy(out, v.groups)
	return out
}

func TestRoomVoiceRoutingAndNotifications(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		var vr *fakeVoiceRoom
		h := newHub(&fakeStore{members: defaultMembers()}, slog.New(slog.DiscardHandler))
		h.newVoiceRoom = func(send func(ctx context.Context, participantID string, msg []byte)) VoiceRoom {
			vr = &fakeVoiceRoom{send: send}
			return vr
		}

		c1 := &fakeConn{}
		s1 := h.newSession("m1", c1)
		// voice.* before join returns not-joined.
		s1.handleMessage(ctx, []byte(`{"type":"voice.join"}`))
		if diff := cmp.Diff([]string{wantError(causeNotJoined, "")}, c1.messages()); diff != "" {
			t.Fatalf("handleMessage(voice.join) before room.join diff (-want +got):\n%s", diff)
		}

		s1.handleMessage(ctx, []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`))
		synctest.Wait()

		// Forward voice.* to VoiceRoom and deliver server voice.* back to conn.
		s1.handleMessage(ctx, []byte(`{"type":"voice.join"}`))
		synctest.Wait()
		vr.send(ctx, "p1", []byte(`{"type":"voice.offer","payload":{"sdp":"v=0","offerId":1}}`))
		synctest.Wait()

		msgs := c1.messages()
		if got := msgs[len(msgs)-1]; got != `{"type":"voice.offer","payload":{"sdp":"v=0","offerId":1}}` {
			t.Errorf("sendToParticipant(p1, voice.offer): last message to c1 = %s, want voice.offer", got)
		}

		// Replace c1 with c1New (4009) -> triggers voice Reconnect; old conn events are ignored.
		c1New := &fakeConn{}
		s1New := h.newSession("m1", c1New)
		s1New.handleMessage(ctx, []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`))
		synctest.Wait()
		s1.handleMessage(ctx, []byte(`{"type":"voice.join"}`))
		s1.handleMessage(ctx, []byte(`{"type":"room.leave"}`))
		s1.disconnect(ctx)
		synctest.Wait()

		// Voice message to unknown participant ID is ignored.
		vr.send(ctx, "unknown", []byte(`{"type":"voice.offer","payload":{"sdp":"v=0","offerId":9}}`))
		synctest.Wait()

		// Disconnect c1New -> voice Disconnect; message while disconnected is dropped.
		s1New.disconnect(ctx)
		synctest.Wait()
		vr.send(ctx, "p1", []byte(`{"type":"voice.offer","payload":{"sdp":"v=0","offerId":2}}`))
		synctest.Wait()

		// m2 joins and explicitly leaves via room.leave -> voice Leave.
		c2 := &fakeConn{}
		s2 := h.newSession("m2", c2)
		s2.handleMessage(ctx, []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`))
		synctest.Wait()
		s2.handleMessage(ctx, []byte(`{"type":"room.leave"}`))
		synctest.Wait()

		// Grace expires -> voice Leave.
		time.Sleep(defaultGracePeriod + time.Second)
		synctest.Wait()

		// Disconnect before joining is a no-op.
		c3 := &fakeConn{}
		h.newSession("m2", c3).disconnect(ctx)

		wantEvents := []string{
			`receive:p1:{"type":"voice.join"}`,
			"reconnect:p1",
			"disconnect:p1",
			"leave:p2",
			"leave:p1",
		}
		if diff := cmp.Diff(wantEvents, vr.snapshot()); diff != "" {
			t.Errorf("VoiceRoom calls diff (-want +got):\n%s", diff)
		}
	})
}

func TestRoomQueuedJoinAfterLeaveKeepsRoomAndLoadFailureClosesQueuedJoin(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		h := newHub(&fakeStore{members: defaultMembers()}, slog.New(slog.DiscardHandler))

		c1 := &fakeConn{}
		s1 := h.newSession("m1", c1)
		s1.handleMessage(ctx, []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`))
		synctest.Wait()

		// Queue handleLeave followed immediately by handleJoin on the same room
		// while blocking the room goroutine so both sit in r.queue together.
		h.mu.Lock()
		r := h.rooms["i1"]
		h.mu.Unlock()

		release := make(chan struct{})
		r.post(func() { <-release })
		synctest.Wait()

		c2 := &fakeConn{}
		s2 := h.newSession("m2", c2)
		r.post(func() { r.handleLeave(ctx, "m1", c1) })
		r.post(func() { r.handleJoin(ctx, s2) })
		close(release)
		synctest.Wait()

		h.mu.Lock()
		gotRoom := h.rooms["i1"]
		h.mu.Unlock()
		if gotRoom != r {
			t.Errorf("h.rooms[i1] after removeIfEmpty() with a queued join = %p, want %p", gotRoom, r)
		}

		// A queued join arriving after handleReservationLoaded failed gets the
		// same close code (4012) rather than 4003.
		hFail := newHub(&fakeStore{err: ErrNotOpen}, slog.New(slog.DiscardHandler))
		rFail := newRoom(hFail, "i2")
		hFail.mu.Lock()
		hFail.rooms["i2"] = rFail
		hFail.mu.Unlock()

		cFail := &fakeConn{}
		sFail := hFail.newSession("m1", cFail)
		rFail.post(func() { rFail.handleReservationLoaded(ctx, Reservation{}, ErrNotOpen) })
		rFail.post(func() { rFail.handleJoin(ctx, sFail) })
		synctest.Wait()

		closed, code, reason := cFail.closeState()
		if !closed || code != closeRoomNotOpen || reason != "ROOM_NOT_OPEN" {
			t.Errorf("queued join after load failure close = (%t, %d, %q), want (true, %d, ROOM_NOT_OPEN)", closed, code, reason, closeRoomNotOpen)
		}
	})
}

func TestRoomSetReady(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		h := newHub(&fakeStore{members: defaultMembers()}, slog.New(slog.DiscardHandler))

		c1, c2 := &fakeConn{}, &fakeConn{}
		s1, s2 := h.newSession("m1", c1), h.newSession("m2", c2)
		s1.handleMessage(ctx, []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`))
		synctest.Wait()
		s2.handleMessage(ctx, []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`))
		synctest.Wait()

		// Malformed room.setReady payloads return INVALID_MESSAGE.
		c1BeforeErr := len(c1.messages())
		s1.handleMessage(ctx, []byte(`{"type":"room.setReady","payload":{}}`))
		s1.handleMessage(ctx, []byte(`{"type":"room.setReady","payload":{"ready":"yes"}}`))
		wantErrs := []string{
			wantError(causeMissingField, "/payload/ready"),
			wantError(causeWrongFieldType, "/payload/ready"),
		}
		if diff := cmp.Diff(wantErrs, c1.messages()[c1BeforeErr:]); diff != "" {
			t.Errorf("handleMessage(malformed room.setReady) errors diff (-want +got):\n%s", diff)
		}

		// Set ready true -> broadcasts to all; duplicate true is ignored; false -> broadcasts.
		c1Before := len(c1.messages())
		c2Before := len(c2.messages())
		s1.handleMessage(ctx, []byte(`{"type":"room.setReady","payload":{"ready":true}}`))
		synctest.Wait()
		s1.handleMessage(ctx, []byte(`{"type":"room.setReady","payload":{"ready":true}}`))
		synctest.Wait()
		s1.handleMessage(ctx, []byte(`{"type":"room.setReady","payload":{"ready":false}}`))
		synctest.Wait()

		wantToggle := []string{
			wireMessage(typeParticipants, participantsPayload{
				Participants: []participantPayload{
					{ParticipantID: "p1", Nickname: "Alice", Role: RoleInterviewer, Avatar: "boy", State: StateConnected, Ready: true},
					{ParticipantID: "p2", Nickname: "Bob", Role: RoleInterviewee, Avatar: "girl", State: StateConnected, Ready: false},
				},
			}),
			wireMessage(typeParticipants, participantsPayload{
				Participants: []participantPayload{
					{ParticipantID: "p1", Nickname: "Alice", Role: RoleInterviewer, Avatar: "boy", State: StateConnected, Ready: false},
					{ParticipantID: "p2", Nickname: "Bob", Role: RoleInterviewee, Avatar: "girl", State: StateConnected, Ready: false},
				},
			}),
		}
		if diff := cmp.Diff(wantToggle, c1.messages()[c1Before:]); diff != "" {
			t.Errorf("handleMessage(room.setReady): broadcasts to c1 diff (-want +got):\n%s", diff)
		}
		if diff := cmp.Diff(wantToggle, c2.messages()[c2Before:]); diff != "" {
			t.Errorf("handleMessage(room.setReady): broadcasts to c2 diff (-want +got):\n%s", diff)
		}

		// Set ready true, then verify grace reconnect and 4009 replacement keep ready=true.
		s1.handleMessage(ctx, []byte(`{"type":"room.setReady","payload":{"ready":true}}`))
		synctest.Wait()

		s1.disconnect(ctx)
		synctest.Wait()

		c1Reconn := &fakeConn{}
		s1Reconn := h.newSession("m1", c1Reconn)
		s1Reconn.handleMessage(ctx, []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`))
		synctest.Wait()

		wantReadyTrue := wireMessage(typeParticipants, participantsPayload{
			Participants: []participantPayload{
				{ParticipantID: "p1", Nickname: "Alice", Role: RoleInterviewer, Avatar: "boy", State: StateConnected, Ready: true},
				{ParticipantID: "p2", Nickname: "Bob", Role: RoleInterviewee, Avatar: "girl", State: StateConnected, Ready: false},
			},
		})
		if diff := cmp.Diff(wantReadyTrue, c1Reconn.messages()[len(c1Reconn.messages())-1]); diff != "" {
			t.Errorf("handleMessage(room.join) after reconnecting within grace: participants diff (-want +got):\n%s", diff)
		}

		c1Repl := &fakeConn{}
		s1Repl := h.newSession("m1", c1Repl)
		s1Repl.handleMessage(ctx, []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`))
		synctest.Wait()
		if diff := cmp.Diff(wantReadyTrue, c1Repl.messages()[len(c1Repl.messages())-1]); diff != "" {
			t.Errorf("handleMessage(room.join) replacing the connection: participants diff (-want +got):\n%s", diff)
		}

		// Late room.setReady from replaced connection is ignored.
		c2Count := len(c2.messages())
		s1Reconn.handleMessage(ctx, []byte(`{"type":"room.setReady","payload":{"ready":false}}`))
		synctest.Wait()
		if len(c2.messages()) != c2Count {
			t.Errorf("replaced conn room.setReady triggered %d broadcasts, want 0", len(c2.messages())-c2Count)
		}

		// Explicit leave removes participant; late room.setReady after leave is ignored,
		// and rejoining resets ready to false.
		s1Repl.handleMessage(ctx, []byte(`{"type":"room.leave"}`))
		synctest.Wait()
		c2Count = len(c2.messages())
		s1Repl.handleMessage(ctx, []byte(`{"type":"room.setReady","payload":{"ready":true}}`))
		synctest.Wait()
		if len(c2.messages()) != c2Count {
			t.Errorf("left conn room.setReady triggered %d broadcasts, want 0", len(c2.messages())-c2Count)
		}

		c1Again := &fakeConn{}
		s1Again := h.newSession("m1", c1Again)
		s1Again.handleMessage(ctx, []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`))
		synctest.Wait()

		var env struct {
			Payload participantsPayload `json:"payload"`
		}
		lastMsg := c1Again.messages()[len(c1Again.messages())-1]
		if err := json.Unmarshal([]byte(lastMsg), &env); err != nil {
			t.Fatalf("json.Unmarshal(room.participants after rejoin) failed: %v", err)
		}
		var gotP1 participantPayload
		var found bool
		for _, p := range env.Payload.Participants {
			if p.ParticipantID == "p1" {
				gotP1 = p
				found = true
				break
			}
		}
		if !found {
			t.Fatalf("p1 missing after rejoin: %+v", env.Payload.Participants)
		}
		wantP1 := participantPayload{
			ParticipantID: "p1",
			Nickname:      "Alice",
			Role:          RoleInterviewer,
			Avatar:        "boy",
			State:         StateConnected,
			Ready:         false,
		}
		if diff := cmp.Diff(wantP1, gotP1); diff != "" {
			t.Errorf("p1 after leave+rejoin diff (-want +got):\n%s", diff)
		}
	})
}

type fakeSpaceRoom struct {
	mu     sync.Mutex
	events []string
}

func (s *fakeSpaceRoom) record(e string) {
	s.mu.Lock()
	s.events = append(s.events, e)
	s.mu.Unlock()
}

func (s *fakeSpaceRoom) Join(_ context.Context, pid string) {
	s.record("join:" + pid)
}

func (s *fakeSpaceRoom) Receive(_ context.Context, pid string, data []byte) {
	s.record("recv:" + pid + ":" + string(data))
}

func (s *fakeSpaceRoom) Leave(_ context.Context, pid string) {
	s.record("leave:" + pid)
}

func (s *fakeSpaceRoom) snapshot() []string {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := make([]string, len(s.events))
	copy(out, s.events)
	return out
}

func TestSpaceRoutingAndLifecycle(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		store := &fakeStore{members: []Member{
			{MemberID: "m1", Nickname: "Alice", Role: RoleInterviewer, Avatar: "boy"},
			{MemberID: "m2", Nickname: "Bob", Role: RoleInterviewee, Avatar: "girl"},
			{MemberID: "m3", Nickname: "Carol", Role: RoleInterviewee, Avatar: "boy"},
		}}
		h := newHub(store, slog.New(slog.DiscardHandler))
		var sr *fakeSpaceRoom
		h.newSpaceRoom = func(_ func(ctx context.Context, participantID string, msg []byte)) SpaceRoom {
			sr = &fakeSpaceRoom{}
			return sr
		}

		moveMsg := `{"type":"space.move","payload":{"x":1,"z":2,"yawRad":0,"pose":"STAND"}}`

		// Before join: space.move returns room.error not-joined.
		c1 := &fakeConn{}
		s1 := h.newSession("m1", c1)
		s1.handleMessage(ctx, []byte(moveMsg))
		wantNotJoined := wireMessage(typeError, (&parseError{cause: causeNotJoined}).payload())
		if diff := cmp.Diff([]string{wantNotJoined}, c1.messages()); diff != "" {
			t.Errorf("handleMessage(space.move) before room.join diff (-want +got):\n%s", diff)
		}

		// Join p1, p2, p3 into the same room so the room stays alive across individual leaves.
		s1.handleMessage(ctx, []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`))
		synctest.Wait()
		c2 := &fakeConn{}
		s2 := h.newSession("m2", c2)
		s2.handleMessage(ctx, []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`))
		synctest.Wait()
		c3 := &fakeConn{}
		s3 := h.newSession("m3", c3)
		s3.handleMessage(ctx, []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`))
		synctest.Wait()

		// Joined p1 sends space.move -> Receive.
		s1.handleMessage(ctx, []byte(moveMsg))
		synctest.Wait()

		// Disconnect (grace period) does not call Leave; reconnect within grace calls Join.
		s1.disconnect(ctx)
		synctest.Wait()
		c1Reconn := &fakeConn{}
		s1Reconn := h.newSession("m1", c1Reconn)
		s1Reconn.handleMessage(ctx, []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`))
		synctest.Wait()

		// 4009 replacement calls Join, and late space.move on replaced conn is ignored.
		c1Repl := &fakeConn{}
		s1Repl := h.newSession("m1", c1Repl)
		s1Repl.handleMessage(ctx, []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`))
		synctest.Wait()
		s1Reconn.handleMessage(ctx, []byte(moveMsg))
		synctest.Wait()

		// Explicit leave calls Leave.
		s1Repl.handleMessage(ctx, []byte(`{"type":"room.leave"}`))
		synctest.Wait()

		// Grace expiry on p2 calls Leave.
		s2.disconnect(ctx)
		synctest.Wait()
		time.Sleep(defaultGracePeriod)
		synctest.Wait()

		// Hub shutdown drops the space state without calling Leave for p3.
		h.shutdown(ctx)

		wantEvents := []string{
			"join:p1",
			"join:p2",
			"join:p3",
			"recv:p1:" + moveMsg,
			"join:p1",
			"join:p1",
			"leave:p1",
			"leave:p2",
		}
		if diff := cmp.Diff(wantEvents, sr.snapshot()); diff != "" {
			t.Errorf("SpaceRoom calls diff (-want +got):\n%s", diff)
		}
	})
}

type fakeInterviewRoom struct {
	interviewID   string
	reservation   Reservation
	onStageChange func(ctx context.Context, stage string)

	mu     sync.Mutex
	events []string
}

func (f *fakeInterviewRoom) record(e string) {
	f.mu.Lock()
	f.events = append(f.events, e)
	f.mu.Unlock()
}

func (f *fakeInterviewRoom) Join(_ context.Context, pid, role string) {
	f.record("join:" + pid + ":" + role)
}

func (f *fakeInterviewRoom) Receive(_ context.Context, pid string, data []byte) {
	f.record("recv:" + pid + ":" + string(data))
}

func (f *fakeInterviewRoom) Leave(_ context.Context, pid string) {
	f.record("leave:" + pid)
}

func (f *fakeInterviewRoom) Dropout(_ context.Context, pid string) {
	f.record("dropout:" + pid)
}

func (f *fakeInterviewRoom) Close() {
	f.record("close")
}

func (f *fakeInterviewRoom) snapshot() []string {
	f.mu.Lock()
	defer f.mu.Unlock()
	out := make([]string, len(f.events))
	copy(out, f.events)
	return out
}

// newInterviewHub returns a hub whose rooms record interview calls in the
// fake that *ir points to.
func newInterviewHub(store ReservationStore, ir **fakeInterviewRoom) *hub {
	h := newHub(store, slog.New(slog.DiscardHandler))
	h.newInterviewRoom = func(_ func(ctx context.Context, participantID string, msg []byte), onStageChange func(ctx context.Context, stage string), interviewID string, res Reservation) InterviewRoom {
		*ir = &fakeInterviewRoom{
			interviewID:   interviewID,
			reservation:   res,
			onStageChange: onStageChange,
		}
		return *ir
	}
	return h
}

func TestInterviewRoutingAndLifecycle(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		store := &fakeStore{members: []Member{
			{MemberID: "m1", Nickname: "Alice", Role: RoleInterviewer, Avatar: "boy"},
			{MemberID: "m2", Nickname: "Bob", Role: RoleInterviewee, Avatar: "girl"},
			{MemberID: "m3", Nickname: "Carol", Role: RoleInterviewee, Avatar: "boy"},
		}}
		store.schedule = Schedule{
			StartTime: time.Now().Add(time.Minute),
			Duration:  30 * time.Minute,
		}
		var ir *fakeInterviewRoom
		h := newInterviewHub(store, &ir)
		joinMsg := []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`)
		sitMsg := `{"type":"interview.sit"}`

		c1 := &fakeConn{}
		s1 := h.newSession("m1", c1)
		s1.handleMessage(ctx, []byte(sitMsg))
		wantNotJoined := wireMessage(typeError, (&parseError{cause: causeNotJoined}).payload())
		if diff := cmp.Diff([]string{wantNotJoined}, c1.messages()); diff != "" {
			t.Errorf("handleMessage(interview.sit) before room.join diff (-want +got):\n%s", diff)
		}

		s1.handleMessage(ctx, joinMsg)
		synctest.Wait()
		c2 := &fakeConn{}
		s2 := h.newSession("m2", c2)
		s2.handleMessage(ctx, joinMsg)
		synctest.Wait()
		c3 := &fakeConn{}
		s3 := h.newSession("m3", c3)
		s3.handleMessage(ctx, joinMsg)
		synctest.Wait()

		s1.handleMessage(ctx, []byte(sitMsg))
		synctest.Wait()

		// 4009 replacement calls Join again; a message on the replaced
		// connection is ignored.
		s1Repl := h.newSession("m1", &fakeConn{})
		s1Repl.handleMessage(ctx, joinMsg)
		synctest.Wait()
		s1.handleMessage(ctx, []byte(sitMsg))
		synctest.Wait()

		s1Repl.handleMessage(ctx, []byte(`{"type":"room.leave"}`))
		synctest.Wait()

		s2.disconnect(ctx)
		synctest.Wait()
		time.Sleep(defaultGracePeriod)
		synctest.Wait()

		h.shutdown(ctx)
		synctest.Wait()

		wantEvents := []string{
			"join:p1:INTERVIEWER",
			"join:p2:INTERVIEWEE",
			"join:p3:INTERVIEWEE",
			"recv:p1:" + sitMsg,
			"join:p1:INTERVIEWER",
			"leave:p1",
			"leave:p2",
			"close",
		}
		if diff := cmp.Diff(wantEvents, ir.snapshot()); diff != "" {
			t.Errorf("InterviewRoom calls diff (-want +got):\n%s", diff)
		}
		if ir.interviewID != "i1" {
			t.Errorf("interview room factory interviewID = %q, want %q", ir.interviewID, "i1")
		}
		wantReservation := Reservation{Members: store.members, Schedule: store.schedule}
		if diff := cmp.Diff(wantReservation, ir.reservation); diff != "" {
			t.Errorf("interview room factory reservation diff (-want +got):\n%s", diff)
		}
	})
}

func TestInterviewClosedOnlyWhenRoomRemoved(t *testing.T) {
	joinMsg := []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`)

	t.Run("disconnect_queued_after_last_leave", func(t *testing.T) {
		synctest.Test(t, func(t *testing.T) {
			ctx := t.Context()
			var ir *fakeInterviewRoom
			h := newInterviewHub(&fakeStore{members: defaultMembers()}, &ir)
			h.demoInterviewIDs = []string{"i1"}
			c1 := &fakeConn{}
			s1 := h.newSession("m1", c1)
			s1.handleMessage(ctx, joinMsg)
			synctest.Wait()
			r := h.rooms["i1"]

			// The read loop's disconnect lands in the queue right behind the
			// leave, so the room is not empty of work when the leave runs.
			release := make(chan struct{})
			r.post(func() { <-release })
			s1.handleMessage(ctx, []byte(`{"type":"room.leave"}`))
			s1.disconnect(ctx)
			close(release)
			synctest.Wait()

			h.mu.Lock()
			_, ok := h.rooms["i1"]
			h.mu.Unlock()
			if ok {
				t.Error("room i1 still registered after its last participant left")
			}
			want := []string{"join:p1:INTERVIEWER", "leave:p1", "close"}
			if diff := cmp.Diff(want, ir.snapshot()); diff != "" {
				t.Errorf("InterviewRoom calls diff (-want +got):\n%s", diff)
			}
		})
	})

	t.Run("load_failure", func(t *testing.T) {
		synctest.Test(t, func(t *testing.T) {
			ctx := t.Context()
			var ir *fakeInterviewRoom
			h := newInterviewHub(&fakeStore{err: ErrNotOpen}, &ir)
			h.newSession("m1", &fakeConn{}).handleMessage(ctx, joinMsg)
			synctest.Wait()

			if ir != nil {
				t.Errorf("interview room created after a failed load; events = %v", ir.snapshot())
			}
		})
	})
}

func TestRemoveIfEmptyKeepsRoomWithQueuedWork(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHub(&fakeStore{}, slog.New(slog.DiscardHandler))
		r := newRoom(h, "i1")
		h.rooms["i1"] = r

		// Work posted between run seeing the queue empty and removeIfEmpty
		// taking hub.mu keeps the room.
		release := make(chan struct{})
		r.post(func() { <-release })
		r.post(func() {})
		synctest.Wait()
		if h.removeIfEmpty(r) {
			t.Error("removeIfEmpty() = true with queued work, want false")
		}
		close(release)
		synctest.Wait()
	})
}

func TestRoomVoiceGroupsAndCloseOnFinish(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		var (
			ir *fakeInterviewRoom
			vr *fakeVoiceRoom
		)
		h := newInterviewHub(&fakeStore{members: defaultMembers()}, &ir)
		h.newVoiceRoom = func(send func(ctx context.Context, participantID string, msg []byte)) VoiceRoom {
			vr = &fakeVoiceRoom{send: send}
			return vr
		}

		joinMsg := []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`)
		c1, c2 := &fakeConn{}, &fakeConn{}
		s1, s2 := h.newSession("m1", c1), h.newSession("m2", c2)

		// Before onStageChange arrives, SetGroups is not called (fail-closed).
		s1.handleMessage(ctx, joinMsg)
		synctest.Wait()
		if len(vr.groupCalls()) != 0 {
			t.Fatalf("before stage is known, SetGroups calls = %v, want none", vr.groupCalls())
		}

		// WAITING assigns interviewers to "interviewer" and interviewees to "".
		ir.onStageChange(ctx, stageWaiting)
		synctest.Wait()
		s2.handleMessage(ctx, joinMsg)
		synctest.Wait()

		// SEATING expands everyone to "all".
		ir.onStageChange(ctx, "SEATING")
		synctest.Wait()

		wantGroups := []map[string]string{
			{"p1": voiceGroupInterviewer},
			{"p1": voiceGroupInterviewer, "p2": ""},
			{"p1": voiceGroupAll, "p2": voiceGroupAll},
		}
		if diff := cmp.Diff(wantGroups, vr.groupCalls()); diff != "" {
			t.Errorf("SetGroups calls diff (-want +got):\n%s", diff)
		}

		// FINISHED closes voice immediately; later voice.* messages and stage
		// updates are ignored, and shutdown does not close voice twice.
		ir.onStageChange(ctx, stageFinished)
		synctest.Wait()
		beforeVoice := len(c1.messages())
		s1.handleMessage(ctx, []byte(`{"type":"voice.join"}`))
		ir.onStageChange(ctx, stageFinished)
		synctest.Wait()
		h.shutdown(ctx)

		if diff := cmp.Diff([]string{"close"}, vr.snapshot()); diff != "" {
			t.Errorf("after FINISHED and shutdown, VoiceRoom calls diff (-want +got):\n%s", diff)
		}
		if len(c1.messages()) != beforeVoice {
			t.Errorf("voice.join after FINISHED sent %v, want none", c1.messages()[beforeVoice:])
		}
	})
}

type fakeAttendanceRecorder struct {
	mu    sync.Mutex
	calls []struct {
		interviewID string
		memberID    string
		attendTime  time.Time
	}
	fn func(ctx context.Context, interviewID, memberID string, attendTime time.Time) error
}

func (f *fakeAttendanceRecorder) RecordAttendance(ctx context.Context, interviewID, memberID string, attendTime time.Time) error {
	f.mu.Lock()
	f.calls = append(f.calls, struct {
		interviewID string
		memberID    string
		attendTime  time.Time
	}{interviewID: interviewID, memberID: memberID, attendTime: attendTime})
	fn := f.fn
	f.mu.Unlock()
	if fn != nil {
		return fn(ctx, interviewID, memberID, attendTime)
	}
	return nil
}

func (f *fakeAttendanceRecorder) count() int {
	f.mu.Lock()
	defer f.mu.Unlock()
	return len(f.calls)
}

func TestRoomTimelineAndNoShowBlocking(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		base := time.Now()
		open := base.Add(time.Minute)
		start := open.Add(20 * time.Minute)
		var (
			ir *fakeInterviewRoom
			vr *fakeVoiceRoom
		)
		store := &fakeStore{
			members: defaultMembers(),
			schedule: Schedule{
				WaitingRoomOpenTime: open,
				StartTime:           start,
				Duration:            30 * time.Minute,
			},
		}
		h := newInterviewHub(store, &ir)
		h.newVoiceRoom = func(send func(ctx context.Context, participantID string, msg []byte)) VoiceRoom {
			vr = &fakeVoiceRoom{send: send}
			return vr
		}
		joinMsg := []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`)

		// 1. Before waiting room open -> 4012 ROOM_NOT_OPEN.
		cEarly := &fakeConn{}
		h.newSession("m1", cEarly).handleMessage(ctx, joinMsg)
		synctest.Wait()
		if closed, code, reason := cEarly.closeState(); !closed || code != closeRoomNotOpen || reason != "ROOM_NOT_OPEN" {
			t.Errorf("join before open: closed=(%v,%d,%q), want (true,%d,%q)", closed, code, reason, closeRoomNotOpen, "ROOM_NOT_OPEN")
		}

		// 2. At waiting room open -> m1 joins and is marked attended.
		time.Sleep(time.Minute)
		c1 := &fakeConn{}
		h.newSession("m1", c1).handleMessage(ctx, joinMsg)
		synctest.Wait()
		if closed, _, _ := c1.closeState(); closed {
			t.Fatal("m1 join at open closed unexpectedly")
		}
		ir.onStageChange(ctx, stageWaiting)
		synctest.Wait()

		// 3. At no-show deadline (open + 10m):
		//    - un-attended m2 is rejected with 4010 NO_SHOW
		//    - attended m1 can rejoin (replacing c1)
		time.Sleep(noShowDeadline)
		c2 := &fakeConn{}
		h.newSession("m2", c2).handleMessage(ctx, joinMsg)
		synctest.Wait()
		if closed, code, reason := c2.closeState(); !closed || code != closeNoShow || reason != "NO_SHOW" {
			t.Errorf("unattended m2 at no-show deadline: closed=(%v,%d,%q), want (true,%d,%q)", closed, code, reason, closeNoShow, "NO_SHOW")
		}

		c1New := &fakeConn{}
		h.newSession("m1", c1New).handleMessage(ctx, joinMsg)
		synctest.Wait()
		if closed, _, _ := c1New.closeState(); closed {
			t.Error("attended m1 rejoin after no-show deadline closed unexpectedly")
		}

		// 4. CANCELED closes voice immediately and takes priority (4012) over NO_SHOW (4010).
		ir.onStageChange(ctx, stageCanceled)
		synctest.Wait()
		if diff := cmp.Diff([]string{"reconnect:p1", "close"}, vr.snapshot()); diff != "" {
			t.Errorf("VoiceRoom calls after CANCELED diff (-want +got):\n%s", diff)
		}
		cLateUnattended := &fakeConn{}
		h.newSession("m2", cLateUnattended).handleMessage(ctx, joinMsg)
		synctest.Wait()
		if closed, code, reason := cLateUnattended.closeState(); !closed || code != closeRoomNotOpen || reason != "ROOM_NOT_OPEN" {
			t.Errorf("unattended m2 join on CANCELED room: closed=(%v,%d,%q), want (true,%d,%q)", closed, code, reason, closeRoomNotOpen, "ROOM_NOT_OPEN")
		}
		h.shutdown(ctx)

		// 5. After start + duration, joining a fresh room returns 4012 ROOM_NOT_OPEN.
		time.Sleep(40 * time.Minute)
		hEnded := newInterviewHub(store, &ir)
		cEnded := &fakeConn{}
		hEnded.newSession("m1", cEnded).handleMessage(ctx, joinMsg)
		synctest.Wait()
		if closed, code, reason := cEnded.closeState(); !closed || code != closeRoomNotOpen || reason != "ROOM_NOT_OPEN" {
			t.Errorf("join after interview ended: closed=(%v,%d,%q), want (true,%d,%q)", closed, code, reason, closeRoomNotOpen, "ROOM_NOT_OPEN")
		}
		hEnded.shutdown(ctx)
	})
}

func TestRoomDemoExemptFromTimelineAndAttendance(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		rec := &fakeAttendanceRecorder{}
		store := &fakeStore{
			members: defaultMembers(),
			schedule: Schedule{
				WaitingRoomOpenTime: time.Now().Add(time.Hour),
				StartTime:           time.Now().Add(80 * time.Minute),
				Duration:            30 * time.Minute,
			},
		}
		h := newHub(store, slog.New(slog.DiscardHandler))
		h.attendanceRecorder = rec
		h.demoInterviewIDs = []string{"demo-1"}

		c := &fakeConn{}
		h.newSession("m1", c).handleMessage(ctx, []byte(`{"type":"room.join","payload":{"interviewId":"demo-1"}}`))
		synctest.Wait()
		if closed, _, _ := c.closeState(); closed {
			t.Error("demo room join closed unexpectedly")
		}
		if rec.count() != 0 {
			t.Errorf("demo room RecordAttendance calls = %d, want 0", rec.count())
		}
		h.shutdown(ctx)
	})
}

func TestRoomRecordAttendance(t *testing.T) {
	t.Run("deduplicates_concurrent_tabs_and_replaces", func(t *testing.T) {
		synctest.Test(t, func(t *testing.T) {
			ctx := t.Context()
			release := make(chan struct{})
			rec := &fakeAttendanceRecorder{
				fn: func(context.Context, string, string, time.Time) error {
					<-release
					return nil
				},
			}
			h := newHub(&fakeStore{members: defaultMembers()}, slog.New(slog.DiscardHandler))
			h.attendanceRecorder = rec
			joinMsg := []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`)

			c1, c2 := &fakeConn{}, &fakeConn{}
			h.newSession("m1", c1).handleMessage(ctx, joinMsg)
			h.newSession("m1", c2).handleMessage(ctx, joinMsg)
			synctest.Wait()
			if rec.count() != 1 {
				t.Fatalf("concurrent tabs RecordAttendance calls = %d, want 1", rec.count())
			}
			if len(c1.messages()) != 0 || len(c2.messages()) != 0 {
				t.Fatal("room.joined sent before RecordAttendance returned")
			}

			close(release)
			synctest.Wait()
			if closed, code, _ := c1.closeState(); !closed || code != closeReplaced {
				t.Errorf("first tab closed=(%v,%d), want (true,%d)", closed, code, closeReplaced)
			}
			if closed, _, _ := c2.closeState(); closed {
				t.Error("second tab closed unexpectedly")
			}
			h.shutdown(ctx)
		})
	})

	t.Run("error_mapping", func(t *testing.T) {
		tests := []struct {
			name     string
			err      error
			wantCode int
		}{
			{name: "not_open", err: ErrNotOpen, wantCode: closeRoomNotOpen},
			{name: "not_found", err: ErrNotFound, wantCode: closeForbidden},
			{name: "transient", err: errors.New("unavailable"), wantCode: closeTryAgainLater},
		}
		for _, tt := range tests {
			t.Run(tt.name, func(t *testing.T) {
				synctest.Test(t, func(t *testing.T) {
					ctx := t.Context()
					rec := &fakeAttendanceRecorder{
						fn: func(context.Context, string, string, time.Time) error { return tt.err },
					}
					h := newHub(&fakeStore{members: defaultMembers()}, slog.New(slog.DiscardHandler))
					h.attendanceRecorder = rec
					c := &fakeConn{}
					h.newSession("m1", c).handleMessage(ctx, []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`))
					synctest.Wait()
					if closed, code, _ := c.closeState(); !closed || code != tt.wantCode {
						t.Errorf("RecordAttendance(%v): closed=(%v,%d), want (true,%d)", tt.err, closed, code, tt.wantCode)
					}
					h.shutdown(ctx)
				})
			})
		}
	})

	t.Run("disconnect_during_attendance_still_starts_interview", func(t *testing.T) {
		synctest.Test(t, func(t *testing.T) {
			ctx := t.Context()
			release := make(chan struct{})
			var ir *fakeInterviewRoom
			h := newInterviewHub(&fakeStore{members: defaultMembers()}, &ir)
			h.attendanceRecorder = &fakeAttendanceRecorder{
				fn: func(context.Context, string, string, time.Time) error {
					<-release
					return nil
				},
			}
			s := h.newSession("m1", &fakeConn{})
			s.handleMessage(ctx, []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`))
			synctest.Wait()
			s.disconnect(ctx)
			close(release)
			synctest.Wait()

			// The first Join starts the interview timers, which end the interview
			// and let the room go.
			if diff := cmp.Diff([]string{"join:p1:INTERVIEWER", "leave:p1"}, ir.snapshot()); diff != "" {
				t.Errorf("InterviewRoom calls diff (-want +got):\n%s", diff)
			}
			h.shutdown(ctx)
		})
	})

	t.Run("disconnect_and_cancel_and_shutdown_during_attendance", func(t *testing.T) {
		synctest.Test(t, func(t *testing.T) {
			ctx := t.Context()
			release1 := make(chan struct{})
			rec1 := &fakeAttendanceRecorder{
				fn: func(context.Context, string, string, time.Time) error {
					<-release1
					return nil
				},
			}
			h1 := newHub(&fakeStore{members: defaultMembers()}, slog.New(slog.DiscardHandler))
			h1.attendanceRecorder = rec1
			c1 := &fakeConn{}
			s1 := h1.newSession("m1", c1)
			s1.handleMessage(ctx, []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`))
			synctest.Wait()
			// Disconnect while RecordAttendance is in flight; room stays until RPC finishes, then is removed.
			s1.disconnect(ctx)
			synctest.Wait()
			close(release1)
			synctest.Wait()
			h1.mu.Lock()
			_, exists := h1.rooms["i1"]
			h1.mu.Unlock()
			if exists {
				t.Error("room still registered after sole attending session disconnected and RPC finished")
			}
			h1.shutdown(ctx)

			// Room becomes CANCELED while RecordAttendance is in flight -> closes with 4012.
			var ir *fakeInterviewRoom
			release2 := make(chan struct{})
			rec2 := &fakeAttendanceRecorder{
				fn: func(context.Context, string, string, time.Time) error {
					<-release2
					return nil
				},
			}
			h2 := newInterviewHub(&fakeStore{members: defaultMembers()}, &ir)
			h2.attendanceRecorder = rec2
			c2 := &fakeConn{}
			h2.newSession("m1", c2).handleMessage(ctx, []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`))
			synctest.Wait()
			ir.onStageChange(ctx, stageCanceled)
			synctest.Wait()
			close(release2)
			synctest.Wait()
			if closed, code, _ := c2.closeState(); !closed || code != closeRoomNotOpen {
				t.Errorf("cancel during RecordAttendance: closed=(%v,%d), want (true,%d)", closed, code, closeRoomNotOpen)
			}
			h2.shutdown(ctx)

			// Server shutdown cancels RecordAttendance ctx and waits for it without calling interview.Join.
			var (
				ir3         *fakeInterviewRoom
				ctxCanceled bool
			)
			started := make(chan struct{})
			rec3 := &fakeAttendanceRecorder{
				fn: func(callCtx context.Context, _, _ string, _ time.Time) error {
					close(started)
					<-callCtx.Done()
					ctxCanceled = true
					return nil
				},
			}
			h3 := newInterviewHub(&fakeStore{members: defaultMembers()}, &ir3)
			h3.attendanceRecorder = rec3
			c3 := &fakeConn{}
			h3.newSession("m1", c3).handleMessage(ctx, []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`))
			<-started
			h3.shutdown(ctx)
			if !ctxCanceled {
				t.Error("shutdown did not cancel in-flight RecordAttendance context")
			}
			if diff := cmp.Diff([]string{"close"}, ir3.snapshot()); diff != "" {
				t.Errorf("InterviewRoom calls after shutdown during RecordAttendance diff (-want +got):\n%s", diff)
			}
		})
	})
}

type dropoutCall struct {
	InterviewID string
	MemberID    string
	DropoutTime time.Time
}

type fakeDropoutReporter struct {
	mu    sync.Mutex
	calls []dropoutCall
	fn    func(ctx context.Context) error
}

func (f *fakeDropoutReporter) ReportDropout(ctx context.Context, interviewID, memberID string, dropoutTime time.Time) error {
	f.mu.Lock()
	f.calls = append(f.calls, dropoutCall{InterviewID: interviewID, MemberID: memberID, DropoutTime: dropoutTime})
	f.mu.Unlock()
	if f.fn != nil {
		return f.fn(ctx)
	}
	return nil
}

// snapshot returns the reported dropouts sorted by member ID, because timers
// that expire together fire in no fixed order.
func (f *fakeDropoutReporter) snapshot() []dropoutCall {
	f.mu.Lock()
	defer f.mu.Unlock()
	return slices.SortedFunc(slices.Values(f.calls), func(a, b dropoutCall) int {
		return strings.Compare(a.MemberID, b.MemberID)
	})
}

func TestRoomWaitingGraceAndSeatingDropout(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		var (
			ir *fakeInterviewRoom
			vr *fakeVoiceRoom
			sr *fakeSpaceRoom
		)
		rep := &fakeDropoutReporter{}
		store := &fakeStore{members: []Member{
			{MemberID: "m1", Nickname: "I1", Role: RoleInterviewer, Avatar: "1"},
			{MemberID: "m2", Nickname: "I2", Role: RoleInterviewer, Avatar: "2"},
			{MemberID: "m3", Nickname: "E1", Role: RoleInterviewee, Avatar: "1"},
		}}
		h := newInterviewHub(store, &ir)
		h.dropoutReporter = rep
		h.newVoiceRoom = func(send func(ctx context.Context, participantID string, msg []byte)) VoiceRoom {
			vr = &fakeVoiceRoom{send: send}
			return vr
		}
		h.newSpaceRoom = func(_ func(ctx context.Context, participantID string, msg []byte)) SpaceRoom {
			sr = &fakeSpaceRoom{}
			return sr
		}
		joinMsg := []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`)

		c1, c2, c3 := &fakeConn{}, &fakeConn{}, &fakeConn{}
		s1, s2, s3 := h.newSession("m1", c1), h.newSession("m2", c2), h.newSession("m3", c3)
		s1.handleMessage(ctx, joinMsg)
		synctest.Wait()
		ir.onStageChange(ctx, stageWaiting)
		synctest.Wait()
		s2.handleMessage(ctx, joinMsg)
		s3.handleMessage(ctx, joinMsg)
		synctest.Wait()

		// m1 disconnects early in WAITING; 5m expiry cleans up resources without dropout.
		s1.disconnect(ctx)
		synctest.Wait()
		time.Sleep(defaultGracePeriod)
		synctest.Wait()
		if got := rep.snapshot(); len(got) != 0 {
			t.Fatalf("WAITING grace expiry reported dropouts %v, want none", got)
		}

		// m2 disconnects 2m before SEATING; still RECONNECTING when SEATING begins.
		s2.disconnect(ctx)
		synctest.Wait()
		time.Sleep(2 * time.Minute)
		seatingStart := time.Now()
		ir.onStageChange(ctx, stageSeating)
		synctest.Wait()

		// 3m into SEATING (5m since m2 disconnected): m2's timer was reset at SEATING
		// start, so neither m1 nor m2 has dropped out yet.
		time.Sleep(3 * time.Minute)
		synctest.Wait()
		if got := rep.snapshot(); len(got) != 0 {
			t.Fatalf("3m into SEATING reported dropouts %v, want none", got)
		}

		// At SEATING + 5m: both m1 (awayTimer) and m2 (reset graceTimer) drop out.
		time.Sleep(2 * time.Minute)
		synctest.Wait()

		wantDropouts := []dropoutCall{
			{InterviewID: "i1", MemberID: "m1", DropoutTime: seatingStart.Add(defaultGracePeriod)},
			{InterviewID: "i1", MemberID: "m2", DropoutTime: seatingStart.Add(defaultGracePeriod)},
		}
		if diff := cmp.Diff(wantDropouts, rep.snapshot()); diff != "" {
			t.Errorf("SEATING + 5m ReportDropout calls diff (-want +got):\n%s", diff)
		}
		// Both dropouts happen at the same time, so compare events in sorted order.
		// m1 left the interview in WAITING and dropped out later; m2 only dropped out.
		wantInterview := []string{
			"dropout:p1", "dropout:p2",
			"join:p1:INTERVIEWER", "join:p2:INTERVIEWER", "join:p3:INTERVIEWEE",
			"leave:p1",
		}
		if diff := cmp.Diff(wantInterview, slices.Sorted(slices.Values(ir.snapshot()))); diff != "" {
			t.Errorf("InterviewRoom calls diff (-want +got):\n%s", diff)
		}
		wantVoice := []string{"disconnect:p1", "disconnect:p2", "leave:p1", "leave:p2"}
		if diff := cmp.Diff(wantVoice, slices.Sorted(slices.Values(vr.snapshot()))); diff != "" {
			t.Errorf("VoiceRoom calls diff (-want +got):\n%s", diff)
		}
		wantSpace := []string{"join:p1", "join:p2", "join:p3", "leave:p1", "leave:p2"}
		if diff := cmp.Diff(wantSpace, slices.Sorted(slices.Values(sr.snapshot()))); diff != "" {
			t.Errorf("SpaceRoom calls diff (-want +got):\n%s", diff)
		}
		// Dropped-out m1 is blocked with 4010 NO_SHOW.
		c1Retry := &fakeConn{}
		h.newSession("m1", c1Retry).handleMessage(ctx, joinMsg)
		synctest.Wait()
		if closed, code, reason := c1Retry.closeState(); !closed || code != closeNoShow || reason != "NO_SHOW" {
			t.Errorf("dropped-out m1 rejoin: closed=(%v,%d,%q), want (true,%d,NO_SHOW)", closed, code, reason, closeNoShow)
		}
		h.shutdown(ctx)
	})
}

func TestRoomLeaveAwayTimerRejoinAndExpiry(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		var ir *fakeInterviewRoom
		rep := &fakeDropoutReporter{
			fn: func(context.Context) error {
				return errors.New("core unavailable")
			},
		}
		h := newInterviewHub(&fakeStore{members: defaultMembers()}, &ir)
		h.dropoutReporter = rep
		joinMsg := []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`)

		c1, c2 := &fakeConn{}, &fakeConn{}
		s1, s2 := h.newSession("m1", c1), h.newSession("m2", c2)
		s1.handleMessage(ctx, joinMsg)
		s2.handleMessage(ctx, joinMsg)
		synctest.Wait()
		ir.onStageChange(ctx, stageInterviewing)
		synctest.Wait()

		// m1 leaves during INTERVIEWING -> 1000 close, removed from list, 5m away timer starts.
		s1.handleMessage(ctx, []byte(`{"type":"room.leave"}`))
		synctest.Wait()
		if closed, code, _ := c1.closeState(); !closed || code != closeNormal {
			t.Fatalf("m1 room.leave close = (%v,%d), want (true,%d)", closed, code, closeNormal)
		}

		// Rejoin within 4m -> keeps p1 and cancels away timer.
		time.Sleep(4 * time.Minute)
		c1Back := &fakeConn{}
		s1Back := h.newSession("m1", c1Back)
		s1Back.handleMessage(ctx, joinMsg)
		synctest.Wait()
		if got := c1Back.messages()[0]; got != wireMessage(typeJoined, joinedPayload{ParticipantID: "p1"}) {
			t.Errorf("m1 rejoin room.joined = %s, want p1", got)
		}

		// Past 5m and a stale away-expired callback: no dropout.
		time.Sleep(2 * time.Minute)
		h.mu.Lock()
		r := h.rooms["i1"]
		h.mu.Unlock()
		r.post(func() { r.handleAwayExpired(ctx, "m1", 1) })
		synctest.Wait()
		if got := rep.snapshot(); len(got) != 0 {
			t.Fatalf("rejoined m1 triggered dropouts %v, want none", got)
		}

		// m1 leaves again and lets 5m expire -> ReportDropout (logs error) + interview.Dropout + 4010 block.
		leftAt := time.Now()
		s1Back.handleMessage(ctx, []byte(`{"type":"room.leave"}`))
		synctest.Wait()
		time.Sleep(defaultGracePeriod)
		synctest.Wait()
		wantDropouts := []dropoutCall{{InterviewID: "i1", MemberID: "m1", DropoutTime: leftAt.Add(defaultGracePeriod)}}
		if diff := cmp.Diff(wantDropouts, rep.snapshot()); diff != "" {
			t.Errorf("ReportDropout calls diff (-want +got):\n%s", diff)
		}

		c1Blocked := &fakeConn{}
		h.newSession("m1", c1Blocked).handleMessage(ctx, joinMsg)
		synctest.Wait()
		if closed, code, reason := c1Blocked.closeState(); !closed || code != closeNoShow || reason != "NO_SHOW" {
			t.Errorf("dropped-out m1 rejoin: closed=(%v,%d,%q), want (true,%d,NO_SHOW)", closed, code, reason, closeNoShow)
		}

		// CANCELED takes priority (4012) over NO_SHOW (4010).
		ir.onStageChange(ctx, stageCanceled)
		synctest.Wait()
		c1Canceled := &fakeConn{}
		h.newSession("m1", c1Canceled).handleMessage(ctx, joinMsg)
		synctest.Wait()
		if closed, code, reason := c1Canceled.closeState(); !closed || code != closeRoomNotOpen || reason != "ROOM_NOT_OPEN" {
			t.Errorf("dropped-out m1 join on CANCELED room: closed=(%v,%d,%q), want (true,%d,ROOM_NOT_OPEN)", closed, code, reason, closeRoomNotOpen)
		}
		h.shutdown(ctx)
	})
}

func TestRoomLifetimeAndTerminalDisconnect(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		var (
			ir *fakeInterviewRoom
			sr *fakeSpaceRoom
		)
		rep := &fakeDropoutReporter{}
		store := &fakeStore{members: []Member{
			{MemberID: "m1", Nickname: "I1", Role: RoleInterviewer, Avatar: "1"},
			{MemberID: "m2", Nickname: "I2", Role: RoleInterviewer, Avatar: "2"},
			{MemberID: "m3", Nickname: "E1", Role: RoleInterviewee, Avatar: "1"},
		}}
		h := newInterviewHub(store, &ir)
		h.dropoutReporter = rep
		h.newSpaceRoom = func(_ func(ctx context.Context, participantID string, msg []byte)) SpaceRoom {
			sr = &fakeSpaceRoom{}
			return sr
		}
		joinMsg := []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`)

		// 1. Sole attended participant leaves during WAITING -> room stays alive in hub.
		c1 := &fakeConn{}
		s1 := h.newSession("m1", c1)
		s1.handleMessage(ctx, joinMsg)
		synctest.Wait()
		ir.onStageChange(ctx, stageWaiting)
		synctest.Wait()
		s1.handleMessage(ctx, []byte(`{"type":"room.leave"}`))
		synctest.Wait()
		h.mu.Lock()
		_, exists := h.rooms["i1"]
		h.mu.Unlock()
		if !exists {
			t.Fatal("non-demo room with attended participant was removed while empty in WAITING")
		}

		// 2. Rejoin m1 and join m2, m3; enter INTERVIEWING.
		s1 = h.newSession("m1", &fakeConn{})
		s2 := h.newSession("m2", &fakeConn{})
		s3 := h.newSession("m3", &fakeConn{})
		s1.handleMessage(ctx, joinMsg)
		s2.handleMessage(ctx, joinMsg)
		s3.handleMessage(ctx, joinMsg)
		synctest.Wait()
		ir.onStageChange(ctx, stageInterviewing)
		synctest.Wait()

		// Start both a graceTimer (m1 disconnect) and an awayTimer (m2 leave).
		s1.disconnect(ctx)
		s2.handleMessage(ctx, []byte(`{"type":"room.leave"}`))
		synctest.Wait()

		// Enter FINISHED: stops and invalidates all grace/away timers.
		h.mu.Lock()
		r := h.rooms["i1"]
		h.mu.Unlock()
		ir.onStageChange(ctx, stageFinished)
		synctest.Wait()
		// Even stale callbacks after FINISHED are ignored.
		r.post(func() { r.handleGraceExpired(ctx, "m1", 1) })
		r.post(func() { r.handleAwayExpired(ctx, "m2", 1) })
		time.Sleep(defaultGracePeriod + time.Minute)
		synctest.Wait()
		if got := rep.snapshot(); len(got) != 0 {
			t.Fatalf("timers fired after FINISHED, reported dropouts %v, want none", got)
		}

		// m3 disconnects in FINISHED -> immediate removal without 5m grace.
		// Because m1 (RECONNECTING) was already cleaned up on FINISHED, the room is removed immediately.
		s3.disconnect(ctx)
		synctest.Wait()
		h.mu.Lock()
		_, stillExists := h.rooms["i1"]
		h.mu.Unlock()
		if stillExists {
			t.Error("room still registered after last participant disconnected in FINISHED")
		}
		// p1 left once in WAITING and once when FINISHED removed it from RECONNECTING.
		wantSpace := []string{"join:p1", "leave:p1", "join:p1", "join:p2", "join:p3", "leave:p2", "leave:p1", "leave:p3"}
		if diff := cmp.Diff(wantSpace, sr.snapshot()); diff != "" {
			t.Errorf("SpaceRoom calls diff (-want +got):\n%s", diff)
		}
		h.shutdown(ctx)
	})
}

func TestRoomShutdownCancelsDropoutReport(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		var (
			ir          *fakeInterviewRoom
			ctxCanceled bool
		)
		started := make(chan struct{})
		rep := &fakeDropoutReporter{
			fn: func(callCtx context.Context) error {
				close(started)
				<-callCtx.Done()
				ctxCanceled = true
				return callCtx.Err()
			},
		}
		h := newInterviewHub(&fakeStore{members: defaultMembers()}, &ir)
		h.dropoutReporter = rep
		joinMsg := []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`)

		s1 := h.newSession("m1", &fakeConn{})
		s1.handleMessage(ctx, joinMsg)
		synctest.Wait()
		ir.onStageChange(ctx, stageInterviewing)
		synctest.Wait()

		s1.disconnect(ctx)
		synctest.Wait()
		time.Sleep(defaultGracePeriod)
		<-started

		h.shutdown(ctx)
		if !ctxCanceled {
			t.Error("shutdown did not cancel in-flight ReportDropout context")
		}
	})
}
