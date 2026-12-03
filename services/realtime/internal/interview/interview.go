// Package interview runs the stage state machine and server timers of one
// interview room.
package interview

import (
	"context"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"log/slog"
	"maps"
	"slices"
	"sync"
	"time"
)

// Interview stages in the order they run.
const (
	stageWaiting  = "WAITING"
	stageSeating  = "SEATING"
	stageCommon   = "COMMON"
	stageCustom   = "CUSTOM"
	stageFree     = "FREE"
	stageFinished = "FINISHED"
)

var stages = []string{stageWaiting, stageSeating, stageCommon, stageCustom, stageFree, stageFinished}

// nextStage maps each stage to the stage that follows it.
var nextStage = map[string]string{
	stageWaiting: stageSeating,
	stageSeating: stageCommon,
	stageCommon:  stageCustom,
	stageCustom:  stageFree,
	stageFree:    stageFinished,
}

const (
	roleInterviewer = "INTERVIEWER"
	roleInterviewee = "INTERVIEWEE"
)

const defaultExpectedInterviewees = 2

const (
	typeSit          = "interview.sit"
	typeAdvanceStage = "interview.advanceStage"
	typeAskQuestion  = "interview.askQuestion"
	typeState        = "interview.state"
	typeError        = "interview.error"
)

const (
	reasonInvalidMessage     = "INVALID_MESSAGE"
	reasonPermissionDenied   = "PERMISSION_DENIED"
	reasonFailedPrecondition = "FAILED_PRECONDITION"
)

const (
	causeUnknownType       = "unknown-type"
	causeWrongFieldType    = "wrong-field-type"
	causeMissingField      = "missing-field"
	causeInvalidFieldValue = "invalid-field-value"
	causeRoleNotAllowed    = "role-not-allowed"
	causeStageMismatch     = "stage-mismatch"
	causeInvalidStage      = "invalid-stage"
	causeInvalidTarget     = "invalid-target"
)

var errorMessages = map[string]string{
	causeUnknownType:       "the message type is unknown; fix the message and send it again",
	causeWrongFieldType:    "a field has the wrong type; fix the message and send it again",
	causeMissingField:      "a required field is missing; fix the message and send it again",
	causeInvalidFieldValue: "a field has an invalid value; fix the message and send it again",
	causeRoleNotAllowed:    "the participant's role cannot send this message; do not send it",
	causeStageMismatch:     "the interview stage has changed; check the latest interview.state and send it again if still needed",
	causeInvalidStage:      "the current interview stage does not allow this message; wait for a stage that allows it",
	causeInvalidTarget:     "the target is not an interviewee in the room; check room.participants and choose another target",
}

// timeLayout is RFC 3339 in UTC with exactly three fractional digits, the
// format ECMAScript Date.parse reads by the standard.
const timeLayout = "2006-01-02T15:04:05.000Z07:00"

type clientEnvelope struct {
	Type    string         `json:"type"`
	Payload jsontext.Value `json:"payload"`
}

type serverEnvelope struct {
	Type    string `json:"type"`
	Payload any    `json:"payload"`
}

type stageDurations struct {
	SeatingDurationSeconds int64 `json:"seatingDurationSeconds"`
	CommonDurationSeconds  int64 `json:"commonDurationSeconds"`
	CustomDurationSeconds  int64 `json:"customDurationSeconds"`
	FreeDurationSeconds    int64 `json:"freeDurationSeconds"`
}

type statePayload struct {
	Stage                string         `json:"stage"`
	ServerTime           string         `json:"serverTime"`
	StageStartTime       string         `json:"stageStartTime"`
	StageEndTime         string         `json:"stageEndTime,omitzero"`
	StageDurations       stageDurations `json:"stageDurations"`
	SeatedParticipantIDs []string       `json:"seatedParticipantIds"`
	AutoSeated           bool           `json:"autoSeated"`
	CurrentQuestion      question       `json:"currentQuestion,omitzero"`
}

type question struct {
	TargetParticipantID      string `json:"targetParticipantId"`
	InterviewerParticipantID string `json:"interviewerParticipantId"`
	Text                     string `json:"text"`
	AskTime                  string `json:"askTime"`
}

type errorPayload struct {
	Reason   string            `json:"reason"`
	Message  string            `json:"message"`
	Metadata map[string]string `json:"metadata"`
}

// messageError describes a client message the room did not apply.
type messageError struct {
	reason string
	cause  string
	// field is the JSON pointer of the offending field, set only for
	// INVALID_MESSAGE.
	field string
}

