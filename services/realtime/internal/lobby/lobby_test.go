package lobby

import (
	"context"
	"encoding/json/v2"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"testing/synctest"
	"time"

	"github.com/coder/websocket"
	"github.com/google/go-cmp/cmp"
)

type fakeVerifier struct {
	mu      sync.Mutex
	calls   int
	members map[string]string
}

func (v *fakeVerifier) Verify(_ context.Context, ticket string) (string, error) {
	v.mu.Lock()
	v.calls++
	v.mu.Unlock()
	if id, ok := v.members[ticket]; ok {
		return id, nil
	}
	return "", errors.New("invalid ticket")
}

func (v *fakeVerifier) callCount() int {
	v.mu.Lock()
	defer v.mu.Unlock()
	return v.calls
}

type fakeMemberStore struct {
	fn func(ctx context.Context, memberID string) (Member, error)
}

func (s fakeMemberStore) Member(ctx context.Context, memberID string) (Member, error) {
	return s.fn(ctx, memberID)
}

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
	closedCode  int
	closeReason string
	closed      bool
}

func (c *testConn) send(msg []byte) {
	c.mu.Lock()
	defer c.mu.Unlock()
	cp := make([]byte, len(msg))
	copy(cp, msg)
	c.msgs = append(c.msgs, cp)
}

func (c *testConn) close(code int, reason string) {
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

func dialLobby(ctx context.Context, t *testing.T, url string) *websocket.Conn {
	t.Helper()
	ws, resp, err := websocket.Dial(ctx, url, nil)
	if resp != nil && resp.Body != nil {
		_ = resp.Body.Close()
	}
	if err != nil {
		t.Fatalf("Dial(%q) failed: %v", url, err)
	}
	return ws
}

func readJSON(ctx context.Context, t *testing.T, ws *websocket.Conn) map[string]any {
	t.Helper()
	_, data, err := ws.Read(ctx)
	if err != nil {
		t.Fatalf("ws.Read failed: %v", err)
	}
	var m map[string]any
	if err := json.Unmarshal(data, &m); err != nil {
		t.Fatalf("json.Unmarshal(%q) failed: %v", string(data), err)
	}
	return m
}

func TestServeHTTPHandshakeValidation(t *testing.T) {
	verifier := &fakeVerifier{members: map[string]string{"good": "1"}}
	store := fakeMemberStore{fn: func(_ context.Context, memberID string) (Member, error) {
		return Member{MemberID: memberID, Nickname: "닉", Avatar: "1"}, nil
	}}
	srv := NewServer(verifier, store, Options{})
	t.Cleanup(func() { _ = srv.Shutdown(context.Background()) })
	ts := httptest.NewServer(srv)
	t.Cleanup(ts.Close)

	// Non-GET must be rejected before ticket verification.
	req, err := http.NewRequestWithContext(t.Context(), http.MethodPost, ts.URL+"/ws/lobby?ticket=good", nil)
	if err != nil {
		t.Fatalf("NewRequestWithContext(POST) failed: %v", err)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("POST failed: %v", err)
	}
	_ = resp.Body.Close()
	if resp.StatusCode != http.StatusMethodNotAllowed {
		t.Errorf("POST status = %d, want %d", resp.StatusCode, http.StatusMethodNotAllowed)
	}
	if got := resp.Header.Get("Allow"); got != http.MethodGet {
		t.Errorf("Allow header = %q, want %q", got, http.MethodGet)
	}
	if got := verifier.callCount(); got != 0 {
		t.Errorf("verifier calls after POST = %d, want 0", got)
	}

	// Missing ticket -> 401.
	req, err = http.NewRequestWithContext(t.Context(), http.MethodGet, ts.URL+"/ws/lobby", nil)
	if err != nil {
		t.Fatalf("NewRequestWithContext(GET) failed: %v", err)
	}
	resp, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("GET without ticket failed: %v", err)
	}
	_ = resp.Body.Close()
	if resp.StatusCode != http.StatusUnauthorized {
		t.Errorf("GET without ticket status = %d, want %d", resp.StatusCode, http.StatusUnauthorized)
	}

	// Invalid ticket -> 401.
	req, err = http.NewRequestWithContext(t.Context(), http.MethodGet, ts.URL+"/ws/lobby?ticket=bad", nil)
	if err != nil {
		t.Fatalf("NewRequestWithContext(GET bad) failed: %v", err)
	}
	resp, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("GET invalid ticket failed: %v", err)
	}
	_ = resp.Body.Close()
	if resp.StatusCode != http.StatusUnauthorized {
		t.Errorf("GET invalid ticket status = %d, want %d", resp.StatusCode, http.StatusUnauthorized)
	}

	// Valid ticket without WebSocket upgrade headers -> websocket.Accept fails (426).
	req, err = http.NewRequestWithContext(t.Context(), http.MethodGet, ts.URL+"/ws/lobby?ticket=good", nil)
	if err != nil {
		t.Fatalf("NewRequestWithContext(GET non-ws) failed: %v", err)
	}
	resp, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("GET non-ws failed: %v", err)
	}
	_ = resp.Body.Close()
	if resp.StatusCode != http.StatusUpgradeRequired {
		t.Errorf("GET non-ws status = %d, want %d", resp.StatusCode, http.StatusUpgradeRequired)
	}
}

