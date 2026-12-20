// Package lobby manages 3D lobby WebSocket sessions, 10-member channel
// assignment, presence counts, avatar space synchronization, and world chat.
package lobby

import (
	"cmp"
	"context"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"fmt"
	"log/slog"
	"slices"
	"strings"
	"sync"
	"time"

	"golang.org/x/time/rate"
)

// ErrForbidden reports that the member is not permitted to enter the lobby
// (incomplete onboarding, withdrawn, not found, or malformed ID).
var ErrForbidden = errors.New("lobby entry forbidden")

// Member is a member's public profile shown in the lobby (MEM-07).
type Member struct {
	MemberID         string
	Nickname         string
	Avatar           string
	CareerLevel      string
	IntervieweeCount int
	InterviewerCount int
}

// MemberStore loads a member's public profile for lobby entry. It returns an
// error wrapping [ErrForbidden] if the member cannot enter the lobby.
// Connections load profiles concurrently, so implementations must be safe for
// simultaneous use by multiple goroutines.
type MemberStore interface {
	Member(ctx context.Context, memberID string) (Member, error)
}

// SpaceRoom handles space.* avatar synchronization messages for one lobby
// channel. The lobby hub calls its methods under the hub lock, one at a time.
type SpaceRoom interface {
	// Join registers participantID and sends the current avatar snapshot without blocking.
	Join(ctx context.Context, participantID string)
	// Receive handles a serialized space.* message from participantID without blocking.
	Receive(ctx context.Context, participantID string, data []byte)
	// Leave removes participantID's avatar state.
	Leave(ctx context.Context, participantID string)
}

// SpaceRoomFactory creates a [SpaceRoom] for a new lobby channel. send
// delivers a serialized space.* message to participantID without blocking.
type SpaceRoomFactory func(send func(ctx context.Context, participantID string, msg []byte)) SpaceRoom

const channelCapacity = 10

const (
	closeNormal        = 1000
	closeGoingAway     = 1001
	closeTryAgainLater = 1013
	closeForbidden     = 4003
	closeReplaced      = 4009
)

const (
	typeLeave        = "lobby.leave"
	typeJoined       = "lobby.joined"
	typeParticipants = "lobby.participants"
	typePresence     = "lobby.presence"
	typeError        = "lobby.error"
)

const errorReasonInvalidMessage = "INVALID_MESSAGE"

const (
	causeInvalidJSON      = "invalid-json"
	causeDuplicateField   = "duplicate-field"
	causePayloadNotObject = "payload-not-object"
	causeUnknownType      = "unknown-type"
	causeWrongFieldType   = "wrong-field-type"
)

var errorProblems = map[string]string{
	causeInvalidJSON:      "the message is not valid JSON",
	causeDuplicateField:   "a JSON object contains a duplicate field name",
	causePayloadNotObject: "payload must be a JSON object",
	causeUnknownType:      "the message type is unknown",
	causeWrongFieldType:   "a field has the wrong type",
}

type clientEnvelope struct {
	Type    string         `json:"type"`
	Payload jsontext.Value `json:"payload"`
}

type serverEnvelope struct {
	Type    string `json:"type"`
	Payload any    `json:"payload"`
}

type joinedPayload struct {
	ParticipantID string `json:"participantId"`
}

type participantPayload struct {
	ParticipantID    string `json:"participantId"`
	Nickname         string `json:"nickname"`
	Avatar           string `json:"avatar"`
	CareerLevel      string `json:"careerLevel,omitzero"`
	IntervieweeCount int    `json:"intervieweeCount"`
	InterviewerCount int    `json:"interviewerCount"`
}

type participantsPayload struct {
	Participants []participantPayload `json:"participants"`
}

type presencePayload struct {
	OnlineCount int `json:"onlineCount"`
}

type errorPayload struct {
	Reason   string            `json:"reason"`
	Message  string            `json:"message"`
	Metadata map[string]string `json:"metadata"`
}

type parseError struct {
	cause string
	field string
}

func (e *parseError) payload() errorPayload {
	return errorPayload{
		Reason:   errorReasonInvalidMessage,
		Message:  errorProblems[e.cause] + "; fix the message and send it again",
		Metadata: map[string]string{"cause": e.cause, "field": e.field},
	}
}

func parseEnvelope(data []byte) (string, jsontext.Value, *parseError) {
	var env clientEnvelope
	if err := json.Unmarshal(data, &env); err != nil {
		return "", nil, unmarshalError(err)
	}
	switch env.Payload.Kind() {
	case jsontext.KindInvalid, jsontext.KindNull, jsontext.KindBeginObject:
	default:
		return "", nil, &parseError{cause: causePayloadNotObject, field: "/payload"}
	}
	return env.Type, env.Payload, nil
}