func (e *messageError) payload() errorPayload {
	metadata := map[string]string{"cause": e.cause}
	if e.reason == reasonInvalidMessage {
		metadata["field"] = e.field
	}
	return errorPayload{
		Reason:   e.reason,
		Message:  errorMessages[e.cause],
		Metadata: metadata,
	}
}

// decodePayload unmarshals payload into v, leaving v unchanged when payload is
// omitted.
func decodePayload(payload jsontext.Value, v any) *messageError {
	// A null payload unmarshals to the zero value, but an omitted one is empty
	// input, which json.Unmarshal rejects.
	if payload.Kind() == jsontext.KindInvalid {
		return nil
	}
	if err := json.Unmarshal(payload, v); err != nil {
		// The room has already rejected malformed JSON, so only a field of
		// the wrong type is left.
		field := "/payload"
		if semantic, ok := errors.AsType[*json.SemanticError](err); ok {
			field += string(semantic.JSONPointer)
		}
		return &messageError{reason: reasonInvalidMessage, cause: causeWrongFieldType, field: field}
	}
	return nil
}

func parseExpectedStage(payload jsontext.Value) (string, *messageError) {
	var p struct {
		ExpectedStage string `json:"expectedStage"`
	}
	if msgErr := decodePayload(payload, &p); msgErr != nil {
		return "", msgErr
	}
	if p.ExpectedStage == "" {
		return "", &messageError{reason: reasonInvalidMessage, cause: causeMissingField, field: "/payload/expectedStage"}
	}
	if !slices.Contains(stages, p.ExpectedStage) {
		return "", &messageError{reason: reasonInvalidMessage, cause: causeInvalidFieldValue, field: "/payload/expectedStage"}
	}
	return p.ExpectedStage, nil
}

// parseQuestion returns the target participant ID and text of an
// interview.askQuestion payload.
func parseQuestion(payload jsontext.Value) (target, text string, msgErr *messageError) {
	var p struct {
		TargetParticipantID string `json:"targetParticipantId"`
		Text                string `json:"text"`
	}
	if msgErr = decodePayload(payload, &p); msgErr != nil {
		return "", "", msgErr
	}
	if p.TargetParticipantID == "" {
		return "", "", &messageError{reason: reasonInvalidMessage, cause: causeMissingField, field: "/payload/targetParticipantId"}
	}
	if p.Text == "" {
		return "", "", &messageError{reason: reasonInvalidMessage, cause: causeMissingField, field: "/payload/text"}
	}
	return p.TargetParticipantID, p.Text, nil
}

func formatTime(t time.Time) string {
	return t.UTC().Format(timeLayout)
}

// Schedule is the timetable of one interview.
type Schedule struct {
	// StartTime is when SEATING begins.
	StartTime       time.Time
	SeatingDuration time.Duration
	CommonDuration  time.Duration
	CustomDuration  time.Duration
	FreeDuration    time.Duration
}

// Options configures a [Room].
type Options struct {
	// Schedule is required; a zero Schedule runs every stage at once.
	Schedule Schedule
	// ExpectedInterviewees is how many interviewees must sit before SEATING
	// ends early. Defaults to 2.
	ExpectedInterviewees int
	// Logger defaults to slog.Default().
	Logger *slog.Logger
}

// Room runs the interview stage of one interview room. All methods return
// without blocking and are applied one at a time in the order they are called.
// Join, Receive, and Leave keep using ctx after they return, so callers should
// pass a context that outlives the call, such as one from
// [context.WithoutCancel].
type Room struct {
	send                 func(ctx context.Context, participantID string, msg []byte)
	schedule             Schedule
	expectedInterviewees int
	logger               *slog.Logger

	mu    sync.Mutex
	queue []func()
	busy  bool

	// The fields below are accessed only on the room goroutine.
	roles      map[string]string
	stage      string
	stageStart time.Time
	stageEnd   time.Time
	seated     map[string]struct{}
	autoSeated bool
	question   question
	timer      *time.Timer
	timerGen   int
}

// NewRoom creates a [Room] that delivers outgoing interview.* messages
// through send. send must not block.
func NewRoom(send func(ctx context.Context, participantID string, msg []byte), opts Options) *Room {
	expected := opts.ExpectedInterviewees
	if expected <= 0 {
		expected = defaultExpectedInterviewees
	}
	logger := opts.Logger
	if logger == nil {
		logger = slog.Default()
	}
	return &Room{
		send:                 send,
		schedule:             opts.Schedule,
		expectedInterviewees: expected,
		logger:               logger,
		roles:                make(map[string]string),
		seated:               make(map[string]struct{}),
	}
}

