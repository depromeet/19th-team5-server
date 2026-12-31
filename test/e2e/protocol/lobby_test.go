//go:build e2e

package protocol_test

import (
	"context"
	"encoding/json/v2"
	"fmt"
	"net/http"
	"net/url"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/google/go-cmp/cmp"
)

type lobbyEnv struct {
	Type    string         `json:"type"`
	Payload map[string]any `json:"payload"`
}

func TestLobbyChannelSpaceChatAndWithdrawal(t *testing.T) {
	requireSignup(t)
	ctx := t.Context()
	coreURL := strings.TrimRight(envOrDefault("E2E_CORE_URL", "http://localhost:8080"), "/")
	realtimeURL := strings.TrimRight(envOrDefault("E2E_REALTIME_URL", "ws://localhost:8081"), "/")
	waitRealtimeReady(ctx, t, realtimeURL)

	suffix := time.Now().UnixNano()
	tokenA := signupMember(ctx, t, coreURL, fmt.Sprintf("lobby-a-%d@example.com", suffix))
	tokenB := signupMember(ctx, t, coreURL, fmt.Sprintf("lobby-b-%d@example.com", suffix))

	// 1. Pre-onboarding member B is rejected with 4003 FORBIDDEN on /ws/lobby.
	wsPre := dialLobbyE2E(ctx, t, coreURL, realtimeURL, tokenB)
	_, _, err := wsPre.Read(ctx)
	if got := websocket.CloseStatus(err); got != 4003 {
		t.Fatalf("pre-onboarding /ws/lobby close status = %d (err=%v), want 4003", got, err)
	}

	// 2. Complete onboarding for A and B, then connect both to /ws/lobby.
	onboardMember(ctx, t, coreURL, tokenA, "앨리스", 1, "Y1_TO_3")
	onboardMember(ctx, t, coreURL, tokenB, "밥", 2, "")

	wantInitialTypes := []string{"lobby.joined", "lobby.participants", "space.state", "lobby.presence"}
	wsA := dialLobbyE2E(ctx, t, coreURL, realtimeURL, tokenA)
	defer func() {
		// Best-effort cleanup of test connection.
		_ = wsA.CloseNow()
	}()
	typesA, pidA, err := readInitialLobbyMessages(ctx, wsA)
	if err != nil {
		t.Fatalf("readInitialLobbyMessages(A) error = %v", err)
	}
	if diff := cmp.Diff(wantInitialTypes, typesA); diff != "" {
		t.Fatalf("A initial message types mismatch (-want +got):\n%s", diff)
	}
	if pidA == "" {
		t.Fatal("A lobby.joined participantId is empty")
	}

	wsB := dialLobbyE2E(ctx, t, coreURL, realtimeURL, tokenB)
	defer func() {
		// Best-effort cleanup of test connection.
		_ = wsB.CloseNow()
	}()
	typesB, pidB, err := readInitialLobbyMessages(ctx, wsB)
	if err != nil {
		t.Fatalf("readInitialLobbyMessages(B) error = %v", err)
	}
	if diff := cmp.Diff(wantInitialTypes, typesB); diff != "" {
		t.Fatalf("B initial message types mismatch (-want +got):\n%s", diff)
	}
	if pidB == "" {
		t.Fatal("B lobby.joined participantId is empty")
	}

	// 3. Avatar move sync: A sends space.move and B receives space.moved.
	writeLobbyJSON(ctx, t, wsA, map[string]any{
		"type":    "space.move",
		"payload": map[string]any{"x": 1.5, "z": -2.5, "yawRad": 0.5, "pose": "STAND"},
	})
	moved, err := waitLobbyMessage(ctx, wsB, "space.moved")
	if err != nil {
		t.Fatalf("B waitLobbyMessage() error = %v", err)
	}
	if got := moved.Payload["participantId"]; got != pidA {
		t.Errorf("space.moved participantId = %v, want %q", got, pidA)
	}

	// 4. World chat: A sends a plain message, both A and B receive chat.message.
	plainText := fmt.Sprintf("안녕 로비 %d", suffix)
	writeLobbyJSON(ctx, t, wsA, map[string]any{
		"type":    "chat.send",
		"payload": map[string]any{"text": plainText},
	})
	chatA, err := waitLobbyMessage(ctx, wsA, "chat.message")
	if err != nil {
		t.Fatalf("A waitLobbyMessage() error = %v", err)
	}
	chatB, err := waitLobbyMessage(ctx, wsB, "chat.message")
	if err != nil {
		t.Fatalf("B waitLobbyMessage() error = %v", err)
	}
	msgID1, _ := chatA.Payload["messageId"].(string)
	if msgID1 == "" {
		t.Fatalf("chat.message missing messageId: %v", chatA.Payload)
	}
	if chatB.Payload["messageId"] != msgID1 || chatB.Payload["text"] != plainText || chatB.Payload["senderNickname"] != "앨리스" || chatB.Payload["senderAvatar"] != "1" {
		t.Errorf("B received chat.message = %v, want messageId=%q text=%q senderNickname=앨리스 senderAvatar=1", chatB.Payload, msgID1, plainText)
	}

	// 5. World chat reply: B replies to A's message.
	replyText := fmt.Sprintf("반가워요 %d", suffix)
	writeLobbyJSON(ctx, t, wsB, map[string]any{
		"type":    "chat.send",
		"payload": map[string]any{"text": replyText, "replyTargetMessageId": msgID1},
	})
	replyOnA, err := waitLobbyMessage(ctx, wsA, "chat.message")
	if err != nil {
		t.Fatalf("A waitLobbyMessage() error = %v", err)
	}
	replyOnB, err := waitLobbyMessage(ctx, wsB, "chat.message")
	if err != nil {
		t.Fatalf("B waitLobbyMessage() error = %v", err)
	}
	msgID2, _ := replyOnB.Payload["messageId"].(string)
	wantReplyTarget := map[string]any{
		"messageId":      msgID1,
		"senderNickname": "앨리스",
		"text":           plainText,
	}
	if diff := cmp.Diff(wantReplyTarget, replyOnA.Payload["replyTarget"]); diff != "" {
		t.Errorf("A received replyTarget mismatch (-want +got):\n%s", diff)
	}

	// 6. REST recent chat history returns both messages in ascending time order.
	history := fetchChatHistory(ctx, t, coreURL, tokenA)
	i1, i2 := findHistoryItem(history, msgID1), findHistoryItem(history, msgID2)
	if i1 < 0 || i2 <= i1 {
		t.Fatalf("history has messages %q and %q at %d and %d, want both in ascending time order", msgID1, msgID2, i1, i2)
	}
	item1, item2 := history[i1], history[i2]
	if item1.SenderNickname != "앨리스" || item1.Text != plainText || item1.ReplyTarget != nil {
		t.Errorf("history item1 = %+v, want senderNickname=앨리스 text=%q replyTarget=nil", item1, plainText)
	}
	if item2.SenderNickname != "밥" || item2.Text != replyText || item2.ReplyTarget == nil || item2.ReplyTarget.MessageID != msgID1 {
		t.Errorf("history item2 = %+v, want senderNickname=밥 text=%q replyTarget.messageId=%q", item2, replyText, msgID1)
	}

	// 7. Withdraw A: B's history shows "탈퇴한 사용자" for A's message and replyTarget.
	doJSON(ctx, t, http.MethodDelete, coreURL+"/api/v1/members/me", tokenA, nil, nil)
	afterWithdraw := fetchChatHistory(ctx, t, coreURL, tokenB)
	j1, j2 := findHistoryItem(afterWithdraw, msgID1), findHistoryItem(afterWithdraw, msgID2)
	if j1 < 0 || j2 <= j1 {
		t.Fatalf("afterWithdraw has messages %q and %q at %d and %d, want both in ascending time order", msgID1, msgID2, j1, j2)
	}
	anon1, anon2 := afterWithdraw[j1], afterWithdraw[j2]
	if anon1.SenderNickname != "탈퇴한 사용자" {
		t.Errorf("withdrawn sender nickname = %q, want 탈퇴한 사용자", anon1.SenderNickname)
	}
	if anon2.ReplyTarget == nil || anon2.ReplyTarget.SenderNickname != "탈퇴한 사용자" {
		t.Errorf("withdrawn replyTarget = %+v, want senderNickname=탈퇴한 사용자", anon2.ReplyTarget)
	}

	// 8. Withdrawn A sending chat.send on existing WS is closed with 4003 FORBIDDEN.
	time.Sleep(time.Second)
	writeLobbyJSON(ctx, t, wsA, map[string]any{
		"type":    "chat.send",
		"payload": map[string]any{"text": "탈퇴 후 전송"},
	})
	closeDeadline, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	for {
		_, _, err := wsA.Read(closeDeadline)
		if err != nil {
			if got := websocket.CloseStatus(err); got != 4003 {
				t.Errorf("withdrawn chat.send close status = %d (err=%v), want 4003", got, err)
			}
			break
		}
	}
}

