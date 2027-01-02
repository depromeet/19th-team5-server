package lobby

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"strings"
	"sync"
	"testing"
	"testing/synctest"
	"time"

	"github.com/google/go-cmp/cmp"
)

type fakeChatStore struct {
	fn func(ctx context.Context, in ChatMessageInput) (ChatMessage, error)
}

func (s fakeChatStore) CreateChatMessage(ctx context.Context, in ChatMessageInput) (ChatMessage, error) {
	return s.fn(ctx, in)
}

func TestChatRoutingAndValidationErrors(t *testing.T) {
	var called int
	store := fakeChatStore{fn: func(_ context.Context, _ ChatMessageInput) (ChatMessage, error) {
		called++
		return ChatMessage{}, nil
	}}
	h := newHub(nil, store, time.Second, slog.New(slog.DiscardHandler))
	defer h.shutdown()

	c := &testConn{}
	s := h.join(t.Context(), Member{MemberID: "1", Nickname: "u1", Avatar: "1"}, c)
	c.popAll(t)

	tooLong := strings.Repeat("가", maxChatCodePoints+1)
	tests := []struct {
		name      string
		input     string
		wantCause string
		wantField string
	}{
		{
			name:      "unknown_chat_type",
			input:     `{"type":"chat.delete","payload":{"messageId":"1"}}`,
			wantCause: "unknown-type",
			wantField: "/type",
		},
		{
			name:      "wrong_field_type",
			input:     `{"type":"chat.send","payload":{"text":123}}`,
			wantCause: "wrong-field-type",
			wantField: "/payload/text",
		},
		{
			name:      "missing_payload",
			input:     `{"type":"chat.send"}`,
			wantCause: "missing-field",
			wantField: "/payload/text",
		},
		{
			name:      "blank_text",
			input:     `{"type":"chat.send","payload":{"text":"   "}}`,
			wantCause: "invalid-field-value",
			wantField: "/payload/text",
		},
		{
			name:      "newline_control_char",
			input:     `{"type":"chat.send","payload":{"text":"hello\nworld"}}`,
			wantCause: "invalid-field-value",
			wantField: "/payload/text",
		},
		{
			name:      "exceeds_code_point_limit",
			input:     fmt.Sprintf(`{"type":"chat.send","payload":{"text":%q}}`, tooLong),
			wantCause: "invalid-field-value",
			wantField: "/payload/text",
		},
		{
			name:      "reply_target_leading_zero",
			input:     `{"type":"chat.send","payload":{"text":"hi","replyTargetMessageId":"01"}}`,
			wantCause: "invalid-field-value",
			wantField: "/payload/replyTargetMessageId",
		},
		{
			name:      "reply_target_non_digit",
			input:     `{"type":"chat.send","payload":{"text":"hi","replyTargetMessageId":"12a"}}`,
			wantCause: "invalid-field-value",
			wantField: "/payload/replyTargetMessageId",
		},
		{
			name:      "reply_target_too_long",
			input:     `{"type":"chat.send","payload":{"text":"hi","replyTargetMessageId":"12345678901234567890"}}`,
			wantCause: "invalid-field-value",
			wantField: "/payload/replyTargetMessageId",
		},
	}

	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			h.handleMessage(t.Context(), s, []byte(tc.input))
			msgs := c.popAll(t)
			if len(msgs) != 1 || msgs[0]["type"] != "chat.error" {
				t.Fatalf("handleMessage(%s) messages = %v, want 1 chat.error", tc.input, msgs)
			}
			payload := msgs[0]["payload"].(map[string]any)
			if payload["reason"] != "INVALID_MESSAGE" {
				t.Errorf("handleMessage(%s) reason = %v, want INVALID_MESSAGE", tc.input, payload["reason"])
			}
			wantMeta := map[string]any{"cause": tc.wantCause, "field": tc.wantField}
			if diff := cmp.Diff(wantMeta, payload["metadata"]); diff != "" {
				t.Errorf("handleMessage(%s) metadata mismatch (-want +got):\n%s", tc.input, diff)
			}
		})
	}
	if called != 0 {
		t.Errorf("handleMessage() of invalid chat messages: CreateChatMessage calls = %d, want 0", called)
	}
}