// Join registers participantID with role and sends it the current
// interview.state. The first Join starts the interview.
func (r *Room) Join(ctx context.Context, participantID, role string) {
	r.post(func() { r.join(ctx, participantID, role) })
}

// Receive handles one serialized interview.* message from participantID.
func (r *Room) Receive(ctx context.Context, participantID string, data []byte) {
	r.post(func() { r.receive(ctx, participantID, data) })
}

// Leave removes participantID from the room.
func (r *Room) Leave(ctx context.Context, participantID string) {
	r.post(func() { r.leave(ctx, participantID) })
}

// Close stops the stage timer. Call it when the interview room is removed or
// the server shuts down.
func (r *Room) Close() {
	r.post(r.stopTimer)
}

func (r *Room) post(f func()) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.queue = append(r.queue, f)
	if !r.busy {
		r.busy = true
		go r.run()
	}
}

func (r *Room) run() {
	for {
		r.mu.Lock()
		fs := r.queue
		r.queue = nil
		if len(fs) == 0 {
			r.busy = false
			r.mu.Unlock()
			return
		}
		r.mu.Unlock()
		for _, f := range fs {
			f()
		}
	}
}

func (r *Room) join(ctx context.Context, participantID, role string) {
	r.roles[participantID] = role
	changed := false
	switch {
	case r.stage == "":
		first := stageSeating
		if time.Now().Before(r.schedule.StartTime) {
			first = stageWaiting
		}
		r.enter(ctx, first)
	case r.stage == stageSeating && role == roleInterviewer:
		if _, ok := r.seated[participantID]; !ok {
			r.seated[participantID] = struct{}{}
			changed = true
		}
	}
	if changed {
		r.broadcastState(ctx)
		return
	}
	r.sendState(ctx, participantID)
}

func (r *Room) receive(ctx context.Context, participantID string, data []byte) {
	var env clientEnvelope
	// The room has already parsed this envelope with the same options, so it
	// cannot fail here.
	_ = json.Unmarshal(data, &env)
	var msgErr *messageError
	switch env.Type {
	case typeSit:
		msgErr = r.sit(ctx, participantID)
	case typeAdvanceStage:
		msgErr = r.advanceStage(ctx, participantID, env.Payload)
	case typeAskQuestion:
		msgErr = r.askQuestion(ctx, participantID, env.Payload)
	default:
		msgErr = &messageError{reason: reasonInvalidMessage, cause: causeUnknownType, field: "/type"}
	}
	if msgErr != nil {
		r.sendMessage(ctx, participantID, typeError, msgErr.payload())
	}
}

func (r *Room) sit(ctx context.Context, participantID string) *messageError {
	if r.roles[participantID] != roleInterviewee {
		return &messageError{reason: reasonPermissionDenied, cause: causeRoleNotAllowed}
	}
	if r.stage != stageSeating {
		return &messageError{reason: reasonFailedPrecondition, cause: causeInvalidStage}
	}
	if _, ok := r.seated[participantID]; ok {
		return nil
	}
	r.seated[participantID] = struct{}{}
	seatedInterviewees := 0
	for pid := range r.seated {
		if r.roles[pid] == roleInterviewee {
			seatedInterviewees++
		}
	}
	if seatedInterviewees >= r.expectedInterviewees {
		r.enter(ctx, stageCommon)
	}
	r.broadcastState(ctx)
	return nil
}

func (r *Room) advanceStage(ctx context.Context, participantID string, payload jsontext.Value) *messageError {
	if r.roles[participantID] != roleInterviewer {
		return &messageError{reason: reasonPermissionDenied, cause: causeRoleNotAllowed}
	}
	expected, msgErr := parseExpectedStage(payload)
	if msgErr != nil {
		return msgErr
	}
	if expected != r.stage {
		return &messageError{reason: reasonFailedPrecondition, cause: causeStageMismatch}
	}
	switch r.stage {
	case stageCommon, stageCustom, stageFree:
	default:
		return &messageError{reason: reasonFailedPrecondition, cause: causeInvalidStage}
	}
	r.enter(ctx, nextStage[r.stage])
	r.broadcastState(ctx)
	return nil
}

