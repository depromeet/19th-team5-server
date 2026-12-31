package lobby

import (
	"context"
	"encoding/json/v2"
	"fmt"
	"log/slog"
	"slices"
	"sync"
	"testing"
	"testing/synctest"
	"time"

	"github.com/coder/websocket"
	"github.com/google/go-cmp/cmp"
)

type fakeSpaceRoom struct {
	send     func(ctx context.Context, participantID string, msg []byte)
	joined   []string
	left     []string
	received []string
}

func (r *fakeSpaceRoom) Join(ctx context.Context, participantID string) {
	r.joined = append(r.joined, participantID)
	r.send(ctx, participantID, []byte(`{"type":"space.state","payload":{"avatars":[]}}`))
}

func (r *fakeSpaceRoom) Receive(ctx context.Context, participantID string, data []byte) {
	r.received = append(r.received, participantID+":"+string(data))
	r.send(ctx, participantID, []byte(`{"type":"space.moved","payload":{"participantId":"`+participantID+`"}}`))
}

func (r *fakeSpaceRoom) Leave(_ context.Context, participantID string) {
	r.left = append(r.left, participantID)
}

type testConn struct {
	mu          sync.Mutex
	msgs        [][]byte
	closedCode  websocket.StatusCode
	closeReason string
	closed      bool
}

func (c *testConn) send(msg []byte) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.msgs = append(c.msgs, slices.Clone(msg))
}

func (c *testConn) close(code websocket.StatusCode, reason string) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if !c.closed {
		c.closed = true
		c.closedCode = code
		c.closeReason = reason
	}
}

func (c *testConn) popAll(t *testing.T) []map[string]any {
	t.Helper()
	c.mu.Lock()
	raw := c.msgs
	c.msgs = nil
	c.mu.Unlock()
	out := make([]map[string]any, 0, len(raw))
	for _, b := range raw {
		var m map[string]any
		if err := json.Unmarshal(b, &m); err != nil {
			t.Fatalf("json.Unmarshal(%q) failed: %v", string(b), err)
		}
		out = append(out, m)
	}
	return out
}

