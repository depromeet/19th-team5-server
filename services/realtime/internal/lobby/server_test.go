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

func dialLobby(ctx context.Context, t *testing.T, url string) *websocket.Conn {
	t.Helper()
	ws, resp, err := websocket.Dial(ctx, url, nil)
	if resp != nil && resp.Body != nil {
		// The body is not read; Close only releases it.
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
	t.Cleanup(func() {
		// Best-effort server shutdown during test cleanup.
		_ = srv.Shutdown(context.Background())
	})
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
	// The body is not read; Close only releases it.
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
	// The body is not read; Close only releases it.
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
	// The body is not read; Close only releases it.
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
	// The body is not read; Close only releases it.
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
	t.Cleanup(func() {
		// Best-effort server shutdown during test cleanup.
		_ = srv.Shutdown(context.Background())
	})
	ts := httptest.NewServer(srv)
	t.Cleanup(ts.Close)
	wsURL := "ws" + strings.TrimPrefix(ts.URL, "http")

	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()

	// Successful auto-join receives lobby.joined, lobby.participants, space.state, lobby.presence.
	ws1 := dialLobby(ctx, t, wsURL+"/ws/lobby?ticket=t1")
	defer func() {
		// CloseNow fails only if the connection is already closed.
		_ = ws1.CloseNow()
	}()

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
		t.Errorf("ServeHTTP(t1) initial messages mismatch (-want +got):\n%s", diff)
	}

	// ErrForbidden -> 4003.
	ws2 := dialLobby(ctx, t, wsURL+"/ws/lobby?ticket=t2")
	defer func() {
		// CloseNow fails only if the connection is already closed.
		_ = ws2.CloseNow()
	}()
	_, _, err := ws2.Read(ctx)
	if got := websocket.CloseStatus(err); got != websocket.StatusCode(closeForbidden) {
		t.Errorf("ServeHTTP(t2) close status = %v, want %d", got, closeForbidden)
	}

	// Other error -> 1013.
	ws3 := dialLobby(ctx, t, wsURL+"/ws/lobby?ticket=t3")
	defer func() {
		// CloseNow fails only if the connection is already closed.
		_ = ws3.CloseNow()
	}()
	_, _, err = ws3.Read(ctx)
	if got := websocket.CloseStatus(err); got != websocket.StatusCode(closeTryAgainLater) {
		t.Errorf("ServeHTTP(t3) close status = %v, want %d", got, closeTryAgainLater)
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
	defer func() {
		// CloseNow fails only if the connection is already closed.
		_ = ws1.CloseNow()
	}()
	// Drain initial 3 messages (joined, participants, presence).
	for range 3 {
		_ = readJSON(ctx, t, ws1)
	}

	ws2 := dialLobby(ctx, t, wsURL+"/ws/lobby?ticket=t2")
	defer func() {
		// CloseNow fails only if the connection is already closed.
		_ = ws2.CloseNow()
	}()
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
		t.Errorf("Shutdown() error = %v, want nil", err)
	}

	select {
	case <-memberCanceled:
	default:
		t.Errorf("Shutdown() did not cancel the in-flight Member() context")
	}

	if got := websocket.CloseStatus(<-ws1ErrCh); got != websocket.StatusGoingAway {
		t.Errorf("Shutdown(): ws1 close status = %v, want %v", got, websocket.StatusGoingAway)
	}
	if got := websocket.CloseStatus(<-ws2ErrCh); got != websocket.StatusGoingAway {
		t.Errorf("Shutdown(): ws2 close status = %v, want %v", got, websocket.StatusGoingAway)
	}

	// Idempotent second Shutdown.
	if err := srv.Shutdown(shutdownCtx); err != nil {
		t.Errorf("second Shutdown() error = %v, want nil", err)
	}

	// New connection after Shutdown is rejected with 1001 Going Away.
	wsAfter := dialLobby(ctx, t, wsURL+"/ws/lobby?ticket=t1")
	defer func() {
		// CloseNow fails only if the connection is already closed.
		_ = wsAfter.CloseNow()
	}()
	_, _, err := wsAfter.Read(ctx)
	if got := websocket.CloseStatus(err); got != websocket.StatusGoingAway {
		t.Errorf("ServeHTTP() after Shutdown(): close status = %v, want %v", got, websocket.StatusGoingAway)
	}
}