func unmarshalError(err error) *parseError {
	if semantic, ok := errors.AsType[*json.SemanticError](err); ok {
		return &parseError{cause: causeWrongFieldType, field: string(semantic.JSONPointer)}
	}
	if errors.Is(err, jsontext.ErrDuplicateName) {
		return &parseError{cause: causeDuplicateField}
	}
	return &parseError{cause: causeInvalidJSON}
}

func marshalServerMessage(typ string, payload any) []byte {
	// Every string in the payloads is valid UTF-8: JSON pointers come from a
	// client message already validated, and members come from core over
	// protobuf, which validates UTF-8. So json.Marshal cannot fail.
	data, _ := json.Marshal(serverEnvelope{Type: typ, Payload: payload}, json.Deterministic(true))
	return data
}

// conn is a client WebSocket connection seen by the hub. Its methods must not
// block because the hub calls them under its lock.
type conn interface {
	send(msg []byte)
	close(code int, reason string)
}

type session struct {
	member      Member
	conn        conn
	pid         string
	seq         uint64
	ch          *channel
	chatLimiter *rate.Limiter
}

type channel struct {
	id       uint64
	sessions map[string]*session // memberID -> session
	byPID    map[string]*session // participantID -> session
	space    SpaceRoom
}

type hub struct {
	mu                  sync.Mutex
	closed              bool
	nextParticipantSeq  uint64
	nextChannelID       uint64
	channels            map[uint64]*channel
	byMember            map[string]*session
	newSpaceRoom        SpaceRoomFactory
	chatStore           ChatStore
	logger              *slog.Logger
	presenceInterval    time.Duration
	presenceTimer       *time.Timer
	lastBroadcastOnline int
	chatCancels         map[*context.CancelFunc]struct{}
	chatWG              sync.WaitGroup
}

func newHub(newSpaceRoom SpaceRoomFactory, chatStore ChatStore, presenceInterval time.Duration, logger *slog.Logger) *hub {
	return &hub{
		channels:         make(map[uint64]*channel),
		byMember:         make(map[string]*session),
		newSpaceRoom:     newSpaceRoom,
		chatStore:        chatStore,
		logger:           logger,
		presenceInterval: presenceInterval,
		chatCancels:      make(map[*context.CancelFunc]struct{}),
	}
}

// join registers a newly authenticated connection in the lobby. If the same
// member is already connected, the existing connection is replaced in place
// within the same channel (4009 REPLACED) while preserving participantId.
func (h *hub) join(ctx context.Context, member Member, c conn) *session {
	h.mu.Lock()
	defer h.mu.Unlock()

	if existing, ok := h.byMember[member.MemberID]; ok {
		sess := &session{
			member:      member,
			conn:        c,
			pid:         existing.pid,
			seq:         existing.seq,
			ch:          existing.ch,
			chatLimiter: existing.chatLimiter,
		}
		h.byMember[member.MemberID] = sess
		existing.ch.sessions[member.MemberID] = sess
		existing.ch.byPID[sess.pid] = sess
		existing.conn.close(closeReplaced, "REPLACED")

		c.send(marshalServerMessage(typeJoined, joinedPayload{ParticipantID: sess.pid}))
		h.broadcastParticipantsLocked(sess.ch)
		if sess.ch.space != nil {
			sess.ch.space.Join(ctx, sess.pid)
		}
		c.send(marshalServerMessage(typePresence, presencePayload{OnlineCount: len(h.byMember)}))
		return sess
	}

	ch := h.pickChannelLocked()
	h.nextParticipantSeq++
	seq := h.nextParticipantSeq
	pid := fmt.Sprintf("p%d", seq)
	sess := &session{
		member:      member,
		conn:        c,
		pid:         pid,
		seq:         seq,
		ch:          ch,
		chatLimiter: rate.NewLimiter(rate.Every(time.Second), 1),
	}
	h.byMember[member.MemberID] = sess
	ch.sessions[member.MemberID] = sess
	ch.byPID[pid] = sess

	c.send(marshalServerMessage(typeJoined, joinedPayload{ParticipantID: pid}))
	h.broadcastParticipantsLocked(ch)
	if ch.space != nil {
		ch.space.Join(ctx, pid)
	}
	online := len(h.byMember)
	c.send(marshalServerMessage(typePresence, presencePayload{OnlineCount: online}))
	if online == 1 && h.presenceTimer == nil {
		h.lastBroadcastOnline = 1
	} else {
		h.schedulePresenceLocked()
	}
	return sess
}

// pickChannelLocked selects the non-full channel with the most participants
// (tie-broken by smallest channel ID), or creates a new channel if all are full.
func (h *hub) pickChannelLocked() *channel {
	var best *channel
	for _, ch := range h.channels {
		if len(ch.sessions) >= channelCapacity {
			continue
		}
		if best == nil || len(ch.sessions) > len(best.sessions) || (len(ch.sessions) == len(best.sessions) && ch.id < best.id) {
			best = ch
		}
	}
	if best != nil {
		return best
	}
	h.nextChannelID++
	ch := &channel{
		id:       h.nextChannelID,
		sessions: make(map[string]*session),
		byPID:    make(map[string]*session),
	}
	if h.newSpaceRoom != nil {
		ch.space = h.newSpaceRoom(func(_ context.Context, participantID string, msg []byte) {
			if target, ok := ch.byPID[participantID]; ok {
				target.conn.send(msg)
			}
		})
	}
	h.channels[ch.id] = ch
	return ch
}

