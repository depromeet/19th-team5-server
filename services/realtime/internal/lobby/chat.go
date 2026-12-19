package lobby

import (
	"context"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"
)

// ErrInvalidChatText reports that core rejected a world chat message because
// its text violated length or character rules.
var ErrInvalidChatText = errors.New("invalid chat text")

// ErrProfanity reports that core rejected a world chat message because it
// matched the profanity dictionary.
var ErrProfanity = errors.New("chat message contains profanity")

// ErrReplyTargetNotFound reports that the message being replied to does not
// exist or has expired.
var ErrReplyTargetNotFound = errors.New("chat reply target not found")

// ChatMessageInput is the payload sent to [ChatStore.CreateChatMessage].
type ChatMessageInput struct {
	MemberID             string
	Text                 string
	ReplyTargetMessageID string
}

// ChatMessage is a persisted world chat message broadcast to all lobby members.
type ChatMessage struct {
	MessageID      string
	SenderNickname string
	Text           string
	CreateTime     time.Time
	ReplyTarget    *ChatReply
}

// ChatReply is the snapshot of the original message quoted by a reply (LOB-07).
type ChatReply struct {
	MessageID      string
	SenderNickname string
	Text           string
}

// ChatStore validates and persists world chat messages. It returns an error
// wrapping [ErrInvalidChatText], [ErrProfanity], [ErrReplyTargetNotFound], or
// [ErrForbidden] for domain rejections. Connections send chat messages
// concurrently, so implementations must be safe for simultaneous use by
// multiple goroutines.
type ChatStore interface {
	CreateChatMessage(ctx context.Context, in ChatMessageInput) (ChatMessage, error)
}

const (
	defaultChatTimeout = 5 * time.Second
	// maxChatCodePoints matches core's VisibleText limit (200 chars * 10 code
	// points per char) so valid 200-grapheme emoji sequences are never rejected
	// early while oversized inputs are blocked before calling core.
	maxChatCodePoints = 2000
	// chatTimeLayout is RFC 3339 in UTC with exactly three fractional digits,
	// matching ECMAScript Date.parse and interview.* timestamps.
	chatTimeLayout = "2006-01-02T15:04:05.000Z07:00"
)

const (
	typeChatSend    = "chat.send"
	typeChatMessage = "chat.message"
	typeChatError   = "chat.error"
)

const (
	errorReasonResourceExhausted  = "RESOURCE_EXHAUSTED"
	errorReasonProfanityDetected  = "PROFANITY_DETECTED"
	errorReasonFailedPrecondition = "FAILED_PRECONDITION"
	errorReasonUnavailable        = "UNAVAILABLE"
)

const (
	causeMissingField        = "missing-field"
	causeInvalidFieldValue   = "invalid-field-value"
	causeRateLimited         = "rate-limited"
	causeProfanity           = "profanity"
	causeReplyTargetNotFound = "reply-target-not-found"
	causeCoreUnavailable     = "core-unavailable"
)

var chatErrorMessages = map[string]string{
	causeUnknownType:         "the message type is unknown; fix the message and send it again",
	causeWrongFieldType:      "a field has the wrong type; fix the message and send it again",
	causeMissingField:        "a required field is missing; fix the message and send it again",
	causeInvalidFieldValue:   "a field has an invalid value; fix the message and send it again",
	causeRateLimited:         "chat messages are limited to one per second; wait a moment and send it again",
	causeProfanity:           "the message contains prohibited words; revise it and send it again",
	causeReplyTargetNotFound: "the replied-to message was not found; send a message without replying to it",
	causeCoreUnavailable:     "the chat message could not be saved; send it again",
}

type chatSendPayload struct {
	Text                 string `json:"text"`
	ReplyTargetMessageID string `json:"replyTargetMessageId"`
}

type chatReplyPayload struct {
	MessageID      string `json:"messageId"`
	SenderNickname string `json:"senderNickname"`
	Text           string `json:"text"`
}

type chatMessagePayload struct {
	MessageID      string            `json:"messageId"`
	SenderNickname string            `json:"senderNickname"`
	Text           string            `json:"text"`
	CreateTime     string            `json:"createTime"`
	ReplyTarget    *chatReplyPayload `json:"replyTarget,omitzero"`
}

type chatError struct {
	reason string
	cause  string
	field  string
}

func (e *chatError) payload() errorPayload {
	metadata := map[string]string{"cause": e.cause}
	if e.field != "" {
		metadata["field"] = e.field
	}
	return errorPayload{
		Reason:   e.reason,
		Message:  chatErrorMessages[e.cause],
		Metadata: metadata,
	}
}

