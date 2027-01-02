// Package interview runs the stage state machine and server timers of one
// interview room.
package interview

import (
	"context"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"maps"
	"slices"
	"strings"
	"sync"
	"time"
)

// Interview stages. An interview runs from WAITING to FINISHED in this order,
// or ends early in CANCELED.
const (
	stageWaiting      = "WAITING"
	stageSeating      = "SEATING"
	stageInterviewing = "INTERVIEWING"
	stageFinished     = "FINISHED"
	stageCanceled     = "CANCELED"
)

var stages = []string{stageWaiting, stageSeating, stageInterviewing, stageFinished, stageCanceled}

// CancelReason is why an interview was canceled.
type CancelReason string

const (
	// CancelReasonInsufficientParticipants means that too few participants
	// attended by the no-show deadline.
	CancelReasonInsufficientParticipants CancelReason = "INSUFFICIENT_PARTICIPANTS"
	// CancelReasonRoleEmpty means that every attended interviewer or every
	// attended interviewee dropped out.
	CancelReasonRoleEmpty CancelReason = "ROLE_EMPTY"
)

// nextStage maps each stage to the stage that follows it.
var nextStage = map[string]string{
	stageWaiting:      stageSeating,
	stageSeating:      stageInterviewing,
	stageInterviewing: stageFinished,
}

const (
	roleInterviewer = "INTERVIEWER"
	roleInterviewee = "INTERVIEWEE"
)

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
	reasonUnavailable        = "UNAVAILABLE"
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
	causeQuestionPending   = "question-pending"
	causeCoreUnavailable   = "core-unavailable"
	causeTooEarlyToFinish  = "too-early-to-finish"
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
	causeQuestionPending:   "another question is being saved; wait a moment and send it again",
	causeCoreUnavailable:   "the question could not be saved; send it again",
	causeTooEarlyToFinish:  "it is too early to end the interview; send it again later",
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

type statePayload struct {
	Stage                string          `json:"stage"`
	ServerTime           string          `json:"serverTime"`
	StageStartTime       string          `json:"stageStartTime"`
	StageEndTime         string          `json:"stageEndTime,omitzero"`
	SeatedParticipantIDs []string        `json:"seatedParticipantIds"`
	AutoSeated           bool            `json:"autoSeated"`
	CurrentQuestion      questionPayload `json:"currentQuestion,omitzero"`
	CancelReason         CancelReason    `json:"cancelReason,omitzero"`
}

type questionPayload struct {
	QuestionID               string `json:"questionId,omitzero"`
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
	if strings.TrimSpace(p.Text) == "" {
		return "", "", &messageError{reason: reasonInvalidMessage, cause: causeInvalidFieldValue, field: "/payload/text"}
	}
	return p.TargetParticipantID, p.Text, nil
}

func formatTime(t time.Time) string {
	return t.UTC().Format(timeLayout)
}

// Progress rules of the interview, not reservation data.
const (
	seatingDuration = time.Minute
	// noShowDeadline must equal the constant of the same name in package room,
	// which rejects no-shows.
	noShowDeadline = 10 * time.Minute
)

// Schedule is the timetable of one interview.
type Schedule struct {
	// WaitingRoomOpenTime is when the waiting room opens.
	WaitingRoomOpenTime time.Time
	// StartTime is when SEATING begins. It is zero for an on-demand interview
	// that has not started.
	StartTime time.Time
	// Duration is how long the interview lasts, counted from StartTime.
	// INTERVIEWING ends at StartTime plus Duration, however long SEATING
	// took.
	Duration time.Duration
}

// ErrInvalidQuestion reports that a question was not saved because its text is
// invalid.
var ErrInvalidQuestion = errors.New("invalid question")

// Question is a question an interviewer asks an interviewee.
type Question struct {
	InterviewerMemberID string
	TargetMemberID      string
	Text                string
	AskTime             time.Time
}

