package lobby_test

import (
	"context"
	"encoding/json/v2"
	"fmt"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/lobby"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/space"
	"github.com/google/go-cmp/cmp"
)

type stubVerifier struct{}

func (stubVerifier) Verify(_ context.Context, ticket string) (string, error) {
	return ticket, nil
}

type stubMemberStore struct{}

func (stubMemberStore) Member(_ context.Context, memberID string) (lobby.Member, error) {
	return lobby.Member{
		MemberID: memberID,
		Nickname: "유저" + memberID,
		Avatar:   "1",
	}, nil
}

func dialWS(ctx context.Context, t *testing.T, url string) *websocket.Conn {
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

func readMsg(ctx context.Context, t *testing.T, ws *websocket.Conn) map[string]any {
	t.Helper()
	_, data, err := ws.Read(ctx)
	if err != nil {
		t.Fatalf("ws.Read failed: %v", err)
	}
	var m map[string]any
	if err := json.Unmarshal(data, &m); err != nil {
		t.Fatalf("json.Unmarshal failed: %v", err)
	}
	return m
}

func readUntilType(ctx context.Context, t *testing.T, ws *websocket.Conn, wantType string) map[string]any {
	t.Helper()
	for {
		m := readMsg(ctx, t, ws)
		if m["type"] == wantType {
			return m
		}
	}
}

func TestLobbySpaceSyncAndChannelIsolation(t *testing.T) {
	srv := lobby.NewServer(stubVerifier{}, stubMemberStore{}, lobby.Options{
		NewSpaceRoom: func(send func(ctx context.Context, participantID string, msg []byte)) lobby.SpaceRoom {
			return space.NewRoom(send)
		},
		PresenceInterval: time.Hour,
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

	// Connect 10 members to fill channel 1, and member 11 into channel 2.
	conns := make([]*websocket.Conn, 0, 11)
	pids := make([]string, 0, 11)
	for i := 1; i <= 11; i++ {
		ws := dialWS(ctx, t, fmt.Sprintf("%s/ws/lobby?ticket=m%d", wsURL, i))
		t.Cleanup(func() {
			// CloseNow fails only if the connection is already closed.
			_ = ws.CloseNow()
		})
		joined := readUntilType(ctx, t, ws, "lobby.joined")
		pids = append(pids, joined["payload"].(map[string]any)["participantId"].(string))
		_ = readUntilType(ctx, t, ws, "lobby.presence")
		conns = append(conns, ws)
	}

	// Member 1 moves in channel 1.
	move := `{"type":"space.move","payload":{"x":3.5,"z":-2,"yawRad":1.25,"pose":"SIT"}}`
	if err := conns[0].Write(ctx, websocket.MessageText, []byte(move)); err != nil {
		t.Fatalf("Write space.move failed: %v", err)
	}

	// Member 2 (same channel 1) receives space.moved.
	gotMoved := readUntilType(ctx, t, conns[1], "space.moved")
	wantMoved := map[string]any{
		"type": "space.moved",
		"payload": map[string]any{
			"participantId": pids[0],
			"x":             float64(3.5),
			"z":             float64(-2),
			"yawRad":        float64(1.25),
			"pose":          "SIT",
		},
	}
	if diff := cmp.Diff(wantMoved, gotMoved); diff != "" {
		t.Errorf("channel 1 space.moved mismatch (-want +got):\n%s", diff)
	}

	// Member 11 (channel 2) must not receive channel 1's space.moved.
	shortCtx, shortCancel := context.WithTimeout(ctx, 100*time.Millisecond)
	_, data, err := conns[10].Read(shortCtx)
	shortCancel()
	if err == nil {
		t.Errorf("channel 2 member unexpectedly received %q", string(data))
	}

	// Member 1 leaves via lobby.leave; drain any queued messages until close.
	if err := conns[0].Write(ctx, websocket.MessageText, []byte(`{"type":"lobby.leave"}`)); err != nil {
		t.Fatalf("Write lobby.leave failed: %v", err)
	}
	var closeErr error
	for {
		_, _, closeErr = conns[0].Read(ctx)
		if closeErr != nil {
			break
		}
	}
	if got := websocket.CloseStatus(closeErr); got != websocket.StatusNormalClosure {
		t.Errorf("m1 close status = %v, want %v", got, websocket.StatusNormalClosure)
	}

	ws12 := dialWS(ctx, t, wsURL+"/ws/lobby?ticket=m12")
	defer func() {
		// CloseNow fails only if the connection is already closed.
		_ = ws12.CloseNow()
	}()
	gotState := readUntilType(ctx, t, ws12, "space.state")
	wantState := map[string]any{
		"type":    "space.state",
		"payload": map[string]any{"avatars": []any{}},
	}
	if diff := cmp.Diff(wantState, gotState); diff != "" {
		t.Errorf("space.state after m1 left mismatch (-want +got):\n%s", diff)
	}
}
