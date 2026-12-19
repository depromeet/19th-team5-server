//go:build e2e

package protocol_test

import (
	"context"
	"encoding/json/v2"
	"fmt"
	"net/http"
	"net/url"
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

	wsA := dialLobbyE2E(ctx, t, coreURL, realtimeURL, tokenA)
	defer func() {
		// Best-effort cleanup of test connection.
		_ = wsA.CloseNow()
	}()
	pidA := expectInitialLobbyMessages(ctx, t, wsA)

	wsB := dialLobbyE2E(ctx, t, coreURL, realtimeURL, tokenB)
	defer func() {
		// Best-effort cleanup of test connection.
		_ = wsB.CloseNow()
	}()
	_ = expectInitialLobbyMessages(ctx, t, wsB)

	// 3. Avatar move sync: A sends space.move and B receives space.moved.
	writeLobbyJSON(ctx, t, wsA, map[string]any{
		"type":    "space.move",
		"payload": map[string]any{"x": 1.5, "z": -2.5, "yawRad": 0.5, "pose": "STAND"},
	})
	moved := waitLobbyMessage(ctx, t, wsB, "space.moved")
	if got := moved.Payload["participantId"]; got != pidA {
		t.Errorf("space.moved participantId = %v, want %q", got, pidA)
	}

	// 4. World chat: A sends a plain message, both A and B receive chat.message.
	plainText := fmt.Sprintf("안녕 로비 %d", suffix)
	writeLobbyJSON(ctx, t, wsA, map[string]any{
		"type":    "chat.send",
		"payload": map[string]any{"text": plainText},
	})
	chatA := waitLobbyMessage(ctx, t, wsA, "chat.message")
	chatB := waitLobbyMessage(ctx, t, wsB, "chat.message")
	msgID1, _ := chatA.Payload["messageId"].(string)
	if msgID1 == "" {
		t.Fatalf("chat.message missing messageId: %v", chatA.Payload)
	}
	if chatB.Payload["messageId"] != msgID1 || chatB.Payload["text"] != plainText || chatB.Payload["senderNickname"] != "앨리스" {
		t.Errorf("B received chat.message = %v, want messageId=%q text=%q senderNickname=앨리스", chatB.Payload, msgID1, plainText)
	}

	// 5. World chat reply: B replies to A's message.
	replyText := fmt.Sprintf("반가워요 %d", suffix)
	writeLobbyJSON(ctx, t, wsB, map[string]any{
		"type":    "chat.send",
		"payload": map[string]any{"text": replyText, "replyTargetMessageId": msgID1},
	})
	replyOnA := waitLobbyMessage(ctx, t, wsA, "chat.message")
	replyOnB := waitLobbyMessage(ctx, t, wsB, "chat.message")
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
	item1 := findHistoryItem(t, history, msgID1)
	item2 := findHistoryItem(t, history, msgID2)
	if item1.SenderNickname != "앨리스" || item1.Text != plainText || item1.ReplyTarget != nil {
		t.Errorf("history item1 = %+v, want senderNickname=앨리스 text=%q replyTarget=nil", item1, plainText)
	}
	if item2.SenderNickname != "밥" || item2.Text != replyText || item2.ReplyTarget == nil || item2.ReplyTarget.MessageID != msgID1 {
		t.Errorf("history item2 = %+v, want senderNickname=밥 text=%q replyTarget.messageId=%q", item2, replyText, msgID1)
	}

	// 7. Withdraw A: B's history shows "탈퇴한 사용자" for A's message and replyTarget.
	doJSON(ctx, t, http.MethodDelete, coreURL+"/api/v1/members/me", tokenA, nil, nil)
	afterWithdraw := fetchChatHistory(ctx, t, coreURL, tokenB)
	anon1 := findHistoryItem(t, afterWithdraw, msgID1)
	anon2 := findHistoryItem(t, afterWithdraw, msgID2)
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
	SentAt         string            `json:"sentAt"`
	ReplyTarget    *chatHistoryReply `json:"replyTarget"`
}

type chatHistoryReply struct {
	MessageID      string `json:"messageId"`
	SenderNickname string `json:"senderNickname"`
	Text           string `json:"text"`
}

func signupMember(ctx context.Context, t *testing.T, coreURL, email string) string {
	t.Helper()
	var tokens struct {
		AccessToken string `json:"accessToken"`
	}
	doJSON(ctx, t, http.MethodPost, coreURL+"/api/v1/auth/signup", "", map[string]any{
		"email":             email,
		"password":          "e2e-test-1234",
		"verificationToken": verifiedEmailToken(ctx, t, coreURL, email),
		"privacyConsent":    map[string]any{"agreed": true, "version": currentPrivacyVersion(ctx, t, coreURL)},
	}, &tokens)
	if tokens.AccessToken == "" {
		t.Fatalf("signup(%s) returned empty accessToken", email)
	}
	return tokens.AccessToken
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

func expectInitialLobbyMessages(ctx context.Context, t *testing.T, ws *websocket.Conn) string {
	t.Helper()
	wantTypes := []string{"lobby.joined", "lobby.participants", "space.state", "lobby.presence"}
	var pid string
	for _, wantType := range wantTypes {
		env := readLobbyEnv(ctx, t, ws)
		if env.Type != wantType {
			t.Fatalf("initial message type = %q, want %q (payload=%v)", env.Type, wantType, env.Payload)
		}
		if wantType == "lobby.joined" {
			pid, _ = env.Payload["participantId"].(string)
		}
	}
	if pid == "" {
		t.Fatal("lobby.joined returned empty participantId")
	}
	return pid
}

func readLobbyEnv(ctx context.Context, t *testing.T, ws *websocket.Conn) lobbyEnv {
	t.Helper()
	readCtx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	_, data, err := ws.Read(readCtx)
	if err != nil {
		t.Fatalf("ws.Read() error = %v", err)
	}
	var env lobbyEnv
	if err := json.Unmarshal(data, &env); err != nil {
		t.Fatalf("json.Unmarshal(%q) error = %v", string(data), err)
	}
	return env
}

func waitLobbyMessage(ctx context.Context, t *testing.T, ws *websocket.Conn, wantType string) lobbyEnv {
	t.Helper()
	deadline, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	for {
		env := readLobbyEnv(deadline, t, ws)
		if env.Type == wantType {
			return env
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

func findHistoryItem(t *testing.T, items []chatHistoryItem, messageID string) chatHistoryItem {
	t.Helper()
	for _, it := range items {
		if it.MessageID == messageID {
			return it
		}
	}
	t.Fatalf("chat history missing messageId %q (got %d items)", messageID, len(items))
	return chatHistoryItem{}
}