// Options configures a [Room].
type Options struct {
	// Schedule is required; unless ManualStart or OnDemand is set, a zero
	// Schedule skips WAITING and runs every stage after SEATING at once.
	Schedule Schedule
	// ExpectedInterviewees is how many interviewees must sit before SEATING
	// ends early: the reserved interviewees, which can be zero.
	ExpectedInterviewees int
	// ManualStart ignores Schedule.StartTime: the room always starts in
	// WAITING, stays there until an interviewer advances the stage, and
	// counts Schedule.Duration from when SEATING begins. Demo rooms use it.
	ManualStart bool
	// OnDemand makes the room stay in WAITING until [Room.Start] when
	// Schedule.StartTime is zero, and otherwise start in SEATING. The room has
	// no no-show check, and SEATING ends early once every interviewee who was
	// in the room when it began, or at least one, sits.
	OnDemand bool
	// EarlyFinishAfter is how long after Schedule.StartTime an interviewer may
	// first end INTERVIEWING; zero allows it at any time.
	EarlyFinishAfter time.Duration
	// OnStageChange is called on the room goroutine whenever the interview
	// enters a stage. It must not block.
	OnStageChange func(ctx context.Context, stage string)
	// OnFinish is called on the room goroutine when the interview enters
	// FINISHED. It must not block.
	OnFinish func(ctx context.Context, finishTime time.Time)
	// OnCancel is called on the room goroutine when the interview enters
	// CANCELED. It must not block.
	OnCancel func(ctx context.Context, reason CancelReason, cancelTime time.Time)
	// SaveQuestion saves a question and returns its ID. It may block but must
	// return in bounded time: the room calls it on its own goroutine, one
	// question at a time, shares the question once it returns, and does not
	// wait for it on [Room.Close]. It returns an error wrapping
	// [ErrInvalidQuestion] if the text is invalid. A nil SaveQuestion shares
	// questions without saving them.
	SaveQuestion func(ctx context.Context, q Question) (questionID string, err error)
}

// Room runs the interview stage of one interview room. All methods return
// without blocking and are applied one at a time in the order they are called.
// Join, Start, Receive, Leave, Dropout, and ReleaseNoShowCheck keep using ctx
// after they return, so callers should pass a context that outlives the call,
// such as one from [context.WithoutCancel].
type Room struct {
	send                 func(ctx context.Context, participantID string, msg []byte)
	schedule             Schedule
	expectedInterviewees int
	manualStart          bool
	onDemand             bool
	earlyFinishAfter     time.Duration
	onStageChange        func(ctx context.Context, stage string)
	onFinish             func(ctx context.Context, finishTime time.Time)
	onCancel             func(ctx context.Context, reason CancelReason, cancelTime time.Time)
	saveQuestion         func(ctx context.Context, q Question) (string, error)

	mu    sync.Mutex
	queue []func()
	busy  bool

	// The fields below are accessed only on the room goroutine.
	roles          map[string]string
	memberIDs      map[string]string
	saving         bool
	attended       map[string]string
	stage          string
	stageStart     time.Time
	stageEnd       time.Time
	seated         map[string]struct{}
	autoSeated     bool
	question       questionPayload
	cancelReason   CancelReason
	timer          *time.Timer
	timerGen       int
	noShowTimer    *time.Timer
	noShowTimerGen int
	noShowHolds    int
	noShowDue      bool
}

// NewRoom creates a [Room] that delivers outgoing interview.* messages
// through send. send must not block.
func NewRoom(send func(ctx context.Context, participantID string, msg []byte), opts Options) *Room {
	return &Room{
		send:                 send,
		schedule:             opts.Schedule,
		expectedInterviewees: opts.ExpectedInterviewees,
		manualStart:          opts.ManualStart,
		onDemand:             opts.OnDemand,
		earlyFinishAfter:     opts.EarlyFinishAfter,
		onStageChange:        opts.OnStageChange,
		onFinish:             opts.OnFinish,
		onCancel:             opts.OnCancel,
		saveQuestion:         opts.SaveQuestion,
		roles:                make(map[string]string),
		memberIDs:            make(map[string]string),
		attended:             make(map[string]string),
		seated:               make(map[string]struct{}),
	}
}

// Join registers participantID, the member memberID, with role and sends it
// the current interview.state. The first Join starts the interview.
func (r *Room) Join(ctx context.Context, participantID, memberID, role string) {
	r.post(func() { r.join(ctx, participantID, memberID, role) })
}

// Start moves an on-demand interview from WAITING to SEATING. startTime is when
// core started it, which Schedule.Duration counts from.
func (r *Room) Start(ctx context.Context, startTime time.Time) {
	r.post(func() {
		r.schedule.StartTime = startTime
		r.enter(ctx, stageSeating)
		r.broadcastState(ctx)
	})
}

// Attend records that participantID, with role, attended the interview. The
// no-show check counts only who attended. participantID may already have left.
func (r *Room) Attend(participantID, role string) {
	r.post(func() { r.attended[participantID] = role })
}

// Receive handles one serialized interview.* message from participantID.
func (r *Room) Receive(ctx context.Context, participantID string, data []byte) {
	r.post(func() { r.receive(ctx, participantID, data) })
}

// Leave removes participantID from the room.
func (r *Room) Leave(ctx context.Context, participantID string) {
	r.post(func() { r.leave(ctx, participantID) })
}

