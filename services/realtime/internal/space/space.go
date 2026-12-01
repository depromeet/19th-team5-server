// Package space synchronizes participant avatar positions and poses within an
// interview room.
package space

import (
	"cmp"
	"context"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"log/slog"
	"math"
	"slices"
	"sync"

	"golang.org/x/time/rate"
)

const (
	typeMove  = "space.move"
	typeMoved = "space.moved"
	typeState = "space.state"
	typeError = "space.error"
)

const (
	poseStand = "STAND"
	poseSit   = "SIT"
)

const (
	minCoord  = -100.0
	maxCoord  = 100.0
	minYawRad = -2 * math.Pi
	maxYawRad = 2 * math.Pi
)

const (
	moveRateLimit = rate.Limit(20)
	moveRateBurst = 5
)

const errorReasonInvalidMessage = "INVALID_MESSAGE"

const (
	causeInvalidJSON       = "invalid-json"
	causeDuplicateField    = "duplicate-field"
	causePayloadNotObject  = "payload-not-object"
	causeUnknownType       = "unknown-type"
	causeWrongFieldType    = "wrong-field-type"
	causeMissingField      = "missing-field"
	causeInvalidFieldValue = "invalid-field-value"
)

var errorProblems = map[string]string{
	causeInvalidJSON:       "the message is not valid JSON",
	causeDuplicateField:    "the message has a duplicate field",
	causePayloadNotObject:  "the payload is not an object",
	causeUnknownType:       "the message type is unknown",
	causeWrongFieldType:    "a field has the wrong type",
	causeMissingField:      "a required field is missing",
	causeInvalidFieldValue: "a field has an invalid value",
}

type clientEnvelope struct {
	Type    string         `json:"type"`
	Payload jsontext.Value `json:"payload"`
}

type serverEnvelope struct {
	Type    string `json:"type"`
	Payload any    `json:"payload"`
}

type movePayload struct {
	X      float64
	Z      float64
	YawRad float64
	Pose   string
}

type avatarState struct {
	ParticipantID string  `json:"participantId"`
	X             float64 `json:"x"`
	Z             float64 `json:"z"`
	YawRad        float64 `json:"yawRad"`
	Pose          string  `json:"pose"`
}