type chatHistoryResponse struct {
	Items []chatHistoryItem `json:"items"`
}

type chatHistoryItem struct {
	MessageID      string            `json:"messageId"`
	SenderNickname string            `json:"senderNickname"`
	Text           string            `json:"text"`
	ReplyTarget    *chatHistoryReply `json:"replyTarget"`
}

type chatHistoryReply struct {
	MessageID      string `json:"messageId"`
	SenderNickname string `json:"senderNickname"`
	Text           string `json:"text"`
}

func onboardMember(ctx context.Context, t *testing.T, coreURL, token, nickname string, avatarID int, careerLevel string) {
	t.Helper()
	body := map[string]any{
		"nickname": nickname,
		"avatarId": avatarID,
	}
	if careerLevel != "" {
		body["careerLevel"] = careerLevel
	}
	doJSON(ctx, t, http.MethodPost, coreURL+"/api/v1/members/me/onboarding", token, body, nil)
}

func dialLobbyE2E(ctx context.Context, t *testing.T, coreURL, realtimeURL, accessToken string) *websocket.Conn {
	t.Helper()
	var issued struct {
		Ticket string `json:"ticket"`
	}
	doJSON(ctx, t, http.MethodPost, coreURL+"/api/v1/auth/ws-ticket", accessToken, nil, &issued)
	if issued.Ticket == "" {
		t.Fatal("ws-ticket returned empty ticket")
	}
	//nolint:bodyclose // coder/websocket: "You never need to close resp.Body yourself."
	ws, _, err := websocket.Dial(ctx, realtimeURL+"/ws/lobby?ticket="+url.QueryEscape(issued.Ticket), nil)
	if err != nil {
		t.Fatalf("websocket.Dial(/ws/lobby) error = %v", err)
	}
	return ws
}