func parseChatSend(payload jsontext.Value) (text, replyTargetID string, err *chatError) {
	var p chatSendPayload
	if payload.Kind() != jsontext.KindInvalid {
		if unmarshalErr := json.Unmarshal(payload, &p); unmarshalErr != nil {
			field := "/payload"
			if semantic, ok := errors.AsType[*json.SemanticError](unmarshalErr); ok {
				field += string(semantic.JSONPointer)
			}
			return "", "", &chatError{reason: errorReasonInvalidMessage, cause: causeWrongFieldType, field: field}
		}
	}
	if p.Text == "" {
		return "", "", &chatError{reason: errorReasonInvalidMessage, cause: causeMissingField, field: "/payload/text"}
	}
	if strings.TrimSpace(p.Text) == "" || strings.ContainsFunc(p.Text, unicode.IsControl) || utf8.RuneCountInString(p.Text) > maxChatCodePoints {
		return "", "", &chatError{reason: errorReasonInvalidMessage, cause: causeInvalidFieldValue, field: "/payload/text"}
	}
	if p.ReplyTargetMessageID != "" && !isPositiveIntID(p.ReplyTargetMessageID) {
		return "", "", &chatError{reason: errorReasonInvalidMessage, cause: causeInvalidFieldValue, field: "/payload/replyTargetMessageId"}
	}
	return p.Text, p.ReplyTargetMessageID, nil
}

// isPositiveIntID reports whether s matches ^[1-9][0-9]{0,18}$.
func isPositiveIntID(s string) bool {
	if len(s) == 0 || len(s) > 19 || s[0] < '1' || s[0] > '9' {
		return false
	}
	for i := 1; i < len(s); i++ {
		if s[i] < '0' || s[i] > '9' {
			return false
		}
	}
	return true
}

func chatMessageToPayload(m ChatMessage) chatMessagePayload {
	out := chatMessagePayload{
		MessageID:      m.MessageID,
		SenderNickname: m.SenderNickname,
		Text:           m.Text,
		CreateTime:     m.CreateTime.UTC().Format(chatTimeLayout),
	}
	if m.ReplyTarget != nil {
		out.ReplyTarget = &chatReplyPayload{
			MessageID:      m.ReplyTarget.MessageID,
			SenderNickname: m.ReplyTarget.SenderNickname,
			Text:           m.ReplyTarget.Text,
		}
	}
	return out
}

func (h *hub) handleChatMessage(ctx context.Context, sess *session, typ string, payload jsontext.Value) {
	if typ != typeChatSend {
		sess.conn.send(marshalServerMessage(typeChatError, (&chatError{
			reason: errorReasonInvalidMessage,
			cause:  causeUnknownType,
			field:  "/type",
		}).payload()))
		return
	}
	text, replyTargetID, chatErr := parseChatSend(payload)
	if chatErr != nil {
		sess.conn.send(marshalServerMessage(typeChatError, chatErr.payload()))
		return
	}

	h.mu.Lock()
	if h.closed || h.byMember[sess.member.MemberID] != sess {
		h.mu.Unlock()
		return
	}
	if !sess.chatLimiter.Allow() {
		h.mu.Unlock()
		sess.conn.send(marshalServerMessage(typeChatError, (&chatError{
			reason: errorReasonResourceExhausted,
			cause:  causeRateLimited,
		}).payload()))
		return
	}
	// Detach from connCtx so an already-sent message still finishes and
	// broadcasts even if the sender disconnects or is replaced mid-flight;
	// hub shutdown cancels it explicitly via chatCancels.
	callCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), defaultChatTimeout)
	h.chatCancels[&cancel] = struct{}{}
	h.chatWg.Add(1)
	h.mu.Unlock()

	// The goroutine exits when CreateChatMessage returns, bounded by
	// defaultChatTimeout or hub cancellation during Shutdown.
	go func() {
		defer h.chatWg.Done()
		msg, err := h.chatStore.CreateChatMessage(callCtx, ChatMessageInput{
			MemberID:             sess.member.MemberID,
			Text:                 text,
			ReplyTargetMessageID: replyTargetID,
		})
		h.finishChat(ctx, sess, &cancel, msg, err)
	}()
}

func (h *hub) finishChat(ctx context.Context, sess *session, cancel *context.CancelFunc, msg ChatMessage, err error) {
	h.mu.Lock()
	delete(h.chatCancels, cancel)
	(*cancel)()
	if h.closed {
		h.mu.Unlock()
		return
	}
	if err == nil {
		out := marshalServerMessage(typeChatMessage, chatMessageToPayload(msg))
		for _, s := range h.byMember {
			s.conn.send(out)
		}
		h.mu.Unlock()
		return
	}
	active := h.byMember[sess.member.MemberID] == sess
	if errors.Is(err, ErrForbidden) {
		if active {
			h.leaveLocked(ctx, sess)
			sess.conn.close(closeForbidden, "FORBIDDEN")
		}
		h.mu.Unlock()
		return
	}
	h.mu.Unlock()

	if !active {
		return
	}
	var chatErr *chatError
	switch {
	case errors.Is(err, ErrInvalidChatText):
		chatErr = &chatError{reason: errorReasonInvalidMessage, cause: causeInvalidFieldValue, field: "/payload/text"}
	case errors.Is(err, ErrProfanity):
		chatErr = &chatError{reason: errorReasonProfanityDetected, cause: causeProfanity}
	case errors.Is(err, ErrReplyTargetNotFound):
		chatErr = &chatError{reason: errorReasonFailedPrecondition, cause: causeReplyTargetNotFound}
	default:
		h.logger.WarnContext(ctx, "create lobby chat message failed", "memberId", sess.member.MemberID, "err", err)
		chatErr = &chatError{reason: errorReasonUnavailable, cause: causeCoreUnavailable}
	}
	sess.conn.send(marshalServerMessage(typeChatError, chatErr.payload()))
}