func (r *Room) askQuestion(ctx context.Context, participantID string, payload jsontext.Value) *messageError {
	if r.roles[participantID] != roleInterviewer {
		return &messageError{reason: reasonPermissionDenied, cause: causeRoleNotAllowed}
	}
	target, text, msgErr := parseQuestion(payload)
	if msgErr != nil {
		return msgErr
	}
	switch r.stage {
	case stageCommon, stageCustom, stageFree:
	default:
		return &messageError{reason: reasonFailedPrecondition, cause: causeInvalidStage}
	}
	if r.roles[target] != roleInterviewee {
		return &messageError{reason: reasonFailedPrecondition, cause: causeInvalidTarget}
	}
	r.question = question{
		TargetParticipantID:      target,
		InterviewerParticipantID: participantID,
		Text:                     text,
		AskTime:                  formatTime(time.Now()),
	}
	r.broadcastState(ctx)
	return nil
}

func (r *Room) leave(ctx context.Context, participantID string) {
	delete(r.roles, participantID)
	if r.stage != stageSeating {
		return
	}
	if _, ok := r.seated[participantID]; !ok {
		return
	}
	delete(r.seated, participantID)
	r.broadcastState(ctx)
}

func (r *Room) expire(ctx context.Context, gen int) {
	if gen != r.timerGen {
		return
	}
	if r.stage == stageSeating {
		r.autoSeated = true
	}
	r.enter(ctx, nextStage[r.stage])
	r.broadcastState(ctx)
}

// enter moves to stage, clears the current question, and replaces the stage
// timer.
func (r *Room) enter(ctx context.Context, stage string) {
	r.stopTimer()
	now := time.Now()
	r.stage = stage
	r.stageStart = now
	r.stageEnd = time.Time{}
	r.question = question{}

	var d time.Duration
	switch stage {
	case stageWaiting:
		d = r.schedule.StartTime.Sub(now)
	case stageSeating:
		d = r.schedule.SeatingDuration
		for pid, role := range r.roles {
			if role == roleInterviewer {
				r.seated[pid] = struct{}{}
			}
		}
	case stageCommon:
		d = r.schedule.CommonDuration
	case stageCustom:
		d = r.schedule.CustomDuration
	case stageFree:
		d = r.schedule.FreeDuration
	case stageFinished:
		return
	}
	r.stageEnd = now.Add(d)
	gen := r.timerGen
	r.timer = time.AfterFunc(d, func() {
		r.post(func() { r.expire(ctx, gen) })
	})
}

// stopTimer stops the stage timer and invalidates a callback that has already
// fired.
func (r *Room) stopTimer() {
	if r.timer != nil {
		r.timer.Stop()
		r.timer = nil
	}
	r.timerGen++
}

func (r *Room) state() statePayload {
	p := statePayload{
		Stage:          r.stage,
		ServerTime:     formatTime(time.Now()),
		StageStartTime: formatTime(r.stageStart),
		StageDurations: stageDurations{
			SeatingDurationSeconds: int64(r.schedule.SeatingDuration / time.Second),
			CommonDurationSeconds:  int64(r.schedule.CommonDuration / time.Second),
			CustomDurationSeconds:  int64(r.schedule.CustomDuration / time.Second),
			FreeDurationSeconds:    int64(r.schedule.FreeDuration / time.Second),
		},
		SeatedParticipantIDs: slices.Sorted(maps.Keys(r.seated)),
		AutoSeated:           r.autoSeated,
		CurrentQuestion:      r.question,
	}
	if !r.stageEnd.IsZero() {
		p.StageEndTime = formatTime(r.stageEnd)
	}
	return p
}

func (r *Room) sendState(ctx context.Context, participantID string) {
	r.sendMessage(ctx, participantID, typeState, r.state())
}

func (r *Room) broadcastState(ctx context.Context) {
	data, ok := r.marshal(ctx, typeState, r.state())
	if !ok {
		return
	}
	for _, pid := range slices.Sorted(maps.Keys(r.roles)) {
		r.send(ctx, pid, data)
	}
}

func (r *Room) sendMessage(ctx context.Context, participantID, typ string, payload any) {
	data, ok := r.marshal(ctx, typ, payload)
	if !ok {
		return
	}
	r.send(ctx, participantID, data)
}

func (r *Room) marshal(ctx context.Context, typ string, payload any) ([]byte, bool) {
	data, err := json.Marshal(serverEnvelope{Type: typ, Payload: payload}, json.Deterministic(true))
	if err != nil {
		r.logger.WarnContext(ctx, "marshal message failed", "type", typ, "err", err)
		return nil, false
	}
	return data, true
}