type statePayload struct {
	Avatars []avatarState `json:"avatars"`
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

func parseClientMessage(data []byte) (movePayload, *parseError) {
	var env clientEnvelope
	if err := json.Unmarshal(data, &env); err != nil {
		return movePayload{}, unmarshalError(err, "")
	}
	payload := env.Payload
	switch payload.Kind() {
	case jsontext.KindInvalid, jsontext.KindNull:
		payload = jsontext.Value("{}")
	case jsontext.KindBeginObject:
	default:
		return movePayload{}, &parseError{cause: causePayloadNotObject, field: "/payload"}
	}
	if env.Type != typeMove {
		return movePayload{}, &parseError{cause: causeUnknownType, field: "/type"}
	}
	return parseMove(payload)
}

func parseMove(payload jsontext.Value) (movePayload, *parseError) {
	// Pointers distinguish a missing field from 0.
	var p struct {
		X      *float64 `json:"x"`
		Z      *float64 `json:"z"`
		YawRad *float64 `json:"yawRad"`
		Pose   string   `json:"pose"`
	}
	if err := json.Unmarshal(payload, &p); err != nil {
		return movePayload{}, unmarshalError(err, "/payload")
	}
	if p.X == nil {
		return movePayload{}, &parseError{cause: causeMissingField, field: "/payload/x"}
	}
	if p.Z == nil {
		return movePayload{}, &parseError{cause: causeMissingField, field: "/payload/z"}
	}
	if p.YawRad == nil {
		return movePayload{}, &parseError{cause: causeMissingField, field: "/payload/yawRad"}
	}
	if p.Pose == "" {
		return movePayload{}, &parseError{cause: causeMissingField, field: "/payload/pose"}
	}
	if *p.X < minCoord || *p.X > maxCoord {
		return movePayload{}, &parseError{cause: causeInvalidFieldValue, field: "/payload/x"}
	}
	if *p.Z < minCoord || *p.Z > maxCoord {
		return movePayload{}, &parseError{cause: causeInvalidFieldValue, field: "/payload/z"}
	}
	if *p.YawRad < minYawRad || *p.YawRad > maxYawRad {
		return movePayload{}, &parseError{cause: causeInvalidFieldValue, field: "/payload/yawRad"}
	}
	if p.Pose != poseStand && p.Pose != poseSit {
		return movePayload{}, &parseError{cause: causeInvalidFieldValue, field: "/payload/pose"}
	}
	return movePayload{
		X:      *p.X,
		Z:      *p.Z,
		YawRad: *p.YawRad,
		Pose:   p.Pose,
	}, nil
}

func unmarshalError(err error, pointer string) *parseError {
	if semantic, ok := errors.AsType[*json.SemanticError](err); ok {
		return &parseError{cause: causeWrongFieldType, field: pointer + string(semantic.JSONPointer)}
	}
	if errors.Is(err, jsontext.ErrDuplicateName) {
		return &parseError{cause: causeDuplicateField}
	}
	return &parseError{cause: causeInvalidJSON}
}

func marshalServerMessage(typ string, payload any) ([]byte, error) {
	return json.Marshal(serverEnvelope{Type: typ, Payload: payload}, json.Deterministic(true))
}

// Room holds the avatar space state and rate limiters for one interview room.
// Room is safe for concurrent use by multiple goroutines.
type Room struct {
	send   func(ctx context.Context, participantID string, msg []byte)
	logger *slog.Logger

	mu       sync.Mutex
	members  map[string]struct{}
	avatars  map[string]avatarState
	limiters map[string]*rate.Limiter
}

// NewRoom creates a [Room] that delivers outgoing space.* messages through send.
func NewRoom(send func(ctx context.Context, participantID string, msg []byte), logger *slog.Logger) *Room {
	if logger == nil {
		logger = slog.Default()
	}
	return &Room{
		send:     send,
		logger:   logger,
		members:  make(map[string]struct{}),
		avatars:  make(map[string]avatarState),
		limiters: make(map[string]*rate.Limiter),
	}
}

// Join registers participantID and sends the current avatar snapshot as space.state.
func (r *Room) Join(ctx context.Context, participantID string) {
	r.mu.Lock()
	r.members[participantID] = struct{}{}
	if _, ok := r.limiters[participantID]; !ok {
		r.limiters[participantID] = rate.NewLimiter(moveRateLimit, moveRateBurst)
	}
	avatars := make([]avatarState, 0, len(r.avatars))
	for _, a := range r.avatars {
		avatars = append(avatars, a)
	}
	r.mu.Unlock()

	slices.SortFunc(avatars, func(a, b avatarState) int {
		return cmp.Compare(a.ParticipantID, b.ParticipantID)
	})
	data, err := marshalServerMessage(typeState, statePayload{Avatars: avatars})
	if err != nil {
		r.logger.WarnContext(ctx, "marshal space.state failed", "err", err)
		return
	}
	r.send(ctx, participantID, data)
}

// Receive handles one serialized space.* message from participantID.
// Messages from participants who have not joined are ignored.
func (r *Room) Receive(ctx context.Context, participantID string, data []byte) {
	r.mu.Lock()
	_, joined := r.members[participantID]
	r.mu.Unlock()
	if !joined {
		return
	}

	move, parseErr := parseClientMessage(data)
	if parseErr != nil {
		msg, err := marshalServerMessage(typeError, parseErr.payload())
		if err != nil {
			r.logger.WarnContext(ctx, "marshal space.error failed", "err", err)
			return
		}
		r.send(ctx, participantID, msg)
		return
	}

	r.mu.Lock()
	limiter, ok := r.limiters[participantID]
	if !ok || !limiter.Allow() {
		r.mu.Unlock()
		return
	}
	state := avatarState{
		ParticipantID: participantID,
		X:             move.X,
		Z:             move.Z,
		YawRad:        move.YawRad,
		Pose:          move.Pose,
	}
	r.avatars[participantID] = state
	targets := make([]string, 0, len(r.members))
	for pid := range r.members {
		if pid != participantID {
			targets = append(targets, pid)
		}
	}
	r.mu.Unlock()

	if len(targets) == 0 {
		return
	}
	msg, err := marshalServerMessage(typeMoved, state)
	if err != nil {
		r.logger.WarnContext(ctx, "marshal space.moved failed", "err", err)
		return
	}
	for _, pid := range targets {
		r.send(ctx, pid, msg)
	}
}

// Leave removes participantID's membership, avatar state, and rate limiter.
func (r *Room) Leave(_ context.Context, participantID string) {
	r.mu.Lock()
	delete(r.members, participantID)
	delete(r.avatars, participantID)
	delete(r.limiters, participantID)
	r.mu.Unlock()
}
