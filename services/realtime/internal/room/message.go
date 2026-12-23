package room

import (
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
)

const (
	typeJoin             = "room.join"
	typeLeave            = "room.leave"
	typeCompleteMicCheck = "room.completeMicCheck"
	typeJoined           = "room.joined"
	typeParticipants     = "room.participants"
	typeError            = "room.error"
)

const errorReasonInvalidMessage = "INVALID_MESSAGE"

const (
	causeInvalidJSON      = "invalid-json"
	causeDuplicateField   = "duplicate-field"
	causePayloadNotObject = "payload-not-object"
	causeUnknownType      = "unknown-type"
	causeWrongFieldType   = "wrong-field-type"
	causeMissingField     = "missing-field"
	causeNotJoined        = "not-joined"
	causeAlreadyJoined    = "already-joined"
)

var errorProblems = map[string]string{
	causeInvalidJSON:      "the message is not valid JSON",
	causeDuplicateField:   "the message has a duplicate field",
	causePayloadNotObject: "the payload is not an object",
	causeUnknownType:      "the message type is unknown",
	causeWrongFieldType:   "a field has the wrong type",
	causeMissingField:     "a required field is missing",
	causeNotJoined:        "the connection has not joined a room yet",
	causeAlreadyJoined:    "the connection has already joined a room",
}

type clientEnvelope struct {
	Type    string         `json:"type"`
	Payload jsontext.Value `json:"payload"`
}

type serverEnvelope struct {
	Type    string `json:"type"`
	Payload any    `json:"payload"`
}

type joinPayload struct {
	InterviewID string `json:"interviewId"`
}

type joinedPayload struct {
	ParticipantID string `json:"participantId"`
}

type participantPayload struct {
	ParticipantID    string `json:"participantId"`
	Nickname         string `json:"nickname"`
	Role             Role   `json:"role"`
	Avatar           string `json:"avatar"`
	CareerLevel      string `json:"careerLevel,omitzero"`
	IntervieweeCount int    `json:"intervieweeCount"`
	InterviewerCount int    `json:"interviewerCount"`
	State            State  `json:"state"`
}

type participantsPayload struct {
	Participants []participantPayload `json:"participants"`
}

type errorPayload struct {
	Reason   string            `json:"reason"`
	Message  string            `json:"message"`
	Metadata map[string]string `json:"metadata"`
}

// parseError describes a malformed or out-of-state client message.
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
		return "", nil, unmarshalError(err, "")
	}
	payload := env.Payload
	switch payload.Kind() {
	case jsontext.KindInvalid, jsontext.KindNull:
		payload = jsontext.Value("{}")
	case jsontext.KindBeginObject:
	default:
		return "", nil, &parseError{cause: causePayloadNotObject, field: "/payload"}
	}
	return env.Type, payload, nil
}

func parseJoin(payload jsontext.Value) (string, *parseError) {
	var p joinPayload
	if err := json.Unmarshal(payload, &p); err != nil {
		return "", unmarshalError(err, "/payload")
	}
	if p.InterviewID == "" {
		return "", &parseError{cause: causeMissingField, field: "/payload/interviewId"}
	}
	return p.InterviewID, nil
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

func marshalServerMessage(typ string, payload any) []byte {
	// Every string in the payloads is valid UTF-8: JSON pointers come from a
	// client message already validated, and members come from core over
	// protobuf, which validates UTF-8. So json.Marshal cannot fail.
	data, _ := json.Marshal(serverEnvelope{Type: typ, Payload: payload}, json.Deterministic(true))
	return data
}