func TestChatBroadcastAcrossChannelsAndReply(t *testing.T) {
	createdAt := time.Date(2026, 12, 20, 12, 34, 56, 789_000_000, time.UTC)
	// Each save finishes before the next one starts.
	var gotInputs []ChatMessageInput
	store := fakeChatStore{fn: func(_ context.Context, in ChatMessageInput) (ChatMessage, error) {
		gotInputs = append(gotInputs, in)
		msg := ChatMessage{
			MessageID:      fmt.Sprintf("%d", 100+len(gotInputs)),
			SenderNickname: "보낸이",
			SenderAvatar:   "2",
			Text:           in.Text,
			CreateTime:     createdAt,
		}
		if in.ReplyTargetMessageID != "" {
			msg.ReplyTarget = &ChatReply{
				MessageID:      in.ReplyTargetMessageID,
				SenderNickname: "원본닉",
				Text:           "원본글",
			}
		}
		return msg, nil
	}}
	h := newHub(nil, store, time.Second, slog.New(slog.DiscardHandler))
	defer h.shutdown()
	ctx := t.Context()

	// 11 members fill channel 1 (10) and spill into channel 2 (1).
	conns := make([]*testConn, 11)
	sessions := make([]*session, 11)
	for i := range 11 {
		conns[i] = &testConn{}
		sessions[i] = h.join(ctx, Member{
			MemberID: fmt.Sprintf("%d", i+1),
			Nickname: fmt.Sprintf("u%d", i+1),
			Avatar:   "1",
		}, conns[i])
	}
	for _, c := range conns {
		c.popAll(t)
	}

	// Plain message (with unknown extra field ignored) from channel 1 member.
	h.handleMessage(ctx, sessions[0], []byte(`{"type":"chat.send","payload":{"text":"안녕하세요!","extra":true}}`))
	h.chatWG.Wait()

	wantPlain := map[string]any{
		"type": "chat.message",
		"payload": map[string]any{
			"messageId":      "101",
			"senderNickname": "보낸이",
			"senderAvatar":   "2",
			"text":           "안녕하세요!",
			"createTime":     "2026-12-20T12:34:56.789Z",
			"mine":           false,
		},
	}
	for i, c := range conns {
		// Only the sender (member 1) receives mine: true.
		wantPlain["payload"].(map[string]any)["mine"] = i == 0
		msgs := c.popAll(t)
		if len(msgs) != 1 {
			t.Fatalf("handleMessage(chat.send): member %d got %d messages, want 1", i+1, len(msgs))
		}
		if diff := cmp.Diff(wantPlain, msgs[0]); diff != "" {
			t.Errorf("handleMessage(chat.send): member %d chat.message mismatch (-want +got):\n%s", i+1, diff)
		}
	}

	// Reply message from channel 2 member reaches channel 1 and channel 2.
	h.handleMessage(ctx, sessions[10], []byte(`{"type":"chat.send","payload":{"text":"답장입니다","replyTargetMessageId":"101"}}`))
	h.chatWG.Wait()

	wantReply := map[string]any{
		"type": "chat.message",
		"payload": map[string]any{
			"messageId":      "102",
			"senderNickname": "보낸이",
			"senderAvatar":   "2",
			"text":           "답장입니다",
			"createTime":     "2026-12-20T12:34:56.789Z",
			"mine":           false,
			"replyTarget": map[string]any{
				"messageId":      "101",
				"senderNickname": "원본닉",
				"text":           "원본글",
			},
		},
	}
	if msgs := conns[0].popAll(t); len(msgs) != 1 || cmp.Diff(wantReply, msgs[0]) != "" {
		t.Errorf("handleMessage(chat.send) reply: channel 1 member chat.message mismatch (-want +got):\n%s", cmp.Diff([]map[string]any{wantReply}, msgs))
	}
	wantReply["payload"].(map[string]any)["mine"] = true
	if msgs := conns[10].popAll(t); len(msgs) != 1 || cmp.Diff(wantReply, msgs[0]) != "" {
		t.Errorf("handleMessage(chat.send) reply: channel 2 member chat.message mismatch (-want +got):\n%s", cmp.Diff([]map[string]any{wantReply}, msgs))
	}

	wantInputs := []ChatMessageInput{
		{MemberID: "1", Text: "안녕하세요!"},
		{MemberID: "11", Text: "답장입니다", ReplyTargetMessageID: "101"},
	}
	if diff := cmp.Diff(wantInputs, gotInputs); diff != "" {
		t.Errorf("handleMessage(chat.send) CreateChatMessage inputs mismatch (-want +got):\n%s", diff)
	}
}