func TestServeHTTPAutoJoinAndErrors(t *testing.T) {
	verifier := &fakeVerifier{members: map[string]string{
		"t1": "1",
		"t2": "2",
		"t3": "3",
	}}
	store := fakeMemberStore{fn: func(_ context.Context, memberID string) (Member, error) {
		switch memberID {
		case "1":
			return Member{
				MemberID:         "1",
				Nickname:         "모잉",
				Avatar:           "2",
				CareerLevel:      "Y1_TO_3",
				IntervieweeCount: 2,
				InterviewerCount: 1,
			}, nil
		case "2":
			return Member{}, fmt.Errorf("withdrawn: %w", ErrForbidden)
		default:
			return Member{}, errors.New("core unavailable")
		}
	}}
	srv := NewServer(verifier, store, Options{
		NewSpaceRoom: func(send func(ctx context.Context, participantID string, msg []byte)) SpaceRoom {
			return &fakeSpaceRoom{send: send}
		},
	})
	t.Cleanup(func() { _ = srv.Shutdown(context.Background()) })
	ts := httptest.NewServer(srv)
	t.Cleanup(ts.Close)
	wsURL := "ws" + strings.TrimPrefix(ts.URL, "http")

	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()

	// Successful auto-join receives lobby.joined, lobby.participants, space.state, lobby.presence.
	ws1 := dialLobby(ctx, t, wsURL+"/ws/lobby?ticket=t1")
	defer func() { _ = ws1.CloseNow() }()

	gotMsgs := []map[string]any{
		readJSON(ctx, t, ws1),
		readJSON(ctx, t, ws1),
		readJSON(ctx, t, ws1),
		readJSON(ctx, t, ws1),
	}
	wantMsgs := []map[string]any{
		{"type": "lobby.joined", "payload": map[string]any{"participantId": "p1"}},
		{
			"type": "lobby.participants",
			"payload": map[string]any{
				"participants": []any{
					map[string]any{
						"participantId":    "p1",
						"nickname":         "모잉",
						"avatar":           "2",
						"careerLevel":      "Y1_TO_3",
						"intervieweeCount": float64(2),
						"interviewerCount": float64(1),
					},
				},
			},
		},
		{"type": "space.state", "payload": map[string]any{"avatars": []any{}}},
		{"type": "lobby.presence", "payload": map[string]any{"onlineCount": float64(1)}},
	}
	if diff := cmp.Diff(wantMsgs, gotMsgs); diff != "" {
		t.Errorf("initial messages mismatch (-want +got):\n%s", diff)
	}

	// ErrForbidden -> 4003.
	ws2 := dialLobby(ctx, t, wsURL+"/ws/lobby?ticket=t2")
	defer func() { _ = ws2.CloseNow() }()
	_, _, err := ws2.Read(ctx)
	if got := websocket.CloseStatus(err); got != websocket.StatusCode(closeForbidden) {
		t.Errorf("t2 close status = %v, want %d", got, closeForbidden)
	}

	// Other error -> 1013.
	ws3 := dialLobby(ctx, t, wsURL+"/ws/lobby?ticket=t3")
	defer func() { _ = ws3.CloseNow() }()
	_, _, err = ws3.Read(ctx)
	if got := websocket.CloseStatus(err); got != websocket.StatusCode(closeTryAgainLater) {
		t.Errorf("t3 close status = %v, want %d", got, closeTryAgainLater)
	}
}