func TestHubChannelAssignmentSortingAndRemoval(t *testing.T) {
	h := newHub(nil, nil, time.Second, slog.New(slog.DiscardHandler))
	defer h.shutdown()
	ctx := t.Context()

	// Fill channel 1 with 10 members, then member 11 creates channel 2.
	sessions := make([]*session, 0, 12)
	conns := make([]*testConn, 0, 12)
	for i := 1; i <= 11; i++ {
		c := &testConn{}
		m := Member{
			MemberID: fmt.Sprintf("m%d", i),
			Nickname: fmt.Sprintf("유저%d", i),
			Avatar:   "1",
		}
		s := h.join(ctx, m, c)
		sessions = append(sessions, s)
		conns = append(conns, c)
	}
	if len(h.channels) != 2 {
		t.Fatalf("join() of 11 members created %d channels, want 2", len(h.channels))
	}
	ch1ID := sessions[0].ch.id
	ch2ID := sessions[10].ch.id
	if ch1ID == ch2ID {
		t.Fatalf("join(m11) placed in channel %d, want a channel other than m1's", ch1ID)
	}

	// Check seq ordering in channel 1: p1 .. p10 (p10 must be last, not after p1).
	// Also check careerLevel is omitted when empty.
	lastMsg := conns[9].popAll(t)
	var participants []any
	for _, msg := range lastMsg {
		if msg["type"] == "lobby.participants" {
			participants = msg["payload"].(map[string]any)["participants"].([]any)
		}
	}
	if len(participants) != 10 {
		t.Fatalf("join(m10) sent lobby.participants with %d members, want 10", len(participants))
	}
	gotIDs := make([]string, 0, len(participants))
	for _, raw := range participants {
		p := raw.(map[string]any)
		gotIDs = append(gotIDs, p["participantId"].(string))
		if _, hasCareer := p["careerLevel"]; hasCareer {
			t.Errorf("join(m10) sent participant %v with careerLevel, want none", p["participantId"])
		}
	}
	wantIDs := []string{"p1", "p2", "p3", "p4", "p5", "p6", "p7", "p8", "p9", "p10"}
	if diff := cmp.Diff(wantIDs, gotIDs); diff != "" {
		t.Errorf("join(m10) lobby.participants order mismatch (-want +got):\n%s", diff)
	}

	// Member 1 leaves channel 1 -> channel 1 has 9, channel 2 has 1.
	// Next member (m12) must join channel 1 (most populated non-full channel).
	h.leave(ctx, sessions[0])
	c12 := &testConn{}
	s12 := h.join(ctx, Member{MemberID: "m12", Nickname: "유저12", Avatar: "2"}, c12)
	if s12.ch.id != ch1ID {
		t.Errorf("join(m12) placed in channel %d, want %d (most populated non-full)", s12.ch.id, ch1ID)
	}

	// Last member leaves channel 2 -> channel 2 is removed.
	h.leave(ctx, sessions[10])
	if _, exists := h.channels[ch2ID]; exists {
		t.Errorf("leave(m11) kept empty channel %d, want it removed", ch2ID)
	}

	// Tie-breaking by smallest channel ID: empty channel 1 down to 1, add channel 3 with 1.
	for i := 1; i < 10; i++ {
		h.leave(ctx, sessions[i])
	}
	// Now channel 1 has only s12 (1 member). Add 9 more to fill channel 1, add 1 to create channel 3, then leave channel 1 down to 1.
	fillers := make([]*session, 0, 9)
	for i := 13; i <= 21; i++ {
		fillers = append(fillers, h.join(ctx, Member{MemberID: fmt.Sprintf("m%d", i), Nickname: "u", Avatar: "1"}, &testConn{}))
	}
	sCh3 := h.join(ctx, Member{MemberID: "m22", Nickname: "u", Avatar: "1"}, &testConn{})
	if sCh3.ch.id == ch1ID {
		t.Fatalf("join(m22) placed in full channel %d, want another", ch1ID)
	}
	for _, f := range fillers {
		h.leave(ctx, f)
	}
	// Now channel 1 (id=1) has 1 member, channel 3 (id=3) has 1 member.
	sTie := h.join(ctx, Member{MemberID: "m23", Nickname: "u", Avatar: "1"}, &testConn{})
	if sTie.ch.id != ch1ID {
		t.Errorf("join(m23) with tied channels placed in channel %d, want smaller channel ID %d", sTie.ch.id, ch1ID)
	}
}