func TestChatRateLimitAndCarryOverOnReplace(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		var mu sync.Mutex
		var calls int
		store := fakeChatStore{fn: func(_ context.Context, in ChatMessageInput) (ChatMessage, error) {
			mu.Lock()
			calls++
			n := calls
			mu.Unlock()
			return ChatMessage{
				MessageID:      fmt.Sprintf("%d", n),
				SenderNickname: "u1",
				Text:           in.Text,
				CreateTime:     time.Now(),
			}, nil
		}}
		h := newHub(nil, store, time.Second, slog.New(slog.DiscardHandler))
		defer h.shutdown()
		ctx := t.Context()

		c1 := &testConn{}
		s1 := h.join(ctx, Member{MemberID: "1", Nickname: "u1", Avatar: "1"}, c1)
		c1.popAll(t)

		// First message succeeds.
		h.handleMessage(ctx, s1, []byte(`{"type":"chat.send","payload":{"text":"first"}}`))
		h.chatWG.Wait()
		if msgs := c1.popAll(t); len(msgs) != 1 || msgs[0]["type"] != "chat.message" {
			t.Fatalf("handleMessage(first chat.send) messages = %v, want 1 chat.message", msgs)
		}

		// Immediate second message is rate-limited without calling store.
		h.handleMessage(ctx, s1, []byte(`{"type":"chat.send","payload":{"text":"second"}}`))
		msgs := c1.popAll(t)
		if len(msgs) != 1 || msgs[0]["type"] != "chat.error" {
			t.Fatalf("handleMessage(second chat.send) messages = %v, want 1 chat.error", msgs)
		}
		payload := msgs[0]["payload"].(map[string]any)
		if payload["reason"] != "RESOURCE_EXHAUSTED" {
			t.Errorf("handleMessage(second chat.send) reason = %v, want RESOURCE_EXHAUSTED", payload["reason"])
		}
		if diff := cmp.Diff(map[string]any{"cause": "rate-limited"}, payload["metadata"]); diff != "" {
			t.Errorf("handleMessage(second chat.send) metadata mismatch (-want +got):\n%s", diff)
		}

		// Replacing the session in place carries over the limiter so rapid reconnect cannot bypass it.
		c2 := &testConn{}
		s2 := h.join(ctx, Member{MemberID: "1", Nickname: "u1", Avatar: "1"}, c2)
		c2.popAll(t)
		h.handleMessage(ctx, s2, []byte(`{"type":"chat.send","payload":{"text":"after-replace"}}`))
		if msgs := c2.popAll(t); len(msgs) != 1 || msgs[0]["type"] != "chat.error" {
			t.Fatalf("handleMessage(chat.send) right after replace: messages = %v, want 1 chat.error", msgs)
		}

		// After 1 second, sending succeeds again.
		time.Sleep(time.Second)
		h.handleMessage(ctx, s2, []byte(`{"type":"chat.send","payload":{"text":"third"}}`))
		h.chatWG.Wait()
		if msgs := c2.popAll(t); len(msgs) != 1 || msgs[0]["type"] != "chat.message" {
			t.Fatalf("handleMessage(chat.send) after 1s: messages = %v, want 1 chat.message", msgs)
		}

		mu.Lock()
		gotCalls := calls
		mu.Unlock()
		if gotCalls != 2 {
			t.Errorf("handleMessage(chat.send) 4 times: CreateChatMessage calls = %d, want 2", gotCalls)
		}
	})
}