func TestHubChannelAssignmentSortingAndRemoval(t *testing.T) {
	h := newHub(nil, nil, time.Second, nil)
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
		t.Fatalf("len(channels) = %d, want 2", len(h.channels))
	}
	ch1ID := sessions[0].ch.id
	ch2ID := sessions[10].ch.id
	if ch1ID == ch2ID {
		t.Fatalf("member 11 placed in same channel %d as member 1", ch1ID)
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
		t.Fatalf("channel 1 participant count = %d, want 10", len(participants))
	}
	gotIDs := make([]string, 0, len(participants))
	for _, raw := range participants {
		p := raw.(map[string]any)
		gotIDs = append(gotIDs, p["participantId"].(string))
		if _, hasCareer := p["careerLevel"]; hasCareer {
			t.Errorf("participant %v unexpectedly has careerLevel", p["participantId"])
		}
	}
	wantIDs := []string{"p1", "p2", "p3", "p4", "p5", "p6", "p7", "p8", "p9", "p10"}
	if diff := cmp.Diff(wantIDs, gotIDs); diff != "" {
		t.Errorf("channel 1 order mismatch (-want +got):\n%s", diff)
	}

	// Member 1 leaves channel 1 -> channel 1 has 9, channel 2 has 1.
	// Next member (m12) must join channel 1 (most populated non-full channel).
	h.leave(ctx, sessions[0])
	c12 := &testConn{}
	s12 := h.join(ctx, Member{MemberID: "m12", Nickname: "유저12", Avatar: "2"}, c12)
	if s12.ch.id != ch1ID {
		t.Errorf("m12 assigned to channel %d, want %d (most populated non-full)", s12.ch.id, ch1ID)
	}

	// Last member leaves channel 2 -> channel 2 is removed.
	h.leave(ctx, sessions[10])
	if _, exists := h.channels[ch2ID]; exists {
		t.Errorf("empty channel %d was not removed", ch2ID)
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
		t.Fatalf("m22 placed in full channel %d", ch1ID)
	}
	for _, f := range fillers {
		h.leave(ctx, f)
	}
	// Now channel 1 (id=1) has 1 member, channel 3 (id=3) has 1 member.
	sTie := h.join(ctx, Member{MemberID: "m23", Nickname: "u", Avatar: "1"}, &testConn{})
	if sTie.ch.id != ch1ID {
		t.Errorf("tie-break assigned to channel %d, want smaller channel ID %d", sTie.ch.id, ch1ID)
	}
}