func TestHubDuplicateJoinInPlaceAndImmediateLeave(t *testing.T) {
	var createdSpace *fakeSpaceRoom
	h := newHub(func(send func(ctx context.Context, participantID string, msg []byte)) SpaceRoom {
		createdSpace = &fakeSpaceRoom{send: send}
		return createdSpace
	}, nil, time.Second, slog.New(slog.DiscardHandler))
	defer h.shutdown()
	ctx := t.Context()

	c1 := &testConn{}
	s1 := h.join(ctx, Member{MemberID: "1", Nickname: "옛닉", Avatar: "1"}, c1)
	c2 := &testConn{}
	s2 := h.join(ctx, Member{MemberID: "2", Nickname: "상대", Avatar: "2"}, c2)
	c1.popAll(t)
	c2.popAll(t)

	// Same member reconnects: replaced in place within same channel & participantId.
	c1New := &testConn{}
	s1New := h.join(ctx, Member{MemberID: "1", Nickname: "새닉", Avatar: "2"}, c1New)
	if !c1.closed || c1.closedCode != closeReplaced {
		t.Errorf("join() of the same member: old conn close = (%v, %d), want (true, %d)", c1.closed, c1.closedCode, closeReplaced)
	}
	if s1New.pid != s1.pid || s1New.ch.id != s1.ch.id {
		t.Errorf("join() of the same member returned session (%s, ch %d), want (%s, ch %d)", s1New.pid, s1New.ch.id, s1.pid, s1.ch.id)
	}
	// Peer receives lobby.participants exactly once with updated nickname.
	peerMsgs := c2.popAll(t)
	if len(peerMsgs) != 1 || peerMsgs[0]["type"] != "lobby.participants" {
		t.Errorf("join() of the same member: peer messages = %v, want single lobby.participants", peerMsgs)
	}
	// New conn receives joined, participants, space.state, presence (onlineCount=2).
	newMsgs := c1New.popAll(t)
	gotTypes := make([]string, 0, len(newMsgs))
	for _, m := range newMsgs {
		gotTypes = append(gotTypes, m["type"].(string))
	}
	wantTypes := []string{"lobby.joined", "lobby.participants", "space.state", "lobby.presence"}
	if diff := cmp.Diff(wantTypes, gotTypes); diff != "" {
		t.Errorf("join() of the same member: new conn message types mismatch (-want +got):\n%s", diff)
	}
	if got := newMsgs[3]["payload"].(map[string]any)["onlineCount"]; got != float64(2) {
		t.Errorf("join() of the same member: onlineCount = %v, want 2", got)
	}

	// Late disconnect from replaced session must be ignored.
	h.leave(ctx, s1)
	if len(h.byMember) != 2 {
		t.Errorf("leave() of a replaced session: len(byMember) = %d, want 2", len(h.byMember))
	}

	// lobby.leave with null payload removes immediately and closes with 1000.
	c2.popAll(t)
	h.handleMessage(ctx, s1New, []byte(`{"type":"lobby.leave","payload":null}`))
	if !c1New.closed || c1New.closedCode != websocket.StatusNormalClosure {
		t.Errorf("handleMessage(lobby.leave): conn close = (%v, %d), want (true, %d)", c1New.closed, c1New.closedCode, websocket.StatusNormalClosure)
	}
	if len(h.byMember) != 1 {
		t.Errorf("handleMessage(lobby.leave): len(byMember) = %d, want 1", len(h.byMember))
	}
	if diff := cmp.Diff([]string{s1.pid}, createdSpace.left); diff != "" {
		t.Errorf("handleMessage(lobby.leave): space.Leave calls mismatch (-want +got):\n%s", diff)
	}
	peerMsgs = c2.popAll(t)
	if len(peerMsgs) != 1 || peerMsgs[0]["type"] != "lobby.participants" {
		t.Errorf("handleMessage(lobby.leave): peer messages = %v, want single lobby.participants", peerMsgs)
	}

	// Calling leave again (from read loop exit) is a no-op.
	h.leave(ctx, s1New)
	h.leave(ctx, s2)
	if len(h.byMember) != 0 {
		t.Errorf("leave() of every session: len(byMember) = %d, want 0", len(h.byMember))
	}
}

func TestHubPresenceDebounce(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHub(nil, nil, time.Second, slog.New(slog.DiscardHandler))
		defer h.shutdown()
		ctx := t.Context()

		c1 := &testConn{}
		h.join(ctx, Member{MemberID: "1", Nickname: "u1", Avatar: "1"}, c1)
		c1.popAll(t)

		// Rapid joins within debounce window.
		c2 := &testConn{}
		s2 := h.join(ctx, Member{MemberID: "2", Nickname: "u2", Avatar: "1"}, c2)
		c3 := &testConn{}
		h.join(ctx, Member{MemberID: "3", Nickname: "u3", Avatar: "1"}, c3)
		c1.popAll(t)
		c2.popAll(t)
		c3.popAll(t)

		// Before 1s, no debounced lobby.presence broadcast yet.
		time.Sleep(500 * time.Millisecond)
		synctest.Wait()
		if got := c1.popAll(t); len(got) != 0 {
			t.Errorf("join() messages before the presence interval = %v, want none", got)
		}

		// At 1s, single broadcast with onlineCount=3 goes to all members.
		time.Sleep(500 * time.Millisecond)
		synctest.Wait()
		want := []map[string]any{
			{"type": "lobby.presence", "payload": map[string]any{"onlineCount": float64(3)}},
		}
		if diff := cmp.Diff(want, c1.popAll(t)); diff != "" {
			t.Errorf("join() debounced lobby.presence mismatch (-want +got):\n%s", diff)
		}

		// Back to 3 within 1s: the member who was told 4 on joining needs the
		// broadcast.
		c4 := &testConn{}
		s4 := h.join(ctx, Member{MemberID: "4", Nickname: "u4", Avatar: "1"}, c4)
		h.leave(ctx, s2)
		c4.popAll(t)
		time.Sleep(time.Second)
		synctest.Wait()
		if diff := cmp.Diff(want, c4.popAll(t)); diff != "" {
			t.Errorf("join() then leave() debounced lobby.presence mismatch (-want +got):\n%s", diff)
		}

		// Leave reduces count to 2 -> debounced broadcast after 1s.
		h.leave(ctx, s4)
		c1.popAll(t)
		time.Sleep(time.Second)
		synctest.Wait()
		want2 := []map[string]any{
			{"type": "lobby.presence", "payload": map[string]any{"onlineCount": float64(2)}},
		}
		if diff := cmp.Diff(want2, c1.popAll(t)); diff != "" {
			t.Errorf("leave() debounced lobby.presence mismatch (-want +got):\n%s", diff)
		}
	})
}