func TestChatStoreErrorMapping(t *testing.T) {
	tests := []struct {
		name       string
		storeErr   error
		wantReason string
		wantMeta   map[string]any
	}{
		{
			name:       "invalid_text",
			storeErr:   fmt.Errorf("%w: too many graphemes", ErrInvalidChatText),
			wantReason: "INVALID_MESSAGE",
			wantMeta:   map[string]any{"cause": "invalid-field-value", "field": "/payload/text"},
		},
		{
			name:       "reply_target_not_found",
			storeErr:   fmt.Errorf("%w: missing", ErrReplyTargetNotFound),
			wantReason: "FAILED_PRECONDITION",
			wantMeta:   map[string]any{"cause": "reply-target-not-found"},
		},
		{
			name:       "core_unavailable",
			storeErr:   errors.New("connection refused"),
			wantReason: "UNAVAILABLE",
			wantMeta:   map[string]any{"cause": "core-unavailable"},
		},
	}

	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			store := fakeChatStore{fn: func(_ context.Context, _ ChatMessageInput) (ChatMessage, error) {
				return ChatMessage{}, tc.storeErr
			}}
			h := newHub(nil, store, time.Second, slog.New(slog.DiscardHandler))
			defer h.shutdown()

			c := &testConn{}
			s := h.join(t.Context(), Member{MemberID: "1", Nickname: "u1", Avatar: "1"}, c)
			c.popAll(t)

			h.handleMessage(t.Context(), s, []byte(`{"type":"chat.send","payload":{"text":"hello"}}`))
			h.chatWG.Wait()

			msgs := c.popAll(t)
			if len(msgs) != 1 || msgs[0]["type"] != "chat.error" {
				t.Fatalf("handleMessage(%v) messages = %v, want 1 chat.error", tc.storeErr, msgs)
			}
			payload := msgs[0]["payload"].(map[string]any)
			if payload["reason"] != tc.wantReason {
				t.Errorf("handleMessage(%v) reason = %v, want %s", tc.storeErr, payload["reason"], tc.wantReason)
			}
			if diff := cmp.Diff(tc.wantMeta, payload["metadata"]); diff != "" {
				t.Errorf("handleMessage(%v) metadata mismatch (-want +got):\n%s", tc.storeErr, diff)
			}
		})
	}
}

func TestChatForbiddenClosesWith4003AndRemovesFromChannel(t *testing.T) {
	var createdSpace *fakeSpaceRoom
	store := fakeChatStore{fn: func(_ context.Context, _ ChatMessageInput) (ChatMessage, error) {
		return ChatMessage{}, fmt.Errorf("%w: withdrawn", ErrForbidden)
	}}
	h := newHub(func(send func(ctx context.Context, participantID string, msg []byte)) SpaceRoom {
		createdSpace = &fakeSpaceRoom{send: send}
		return createdSpace
	}, store, time.Second, slog.New(slog.DiscardHandler))
	defer h.shutdown()
	ctx := t.Context()

	c1 := &testConn{}
	s1 := h.join(ctx, Member{MemberID: "1", Nickname: "u1", Avatar: "1"}, c1)
	c2 := &testConn{}
	h.join(ctx, Member{MemberID: "2", Nickname: "u2", Avatar: "2"}, c2)
	c1.popAll(t)
	c2.popAll(t)

	h.handleMessage(ctx, s1, []byte(`{"type":"chat.send","payload":{"text":"bye"}}`))
	h.chatWG.Wait()

	if !c1.closed || c1.closedCode != 4003 || c1.closeReason != "FORBIDDEN" {
		t.Errorf("handleMessage(chat.send) of a withdrawn member: conn close = (%v, %d, %q), want (true, 4003, FORBIDDEN)", c1.closed, c1.closedCode, c1.closeReason)
	}
	if len(createdSpace.left) != 1 || createdSpace.left[0] != "p1" {
		t.Errorf("handleMessage(chat.send) of a withdrawn member: space.Leave calls = %v, want [p1]", createdSpace.left)
	}
	msgs := c2.popAll(t)
	if len(msgs) != 1 || msgs[0]["type"] != "lobby.participants" {
		t.Fatalf("handleMessage(chat.send) of a withdrawn member: peer messages = %v, want 1 lobby.participants", msgs)
	}
	parts := msgs[0]["payload"].(map[string]any)["participants"].([]any)
	if len(parts) != 1 {
		t.Errorf("handleMessage(chat.send) of a withdrawn member: remaining participants = %d, want 1", len(parts))
	}
}

