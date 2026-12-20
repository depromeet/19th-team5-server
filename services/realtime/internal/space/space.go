// Package space synchronizes participant avatar positions and poses within an
// interview room or a lobby channel.
package space

import (
	"cmp"
	"context"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"math"
	"slices"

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
	causeUnknownType       = "unknown-type"
	causeWrongFieldType    = "wrong-field-type"
	causeMissingField      = "missing-field"
	causeInvalidFieldValue = "invalid-field-value"
)

var errorProblems = map[string]string{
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
	// The caller has already parsed this envelope with the same
	// options and rejected a payload that is not an object, so it cannot fail
	// here.
	_ = json.Unmarshal(data, &env)
	if env.Type != typeMove {
		return movePayload{}, &parseError{cause: causeUnknownType, field: "/type"}
	}
	return parseMove(env.Payload)
}

func parseMove(payload jsontext.Value) (movePayload, *parseError) {
	// Pointers distinguish a missing field from 0.
	var p struct {
		X      *float64 `json:"x"`
		Z      *float64 `json:"z"`
		YawRad *float64 `json:"yawRad"`
		Pose   string   `json:"pose"`
	}
	// A null payload unmarshals to the zero value, but an omitted one is empty
	// input, which json.Unmarshal rejects.
	if payload.Kind() != jsontext.KindInvalid {
		if err := json.Unmarshal(payload, &p); err != nil {
			// The caller has already rejected malformed JSON, so only a
			// field of the wrong type is left.
			semantic, _ := errors.AsType[*json.SemanticError](err)
			return movePayload{}, &parseError{cause: causeWrongFieldType, field: "/payload" + string(semantic.JSONPointer)}
		}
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

func marshalServerMessage(typ string, payload any) []byte {
	// Every string in the payloads is valid UTF-8: the caller has
	// already validated the client's message, and participant IDs come from the
	// server. So json.Marshal cannot fail.
	data, _ := json.Marshal(serverEnvelope{Type: typ, Payload: payload}, json.Deterministic(true))
	return data
}

// Room holds the avatar space state and rate limiters for one interview
// room or lobby channel.
// It is not safe for concurrent use.
type Room struct {
	send     func(ctx context.Context, participantID string, msg []byte)
	members  map[string]struct{}
	avatars  map[string]avatarState
	limiters map[string]*rate.Limiter
}

// NewRoom creates a [Room] that delivers outgoing space.* messages through send.
func NewRoom(send func(ctx context.Context, participantID string, msg []byte)) *Room {
	return &Room{
		send:     send,
		members:  make(map[string]struct{}),
		avatars:  make(map[string]avatarState),
		limiters: make(map[string]*rate.Limiter),
	}
}

// Join registers participantID and sends the current avatar snapshot as space.state.
func (r *Room) Join(ctx context.Context, participantID string) {
	r.members[participantID] = struct{}{}
	if _, ok := r.limiters[participantID]; !ok {
		r.limiters[participantID] = rate.NewLimiter(moveRateLimit, moveRateBurst)
	}
	avatars := make([]avatarState, 0, len(r.avatars))
	for _, a := range r.avatars {
		avatars = append(avatars, a)
	}
	slices.SortFunc(avatars, func(a, b avatarState) int {
		return cmp.Compare(a.ParticipantID, b.ParticipantID)
	})
	r.send(ctx, participantID, marshalServerMessage(typeState, statePayload{Avatars: avatars}))
}

// Receive handles one serialized space.* message from participantID. data
// must be an envelope the caller has already validated: Receive does
// not report malformed JSON. Messages from participants who have not joined
// are ignored.
func (r *Room) Receive(ctx context.Context, participantID string, data []byte) {
	if _, joined := r.members[participantID]; !joined {
		return
	}

	move, parseErr := parseClientMessage(data)
	if parseErr != nil {
		r.send(ctx, participantID, marshalServerMessage(typeError, parseErr.payload()))
		return
	}

	// Join creates the limiter of every member.
	if !r.limiters[participantID].Allow() {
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
	msg := marshalServerMessage(typeMoved, state)
	for pid := range r.members {
		if pid != participantID {
			r.send(ctx, pid, msg)
		}
	}
}

// Leave removes participantID's membership, avatar state, and rate limiter.
func (r *Room) Leave(_ context.Context, participantID string) {
	delete(r.members, participantID)
	delete(r.avatars, participantID)
	delete(r.limiters, participantID)
}