func TestHubEnvelopeErrorsAndSpaceRouting(t *testing.T) {
	var createdSpace *fakeSpaceRoom
	h := newHub(func(send func(ctx context.Context, participantID string, msg []byte)) SpaceRoom {
		createdSpace = &fakeSpaceRoom{send: send}
		return createdSpace
	}, nil, time.Second, slog.New(slog.DiscardHandler))
	defer h.shutdown()
	ctx := t.Context()

	c := &testConn{}
	s := h.join(ctx, Member{MemberID: "1", Nickname: "u1", Avatar: "1"}, c)
	c.popAll(t)

	tests := []struct {
		name      string
		input     []byte
		wantCause string
		wantField string
	}{
		{name: "invalid_utf8", input: []byte("{\"type\":\"\xff\"}"), wantCause: causeInvalidJSON, wantField: ""},
		{name: "duplicate_field", input: []byte(`{"type":"lobby.leave","type":"lobby.leave"}`), wantCause: causeDuplicateField, wantField: ""},
		{name: "payload_not_object", input: []byte(`{"type":"lobby.leave","payload":[]}`), wantCause: causePayloadNotObject, wantField: "/payload"},
		{name: "wrong_type_field", input: []byte(`{"type":123}`), wantCause: causeWrongFieldType, wantField: "/type"},
		{name: "unknown_type", input: []byte(`{"type":"chat.send","payload":{},"extra":1}`), wantCause: causeUnknownType, wantField: "/type"},
	}

	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			h.handleMessage(ctx, s, tc.input)
			msgs := c.popAll(t)
			if len(msgs) != 1 {
				t.Fatalf("handleMessage(%q) sent %d messages, want 1", tc.input, len(msgs))
			}
			want := map[string]any{
				"type": "lobby.error",
				"payload": map[string]any{
					"reason":  errorReasonInvalidMessage,
					"message": errorProblems[tc.wantCause] + "; fix the message and send it again",
					"metadata": map[string]any{
						"cause": tc.wantCause,
						"field": tc.wantField,
					},
				},
			}
			if diff := cmp.Diff(want, msgs[0]); diff != "" {
				t.Errorf("handleMessage(%q) error mismatch (-want +got):\n%s", tc.input, diff)
			}
		})
	}

	// space.* message is routed to SpaceRoom.
	h.handleMessage(ctx, s, []byte(`{"type":"space.move","payload":{"x":1,"z":2,"yawRad":0,"pose":"STAND"}}`))
	if len(createdSpace.received) != 1 {
		t.Errorf("handleMessage(space.move): space.Receive calls = %d, want 1", len(createdSpace.received))
	}
	msgs := c.popAll(t)
	if len(msgs) != 1 || msgs[0]["type"] != "space.moved" {
		t.Errorf("handleMessage(space.move) messages = %v, want space.moved", msgs)
	}
}