func TestServerShutdownCancelsInFlightChat(t *testing.T) {
	started := make(chan struct{})
	canceled := make(chan struct{})
	store := fakeChatStore{fn: func(ctx context.Context, _ ChatMessageInput) (ChatMessage, error) {
		close(started)
		<-ctx.Done()
		close(canceled)
		return ChatMessage{}, ctx.Err()
	}}
	srv := NewServer(
		&fakeVerifier{members: map[string]string{"t1": "1"}},
		fakeMemberStore{fn: func(_ context.Context, id string) (Member, error) {
			return Member{MemberID: id, Nickname: "u1", Avatar: "1"}, nil
		}},
		Options{ChatStore: store},
	)
	ts := httptest.NewServer(srv)
	defer ts.Close()

	ctx := t.Context()
	ws := dialLobby(ctx, t, strings.Replace(ts.URL, "http", "ws", 1)+"/ws/lobby?ticket=t1")
	defer func() {
		// Best-effort cleanup of test client connection.
		_ = ws.CloseNow()
	}()

	// Drain initial 3 messages (joined, participants, presence).
	for range 3 {
		if _, _, err := ws.Read(ctx); err != nil {
			t.Fatalf("ws.Read initial failed: %v", err)
		}
	}

	if err := ws.Write(ctx, websocket.MessageText, []byte(`{"type":"chat.send","payload":{"text":"slow"}}`)); err != nil {
		t.Fatalf("ws.Write chat.send failed: %v", err)
	}
	<-started

	shutdownDone := make(chan error, 1)
	go func() {
		shutdownDone <- srv.Shutdown(ctx)
	}()

	<-canceled
	// Read the 1001 Going Away close frame so Shutdown finishes cleanly.
	_, _, err := ws.Read(ctx)
	if websocket.CloseStatus(err) != websocket.StatusGoingAway {
		t.Errorf("Shutdown(): close status = %v, want %v", websocket.CloseStatus(err), websocket.StatusGoingAway)
	}
	if err := <-shutdownDone; err != nil {
		t.Errorf("Shutdown() = %v, want nil", err)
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
	defer func() {
		// CloseNow fails only if the connection is already closed.
		_ = ws.CloseNow()
	}()
	for range 3 {
		_ = readJSON(ctx, t, ws)
	}

	// Do not read from ws so the close handshake stalls and Shutdown hits its deadline.
	expiredCtx, expiredCancel := context.WithTimeout(t.Context(), 20*time.Millisecond)
	defer expiredCancel()
	start := time.Now()
	if err := srv.Shutdown(expiredCtx); !errors.Is(err, context.DeadlineExceeded) {
		t.Errorf("Shutdown() error = %v, want %v", err, context.DeadlineExceeded)
	}
	// The close handshake alone would take 5s to time out.
	if got := time.Since(start); got > 2*time.Second {
		t.Errorf("Shutdown() with an expired context took %v, want at most 2s", got)
	}
}

func TestServerPingTimeoutAndSlowConsumer(t *testing.T) {
	verifier := &fakeVerifier{members: map[string]string{"t1": "1"}}
	store := fakeMemberStore{fn: func(_ context.Context, memberID string) (Member, error) {
		return Member{MemberID: memberID, Nickname: "u1", Avatar: "1"}, nil
	}}
	srv := NewServer(verifier, store, Options{PingInterval: 20 * time.Millisecond})
	t.Cleanup(func() {
		// Best-effort server shutdown during test cleanup.
		_ = srv.Shutdown(context.Background())
	})
	ts := httptest.NewServer(srv)
	t.Cleanup(ts.Close)
	wsURL := "ws" + strings.TrimPrefix(ts.URL, "http")

	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()

	// Client stops reading so it never answers ping -> pingLoop closes the connection.
	ws := dialLobby(ctx, t, wsURL+"/ws/lobby?ticket=t1")
	defer func() {
		// CloseNow fails only if the connection is already closed.
		_ = ws.CloseNow()
	}()
	for range 3 {
		_ = readJSON(ctx, t, ws)
	}
	time.Sleep(80 * time.Millisecond)
	if _, _, err := ws.Read(ctx); err == nil {
		t.Errorf("ServeHTTP() ping timeout: ws.Read() succeeded, want error")
	}

	// Slow consumer: filling sendCh beyond capacity triggers closeNow.
	ws2 := dialLobby(ctx, t, wsURL+"/ws/lobby?ticket=t1")
	defer func() {
		// CloseNow fails only if the connection is already closed.
		_ = ws2.CloseNow()
	}()
	canceled := false
	wc := newWSConn(ws2, func() { canceled = true })
	for range sendQueueSize + 1 {
		wc.send([]byte(`{}`))
	}
	if !canceled {
		t.Errorf("wsConn.send() on a full queue did not call closeNow")
	}
}

func TestWSConnWriteFailureClosesNow(t *testing.T) {
	accepted := make(chan *websocket.Conn, 1)
	ts := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		ws, err := websocket.Accept(w, r, nil)
		if err != nil {
			t.Errorf("websocket.Accept() failed: %v", err)
			close(accepted)
			return
		}
		accepted <- ws
		<-r.Context().Done()
	}))
	t.Cleanup(ts.Close)
	client := dialLobby(t.Context(), t, "ws"+strings.TrimPrefix(ts.URL, "http"))
	defer func() {
		// CloseNow fails only if the connection is already closed.
		_ = client.CloseNow()
	}()
	ws, ok := <-accepted
	if !ok {
		t.FailNow()
	}

	cancelled := make(chan struct{})
	wc := newWSConn(ws, func() { close(cancelled) })
	wc.startWriter(context.WithoutCancel(t.Context()))
	// Close the socket under the writer so that its next Write fails.
	// The socket is closed on purpose; the error does not matter.
	_ = ws.CloseNow()
	wc.send([]byte(`{"type":"lobby.error"}`))

	select {
	case <-cancelled:
	case <-time.After(5 * time.Second):
		t.Fatal("wsConn.send() after the socket closed did not call cancel, want the writer to close the connection")
	}
}