// Dropout permanently removes participantID after its grace period expires
// during SEATING or INTERVIEWING. In non-manual-start rooms, if either role
// has no remaining attended participants, the interview is canceled with
// ROLE_EMPTY.
func (r *Room) Dropout(ctx context.Context, participantID string) {
	r.post(func() { r.dropout(ctx, participantID) })
}

// HoldNoShowCheck delays the no-show check until every hold is released, so
// that a participant who completed the microphone check before the deadline is
// counted.
func (r *Room) HoldNoShowCheck() {
	r.post(func() { r.noShowHolds++ })
}

// ReleaseNoShowCheck ends one hold and runs a delayed no-show check once no
// hold remains.
func (r *Room) ReleaseNoShowCheck(ctx context.Context) {
	r.post(func() {
		r.noShowHolds--
		if r.noShowHolds == 0 && r.noShowDue {
			r.checkNoShow(ctx, r.noShowTimerGen)
		}
	})
}

// Close stops the stage and no-show timers. Call it when the interview room is removed or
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

func (r *Room) join(ctx context.Context, participantID, memberID, role string) {
	r.memberIDs[participantID] = memberID
	r.roles[participantID] = role
	var changed bool
	switch {
	case r.stage == "":
		waiting := r.manualStart || time.Now().Before(r.schedule.StartTime)
		if r.onDemand {
			// Core's clock may be ahead, so a start time in the future still
			// means that the interview has started.
			waiting = r.schedule.StartTime.IsZero()
		}
		first := stageSeating
		if waiting {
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
	var seatedInterviewees int
	for pid := range r.seated {
		if r.roles[pid] == roleInterviewee {
			seatedInterviewees++
		}
	}
	if seatedInterviewees >= r.expectedInterviewees {
		r.enter(ctx, stageInterviewing)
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
	// An interviewer ends INTERVIEWING early, and starts a manual-start room
	// from WAITING.
	allowed := r.stage == stageInterviewing || (r.manualStart && r.stage == stageWaiting)
	if !allowed {
		return &messageError{reason: reasonFailedPrecondition, cause: causeInvalidStage}
	}
	if r.stage == stageInterviewing && time.Since(r.schedule.StartTime) < r.earlyFinishAfter {
		return &messageError{reason: reasonFailedPrecondition, cause: causeTooEarlyToFinish}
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
	if r.stage != stageInterviewing {
		return &messageError{reason: reasonFailedPrecondition, cause: causeInvalidStage}
	}
	if r.roles[target] != roleInterviewee {
		return &messageError{reason: reasonFailedPrecondition, cause: causeInvalidTarget}
	}
	if r.saving {
		return &messageError{reason: reasonFailedPrecondition, cause: causeQuestionPending}
	}
	askTime := time.Now()
	q := questionPayload{
		TargetParticipantID:      target,
		InterviewerParticipantID: participantID,
		Text:                     text,
		AskTime:                  formatTime(askTime),
	}
	if r.saveQuestion == nil {
		r.share(ctx, q)
		return nil
	}
	r.saving = true
	toSave := Question{
		InterviewerMemberID: r.memberIDs[participantID],
		TargetMemberID:      r.memberIDs[target],
		Text:                text,
		AskTime:             askTime,
	}
	go func() {
		id, err := r.saveQuestion(ctx, toSave)
		r.post(func() {
			q.QuestionID = id
			r.questionSaved(ctx, q, err)
		})
	}()
	return nil
}

// questionSaved shares q if it was saved while the interview is still running,
// and otherwise tells the interviewer why it was not shared.
func (r *Room) questionSaved(ctx context.Context, q questionPayload, err error) {
	r.saving = false
	var msgErr *messageError
	switch {
	case errors.Is(err, ErrInvalidQuestion):
		msgErr = &messageError{reason: reasonInvalidMessage, cause: causeInvalidFieldValue, field: "/payload/text"}
	case err != nil:
		msgErr = &messageError{reason: reasonUnavailable, cause: causeCoreUnavailable}
	case r.stage != stageInterviewing:
		msgErr = &messageError{reason: reasonFailedPrecondition, cause: causeInvalidStage}
	default:
		r.share(ctx, q)
		return
	}
	r.sendMessage(ctx, q.InterviewerParticipantID, typeError, msgErr.payload())
}

// share makes q the current question and tells everyone.
func (r *Room) share(ctx context.Context, q questionPayload) {
	r.question = q
	r.broadcastState(ctx)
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

func (r *Room) dropout(ctx context.Context, participantID string) {
	delete(r.attended, participantID)
	delete(r.roles, participantID)
	var seatedChanged bool
	if r.stage == stageSeating {
		if _, ok := r.seated[participantID]; ok {
			delete(r.seated, participantID)
			seatedChanged = true
		}
	}
	if !r.manualStart && (r.stage == stageSeating || r.stage == stageInterviewing) {
		interviewers, interviewees := r.countAttendedRoles()
		if interviewers == 0 || interviewees == 0 {
			r.cancelReason = CancelReasonRoleEmpty
			r.enter(ctx, stageCanceled)
			r.broadcastState(ctx)
			return
		}
	}
	if seatedChanged {
		r.broadcastState(ctx)
	}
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
	r.question = questionPayload{}
	if r.onStageChange != nil {
		r.onStageChange(ctx, stage)
	}

	var d time.Duration
	switch stage {
	case stageWaiting:
		if r.manualStart || r.onDemand {
			return
		}
		d = r.schedule.StartTime.Sub(now)
		noShowTime := r.schedule.WaitingRoomOpenTime.Add(noShowDeadline)
		if noShowTime.Before(r.schedule.StartTime) {
			noShowGen := r.noShowTimerGen
			r.noShowTimer = time.AfterFunc(max(noShowTime.Sub(now), 0), func() {
				r.post(func() { r.checkNoShow(ctx, noShowGen) })
			})
		}
	case stageSeating:
		if r.manualStart {
			r.schedule.StartTime = now
		}
		d = seatingDuration
		var interviewees int
		for pid, role := range r.roles {
			switch role {
			case roleInterviewer:
				r.seated[pid] = struct{}{}
			case roleInterviewee:
				interviewees++
			}
		}
		if r.onDemand {
			r.expectedInterviewees = max(interviewees, 1)
		}
	case stageInterviewing:
		d = max(r.schedule.StartTime.Add(r.schedule.Duration).Sub(now), 0)
	case stageFinished:
		if r.onFinish != nil {
			r.onFinish(ctx, now)
		}
		return
	case stageCanceled:
		if r.onCancel != nil {
			r.onCancel(ctx, r.cancelReason, now)
		}
		return
	}
	r.stageEnd = now.Add(d)
	gen := r.timerGen
	r.timer = time.AfterFunc(d, func() {
		r.post(func() { r.expire(ctx, gen) })
	})
}

func (r *Room) checkNoShow(ctx context.Context, gen int) {
	if gen != r.noShowTimerGen {
		return
	}
	if r.noShowHolds > 0 {
		r.noShowDue = true
		return
	}
	r.noShowDue = false
	interviewers, interviewees := r.countAttendedRoles()
	if interviewers == 0 || interviewees == 0 || interviewers+interviewees < 3 {
		r.cancelReason = CancelReasonInsufficientParticipants
		r.enter(ctx, stageCanceled)
		r.broadcastState(ctx)
		return
	}
	r.expectedInterviewees = interviewees
}

func (r *Room) countAttendedRoles() (interviewers, interviewees int) {
	for _, role := range r.attended {
		switch role {
		case roleInterviewer:
			interviewers++
		case roleInterviewee:
			interviewees++
		}
	}
	return interviewers, interviewees
}

// stopTimer stops the stage and no-show timers and invalidates callbacks that
// have already fired.
func (r *Room) stopTimer() {
	if r.timer != nil {
		r.timer.Stop()
		r.timer = nil
	}
	r.timerGen++
	if r.noShowTimer != nil {
		r.noShowTimer.Stop()
		r.noShowTimer = nil
	}
	r.noShowTimerGen++
	r.noShowDue = false
}

func (r *Room) state() statePayload {
	p := statePayload{
		Stage:                r.stage,
		ServerTime:           formatTime(time.Now()),
		StageStartTime:       formatTime(r.stageStart),
		SeatedParticipantIDs: slices.Sorted(maps.Keys(r.seated)),
		AutoSeated:           r.autoSeated,
		CurrentQuestion:      r.question,
		CancelReason:         r.cancelReason,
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
	data := marshal(typeState, r.state())
	for _, pid := range slices.Sorted(maps.Keys(r.roles)) {
		r.send(ctx, pid, data)
	}
}

func (r *Room) sendMessage(ctx context.Context, participantID, typ string, payload any) {
	r.send(ctx, participantID, marshal(typ, payload))
}

func marshal(typ string, payload any) []byte {
	// Every string in the payloads is valid UTF-8: the interview room has
	// already validated the client's message, and the rest comes from the
	// server. So json.Marshal cannot fail.
	data, _ := json.Marshal(serverEnvelope{Type: typ, Payload: payload}, json.Deterministic(true))
	return data
}