func TestChatSenderReplacedMidFlightReceivesMine(t *testing.T) {
	started := make(chan struct{})
	release := make(chan struct{})
	store := fakeChatStore{fn: func(_ context.Context, in ChatMessageInput) (ChatMessage, error) {
		close(started)
		<-release
		return ChatMessage{MessageID: "10", SenderNickname: "u1", Text: in.Text}, nil
	}}
	h := newHub(nil, store, time.Second, slog.New(slog.DiscardHandler))
	defer h.shutdown()

	s1 := h.join(t.Context(), Member{MemberID: "1", Nickname: "u1", Avatar: "1"}, &testConn{})
	h.handleMessage(t.Context(), s1, []byte(`{"type":"chat.send","payload":{"text":"hi"}}`))
	<-started

	// The same member reconnects while the message is still being saved.
	replacement := &testConn{}
	h.join(t.Context(), Member{MemberID: "1", Nickname: "u1", Avatar: "1"}, replacement)
	replacement.popAll(t)

	close(release)
	h.chatWG.Wait()

	msgs := replacement.popAll(t)
	if len(msgs) != 1 || msgs[0]["type"] != "chat.message" {
		t.Fatalf("handleMessage(chat.send) after reconnect: messages = %v, want 1 chat.message", msgs)
	}
	if got := msgs[0]["payload"].(map[string]any)["mine"]; got != true {
		t.Errorf("handleMessage(chat.send) after reconnect: mine = %v, want true", got)
	}
}

func TestChatSenderDisconnectsMidFlight(t *testing.T) {
	t.Run("success_still_broadcasts_and_context_not_canceled", func(t *testing.T) {
		started := make(chan struct{})
		release := make(chan struct{})
		var ctxErr error
		store := fakeChatStore{fn: func(ctx context.Context, in ChatMessageInput) (ChatMessage, error) {
			close(started)
			<-release
			ctxErr = ctx.Err()
			return ChatMessage{
				MessageID:      "10",
				SenderNickname: "u1",
				Text:           in.Text,
				CreateTime:     time.Date(2026, 12, 20, 12, 0, 0, 0, time.UTC),
			}, nil
		}}
		h := newHub(nil, store, time.Second, slog.New(slog.DiscardHandler))
		defer h.shutdown()

		senderCtx, senderCancel := context.WithCancel(t.Context())
		c1 := &testConn{}
		s1 := h.join(senderCtx, Member{MemberID: "1", Nickname: "u1", Avatar: "1"}, c1)
		c2 := &testConn{}
		h.join(t.Context(), Member{MemberID: "2", Nickname: "u2", Avatar: "2"}, c2)
		c1.popAll(t)
		c2.popAll(t)

		h.handleMessage(senderCtx, s1, []byte(`{"type":"chat.send","payload":{"text":"last words"}}`))
		<-started

		// Sender disconnects and its connCtx is canceled mid-flight.
		senderCancel()
		h.leave(t.Context(), s1)
		c2.popAll(t) // discard lobby.participants from leave

		close(release)
		h.chatWG.Wait()

		if ctxErr != nil {
			t.Errorf("handleMessage(chat.send): CreateChatMessage ctx.Err() = %v, want nil after sender disconnect", ctxErr)
		}
		msgs := c2.popAll(t)
		if len(msgs) != 1 || msgs[0]["type"] != "chat.message" {
			t.Errorf("handleMessage(chat.send) after the sender left: peer messages = %v, want 1 chat.message", msgs)
		}
	})

	t.Run("error_ignored_after_sender_leaves", func(t *testing.T) {
		started := make(chan struct{})
		release := make(chan struct{})
		store := fakeChatStore{fn: func(_ context.Context, _ ChatMessageInput) (ChatMessage, error) {
			close(started)
			<-release
			return ChatMessage{}, ErrInvalidChatText
		}}
		h := newHub(nil, store, time.Second, slog.New(slog.DiscardHandler))
		defer h.shutdown()

		c1 := &testConn{}
		s1 := h.join(t.Context(), Member{MemberID: "1", Nickname: "u1", Avatar: "1"}, c1)
		c1.popAll(t)

		h.handleMessage(t.Context(), s1, []byte(`{"type":"chat.send","payload":{"text":"bad"}}`))
		<-started
		h.leave(t.Context(), s1)

		// Also verify handleMessage for an inactive session is ignored.
		h.handleMessage(t.Context(), s1, []byte(`{"type":"chat.send","payload":{"text":"stale"}}`))

		close(release)
		h.chatWG.Wait()

		if msgs := c1.popAll(t); len(msgs) != 0 {
			t.Errorf("handleMessage(chat.send) after the sender left: sender messages = %v, want none", msgs)
		}
	})
}