// readInitialLobbyMessages reads the messages sent right after entry, until
// lobby.presence, and returns their types and the assigned participant ID.
func readInitialLobbyMessages(ctx context.Context, ws *websocket.Conn) (types []string, pid string, err error) {
	for {
		env, err := readLobbyEnv(ctx, ws)
		if err != nil {
			return types, pid, err
		}
		types = append(types, env.Type)
		switch env.Type {
		case "lobby.joined":
			pid, _ = env.Payload["participantId"].(string)
		case "lobby.presence":
			return types, pid, nil
		}
	}
}

func readLobbyEnv(ctx context.Context, ws *websocket.Conn) (lobbyEnv, error) {
	readCtx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	_, data, err := ws.Read(readCtx)
	if err != nil {
		return lobbyEnv{}, err
	}
	var env lobbyEnv
	if err := json.Unmarshal(data, &env); err != nil {
		return lobbyEnv{}, fmt.Errorf("unmarshal %q: %w", data, err)
	}
	return env, nil
}

// waitLobbyMessage reads from ws until a message of type typ arrives.
func waitLobbyMessage(ctx context.Context, ws *websocket.Conn, typ string) (lobbyEnv, error) {
	deadline, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	for {
		env, err := readLobbyEnv(deadline, ws)
		if err != nil {
			return lobbyEnv{}, fmt.Errorf("wait for %s: %w", typ, err)
		}
		if env.Type == typ {
			return env, nil
		}
	}
}

func writeLobbyJSON(ctx context.Context, t *testing.T, ws *websocket.Conn, v any) {
	t.Helper()
	data, err := json.Marshal(v)
	if err != nil {
		t.Fatalf("json.Marshal() error = %v", err)
	}
	if err := ws.Write(ctx, websocket.MessageText, data); err != nil {
		t.Fatalf("ws.Write(%s) error = %v", string(data), err)
	}
}

func fetchChatHistory(ctx context.Context, t *testing.T, coreURL, token string) []chatHistoryItem {
	t.Helper()
	var resp chatHistoryResponse
	doJSON(ctx, t, http.MethodGet, coreURL+"/api/v1/lobby/chat-messages", token, nil, &resp)
	return resp.Items
}

// findHistoryItem returns the index of messageID in items, or -1.
func findHistoryItem(items []chatHistoryItem, messageID string) int {
	return slices.IndexFunc(items, func(it chatHistoryItem) bool { return it.MessageID == messageID })
}