func TestHubDuplicateJoinInPlaceAndImmediateLeave(t *testing.T) {
	var createdSpace *fakeSpaceRoom
	h := newHub(func(send func(ctx context.Context, participantID string, msg []byte)) SpaceRoom {
		createdSpace = &fakeSpaceRoom{send: send}
		return createdSpace
	}, nil, time.Second, nil)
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
		t.Errorf("old conn close = (%v, %d), want (true, %d)", c1.closed, c1.closedCode, closeReplaced)
	}
	if s1New.pid != s1.pid || s1New.ch.id != s1.ch.id {
		t.Errorf("replaced session = (%s, ch %d), want (%s, ch %d)", s1New.pid, s1New.ch.id, s1.pid, s1.ch.id)
	}
	// Peer receives lobby.participants exactly once with updated nickname.
	peerMsgs := c2.popAll(t)
	if len(peerMsgs) != 1 || peerMsgs[0]["type"] != "lobby.participants" {
		t.Errorf("peer messages on replace = %v, want single lobby.participants", peerMsgs)
	}
	// New conn receives joined, participants, space.state, presence (onlineCount=2).
	newMsgs := c1New.popAll(t)
	gotTypes := make([]string, 0, len(newMsgs))
	for _, m := range newMsgs {
		gotTypes = append(gotTypes, m["type"].(string))
	}
	wantTypes := []string{"lobby.joined", "lobby.participants", "space.state", "lobby.presence"}
	if diff := cmp.Diff(wantTypes, gotTypes); diff != "" {
		t.Errorf("new conn message types mismatch (-want +got):\n%s", diff)
	}
	if got := newMsgs[3]["payload"].(map[string]any)["onlineCount"]; got != float64(2) {
		t.Errorf("onlineCount after replace = %v, want 2", got)
	}

	// Late disconnect from replaced session must be ignored.
	h.leave(ctx, s1)
	if len(h.byMember) != 2 {
		t.Errorf("len(byMember) after stale leave = %d, want 2", len(h.byMember))
	}

	// lobby.leave with null payload removes immediately and closes with 1000.
	c2.popAll(t)
	h.handleMessage(ctx, s1New, []byte(`{"type":"lobby.leave","payload":null}`))
	if !c1New.closed || c1New.closedCode != closeNormal {
		t.Errorf("c1New close after lobby.leave = (%v, %d), want (true, %d)", c1New.closed, c1New.closedCode, closeNormal)
	}
	if len(h.byMember) != 1 {
		t.Errorf("len(byMember) immediately after lobby.leave = %d, want 1", len(h.byMember))
	}
	if diff := cmp.Diff([]string{s1.pid}, createdSpace.left); diff != "" {
		t.Errorf("space.Leave calls mismatch (-want +got):\n%s", diff)
	}
	peerMsgs = c2.popAll(t)
	if len(peerMsgs) != 1 || peerMsgs[0]["type"] != "lobby.participants" {
		t.Errorf("peer messages after lobby.leave = %v, want single lobby.participants", peerMsgs)
	}

	// Calling leave again (from read loop exit) is a no-op.
	h.leave(ctx, s1New)
	h.leave(ctx, s2)
	if len(h.byMember) != 0 {
		t.Errorf("len(byMember) after all left = %d, want 0", len(h.byMember))
	}
}

func TestHubPresenceDebounce(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := newHub(nil, nil, time.Second, nil)
		defer h.shutdown()
		ctx := t.Context()

		c1 := &testConn{}
		s1 := h.join(ctx, Member{MemberID: "1", Nickname: "u1", Avatar: "1"}, c1)
		c1.popAll(t)

		// Rapid joins within debounce window.
		c2 := &testConn{}
		s2 := h.join(ctx, Member{MemberID: "2", Nickname: "u2", Avatar: "1"}, c2)
		c3 := &testConn{}
		_ = h.join(ctx, Member{MemberID: "3", Nickname: "u3", Avatar: "1"}, c3)
		c1.popAll(t)
		c2.popAll(t)
		c3.popAll(t)

		// Before 1s, no debounced lobby.presence broadcast yet.
		time.Sleep(500 * time.Millisecond)
		synctest.Wait()
		if got := c1.popAll(t); len(got) != 0 {
			t.Errorf("messages before debounce interval = %v, want none", got)
		}

		// At 1s, single broadcast with onlineCount=3 goes to all members.
		time.Sleep(500 * time.Millisecond)
		synctest.Wait()
		want := []map[string]any{
			{"type": "lobby.presence", "payload": map[string]any{"onlineCount": float64(3)}},
		}
		if diff := cmp.Diff(want, c1.popAll(t)); diff != "" {
			t.Errorf("c1 debounced presence mismatch (-want +got):\n%s", diff)
		}

		// Join and leave back to 3 within 1s -> count unchanged, no broadcast.
		c4 := &testConn{}
		s4 := h.join(ctx, Member{MemberID: "4", Nickname: "u4", Avatar: "1"}, c4)
		h.leave(ctx, s4)
		c1.popAll(t)
		time.Sleep(time.Second)
		synctest.Wait()
		if got := c1.popAll(t); len(got) != 0 {
			t.Errorf("presence broadcast when count unchanged = %v, want none", got)
		}

		// Leave reduces count to 2 -> debounced broadcast after 1s.
		h.leave(ctx, s2)
		c1.popAll(t)
		time.Sleep(time.Second)
		synctest.Wait()
		want2 := []map[string]any{
			{"type": "lobby.presence", "payload": map[string]any{"onlineCount": float64(2)}},
		}
		if diff := cmp.Diff(want2, c1.popAll(t)); diff != "" {
			t.Errorf("c1 presence after leave mismatch (-want +got):\n%s", diff)
		}
		_ = s1
	})
}