// handleMessage parses and dispatches one client message for sess.
func (h *hub) handleMessage(ctx context.Context, sess *session, data []byte) {
	typ, payload, parseErr := parseEnvelope(data)
	if parseErr != nil {
		sess.conn.send(marshalServerMessage(typeError, parseErr.payload()))
		return
	}
	switch {
	case typ == typeLeave:
		h.leave(ctx, sess)
		sess.conn.close(closeNormal, "")
	case strings.HasPrefix(typ, "space.") && h.newSpaceRoom != nil:
		h.mu.Lock()
		if h.byMember[sess.member.MemberID] == sess {
			sess.ch.space.Receive(ctx, sess.pid, data)
		}
		h.mu.Unlock()
	case strings.HasPrefix(typ, "chat.") && h.chatStore != nil:
		h.handleChatMessage(ctx, sess, typ, payload)
	default:
		sess.conn.send(marshalServerMessage(typeError, (&parseError{cause: causeUnknownType, field: "/type"}).payload()))
	}
}

// leave immediately removes sess from its channel and the lobby. It is a no-op
// if sess has already left or was replaced by a newer connection.
func (h *hub) leave(ctx context.Context, sess *session) {
	h.mu.Lock()
	defer h.mu.Unlock()
	h.leaveLocked(ctx, sess)
}

func (h *hub) leaveLocked(ctx context.Context, sess *session) {
	if h.byMember[sess.member.MemberID] != sess {
		return
	}
	delete(h.byMember, sess.member.MemberID)
	ch := sess.ch
	delete(ch.sessions, sess.member.MemberID)
	delete(ch.byPID, sess.pid)
	if ch.space != nil {
		ch.space.Leave(ctx, sess.pid)
	}
	if len(ch.sessions) == 0 {
		delete(h.channels, ch.id)
	} else {
		h.broadcastParticipantsLocked(ch)
	}
	if len(h.byMember) == 0 {
		if h.presenceTimer != nil {
			h.presenceTimer.Stop()
			h.presenceTimer = nil
		}
		h.lastBroadcastOnline = 0
		return
	}
	h.schedulePresenceLocked()
}

func (h *hub) broadcastParticipantsLocked(ch *channel) {
	list := make([]*session, 0, len(ch.sessions))
	for _, s := range ch.sessions {
		list = append(list, s)
	}
	slices.SortFunc(list, func(a, b *session) int {
		return cmp.Compare(a.seq, b.seq)
	})
	payload := participantsPayload{
		Participants: make([]participantPayload, 0, len(list)),
	}
	for _, s := range list {
		payload.Participants = append(payload.Participants, participantPayload{
			ParticipantID:    s.pid,
			Nickname:         s.member.Nickname,
			Avatar:           s.member.Avatar,
			CareerLevel:      s.member.CareerLevel,
			IntervieweeCount: s.member.IntervieweeCount,
			InterviewerCount: s.member.InterviewerCount,
		})
	}
	msg := marshalServerMessage(typeParticipants, payload)
	for _, s := range list {
		s.conn.send(msg)
	}
}

func (h *hub) schedulePresenceLocked() {
	if h.closed || h.presenceTimer != nil {
		return
	}
	h.presenceTimer = time.AfterFunc(h.presenceInterval, h.flushPresence)
}

func (h *hub) flushPresence() {
	h.mu.Lock()
	defer h.mu.Unlock()

	h.presenceTimer = nil
	if h.closed {
		return
	}
	online := len(h.byMember)
	if online == h.lastBroadcastOnline {
		return
	}
	h.lastBroadcastOnline = online
	msg := marshalServerMessage(typePresence, presencePayload{OnlineCount: online})
	for _, s := range h.byMember {
		s.conn.send(msg)
	}
}

// cancelChats marks the hub closed so no new chat saves start, and cancels all
// in-flight CreateChatMessage calls.
func (h *hub) cancelChats() {
	h.mu.Lock()
	h.closed = true
	cancels := make([]context.CancelFunc, 0, len(h.chatCancels))
	for cancel := range h.chatCancels {
		cancels = append(cancels, *cancel)
	}
	h.mu.Unlock()

	for _, cancel := range cancels {
		cancel()
	}
}

func (h *hub) shutdown() {
	h.mu.Lock()
	h.closed = true
	if h.presenceTimer != nil {
		h.presenceTimer.Stop()
		h.presenceTimer = nil
	}
	h.mu.Unlock()

	h.chatWG.Wait()
}