func TestHubEnvelopeErrorsAndSpaceRouting(t *testing.T) {
	var createdSpace *fakeSpaceRoom
	h := newHub(func(send func(ctx context.Context, participantID string, msg []byte)) SpaceRoom {
		createdSpace = &fakeSpaceRoom{send: send}
		return createdSpace
	}, nil, time.Second, nil)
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
		{name: "invalid_json", input: []byte(`{`), wantCause: causeInvalidJSON, wantField: ""},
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
		t.Errorf("space received count = %d, want 1", len(createdSpace.received))
	}
	msgs := c.popAll(t)
	if len(msgs) != 1 || msgs[0]["type"] != "space.moved" {
		t.Errorf("space response = %v, want space.moved", msgs)
	}
}

func TestServerShutdownCancelsInFlightGetMember(t *testing.T) {
	verifier := &fakeVerifier{members: map[string]string{"t1": "1", "t2": "2"}}
	inFlight := make(chan struct{})
	memberCanceled := make(chan struct{})
	store := fakeMemberStore{fn: func(ctx context.Context, memberID string) (Member, error) {
		if memberID == "1" {
			return Member{MemberID: "1", Nickname: "u1", Avatar: "1"}, nil
		}
		close(inFlight)
		<-ctx.Done()
		close(memberCanceled)
		return Member{}, ctx.Err()
	}}
	srv := NewServer(verifier, store, Options{PingInterval: time.Hour})
	ts := httptest.NewServer(srv)
	t.Cleanup(ts.Close)
	wsURL := "ws" + strings.TrimPrefix(ts.URL, "http")

	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()

	ws1 := dialLobby(ctx, t, wsURL+"/ws/lobby?ticket=t1")
	defer func() { _ = ws1.CloseNow() }()
	// Drain initial 3 messages (joined, participants, presence).
	for range 3 {
		_ = readJSON(ctx, t, ws1)
	}

	ws2 := dialLobby(ctx, t, wsURL+"/ws/lobby?ticket=t2")
	defer func() { _ = ws2.CloseNow() }()
	<-inFlight

	ws1ErrCh := make(chan error, 1)
	go func() {
		_, _, err := ws1.Read(ctx)
		ws1ErrCh <- err
	}()
	ws2ErrCh := make(chan error, 1)
	go func() {
		_, _, err := ws2.Read(ctx)
		ws2ErrCh <- err
	}()

	shutdownCtx, shutdownCancel := context.WithTimeout(t.Context(), 2*time.Second)
	defer shutdownCancel()
	if err := srv.Shutdown(shutdownCtx); err != nil {
		t.Errorf("Shutdown returned error: %v", err)
	}

	select {
	case <-memberCanceled:
	default:
		t.Errorf("in-flight GetMember context was not canceled on Shutdown")
	}

	if got := websocket.CloseStatus(<-ws1ErrCh); got != websocket.StatusGoingAway {
		t.Errorf("ws1 close status = %v, want %v", got, websocket.StatusGoingAway)
	}
	if got := websocket.CloseStatus(<-ws2ErrCh); got != websocket.StatusGoingAway {
		t.Errorf("ws2 close status = %v, want %v", got, websocket.StatusGoingAway)
	}

	// Idempotent second Shutdown.
	if err := srv.Shutdown(shutdownCtx); err != nil {
		t.Errorf("second Shutdown returned error: %v", err)
	}

	// New connection after Shutdown is rejected with 1001 Going Away.
	wsAfter := dialLobby(ctx, t, wsURL+"/ws/lobby?ticket=t1")
	defer func() { _ = wsAfter.CloseNow() }()
	_, _, err := wsAfter.Read(ctx)
	if got := websocket.CloseStatus(err); got != websocket.StatusGoingAway {
		t.Errorf("post-shutdown close status = %v, want %v", got, websocket.StatusGoingAway)
	}
}

func TestServerShutdownTimeoutForcesCloseNow(t *testing.T) {
	verifier := &fakeVerifier{members: map[string]string{"t1": "1"}}
	store := fakeMemberStore{fn: func(_ context.Context, memberID string) (Member, error) {
		return Member{MemberID: memberID, Nickname: "u1", Avatar: "1"}, nil
	}}
	srv := NewServer(verifier, store, Options{PingInterval: time.Hour})
	ts := httptest.NewServer(srv)
	t.Cleanup(ts.Close)
	wsURL := "ws" + strings.TrimPrefix(ts.URL, "http")

	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()

	ws := dialLobby(ctx, t, wsURL+"/ws/lobby?ticket=t1")
	defer func() { _ = ws.CloseNow() }()
	for range 3 {
		_ = readJSON(ctx, t, ws)
	}

	// Do not read from ws so the close handshake stalls and Shutdown hits its deadline.
	expiredCtx, expiredCancel := context.WithTimeout(t.Context(), 20*time.Millisecond)
	defer expiredCancel()
	if err := srv.Shutdown(expiredCtx); !errors.Is(err, context.DeadlineExceeded) {
		t.Errorf("Shutdown err = %v, want context.DeadlineExceeded", err)
	}
}

func TestServerPingTimeoutAndSlowConsumer(t *testing.T) {
	verifier := &fakeVerifier{members: map[string]string{"t1": "1"}}
	store := fakeMemberStore{fn: func(_ context.Context, memberID string) (Member, error) {
		return Member{MemberID: memberID, Nickname: "u1", Avatar: "1"}, nil
	}}
	srv := NewServer(verifier, store, Options{PingInterval: 20 * time.Millisecond})
	t.Cleanup(func() { _ = srv.Shutdown(context.Background()) })
	ts := httptest.NewServer(srv)
	t.Cleanup(ts.Close)
	wsURL := "ws" + strings.TrimPrefix(ts.URL, "http")

	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()

	// Client stops reading so it never answers ping -> pingLoop closes the connection.
	ws := dialLobby(ctx, t, wsURL+"/ws/lobby?ticket=t1")
	defer func() { _ = ws.CloseNow() }()
	for range 3 {
		_ = readJSON(ctx, t, ws)
	}
	time.Sleep(80 * time.Millisecond)
	if _, _, err := ws.Read(ctx); err == nil {
		t.Errorf("ws.Read after ping timeout succeeded, want error")
	}

	// Slow consumer: filling sendCh beyond capacity triggers closeNow.
	ws2 := dialLobby(ctx, t, wsURL+"/ws/lobby?ticket=t1")
	defer func() { _ = ws2.CloseNow() }()
	canceled := false
	wc := newWSConn(ws2, func() { canceled = true })
	for range sendQueueSize + 1 {
		wc.send([]byte(`{}`))
	}
	if !canceled {
		t.Errorf("wsConn.send on full queue did not call closeNow")
	}
}
