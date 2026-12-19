// Package room manages interview rooms, WebSocket sessions, and message routing.
package room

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
)

var (
	// ErrNotOpen reports that the interview of a room was canceled.
	ErrNotOpen = errors.New("room is not open")
	// ErrNotFound reports that no interview has the requested ID.
	ErrNotFound = errors.New("interview not found")
)

// Role is a participant's role in an interview room.
type Role string

// Participant roles in an interview room.
const (
	RoleInterviewer Role = "INTERVIEWER"
	RoleInterviewee Role = "INTERVIEWEE"
)

// State is a participant's connection state in an interview room.
type State string

// Participant connection states in an interview room.
const (
	StateConnected    State = "CONNECTED"
	StateReconnecting State = "RECONNECTING"
)

// Member is a reserved participant returned by core for an interview room.
type Member struct {
	MemberID string
	Nickname string
	Role     Role
	Avatar   string
}

// Schedule is the timetable of an interview that core reserved.
type Schedule struct {
	// WaitingRoomOpenTime is when the waiting room opens.
	WaitingRoomOpenTime time.Time
	// StartTime is when seating begins.
	StartTime time.Time
	// Duration is how long the interview lasts, counted from StartTime.
	Duration time.Duration
}

// Reservation is what core reserved for an interview room.
type Reservation struct {
	Members  []Member
	Schedule Schedule
}

// ReservationStore returns the reservation of an interview room. It returns
// [ErrNotOpen] if the interview was canceled, and
// [ErrNotFound] if no interview has the ID. Rooms load their reservations
// concurrently, so implementations must be safe for simultaneous use by
// multiple goroutines.
type ReservationStore interface {
	Reservation(ctx context.Context, interviewID string) (Reservation, error)
}

// AttendanceRecorder records a participant's first attendance in an interview
// room. It returns [ErrNotOpen] if the interview is already canceled or
// finished, and [ErrNotFound] if the interview or reservation does not exist.
// Rooms record attendance concurrently, so implementations must be safe for
// simultaneous use by multiple goroutines.
type AttendanceRecorder interface {
	RecordAttendance(ctx context.Context, interviewID, memberID string, attendTime time.Time) error
}

// DropoutReporter reports that a participant's grace period expired during
// SEATING or INTERVIEWING. Rooms report dropouts concurrently, so
// implementations must be safe for simultaneous use by multiple goroutines.
type DropoutReporter interface {
	ReportDropout(ctx context.Context, interviewID, memberID string, dropoutTime time.Time) error
}

// VoiceRoom handles voice.* signaling messages for one interview room.
type VoiceRoom interface {
	// Receive handles a serialized voice.* message from participantID without blocking.
	Receive(ctx context.Context, participantID string, data []byte)
	// Leave removes participantID from voice signaling and closes its media connection.
	Leave(ctx context.Context, participantID string)
	// Disconnect notifies voice signaling that participantID's WebSocket was lost.
	Disconnect(ctx context.Context, participantID string)
	// Reconnect notifies voice signaling that participantID's WebSocket is back.
	Reconnect(ctx context.Context, participantID string)
	// SetGroups replaces the room's participant subscription groups without
	// blocking. Participants with the same non-empty group subscribe to each
	// other; participants with an empty group subscribe to no one. SetGroups
	// only adds new subscriptions (monotonic expansion) and does not remove
	// existing ones.
	SetGroups(ctx context.Context, groups map[string]string)
	// Close closes every media connection and returns after they are closed,
	// even if ctx is cancelled, when the server shuts down.
	Close(ctx context.Context)
}

// VoiceRoomFactory creates a [VoiceRoom] for a new interview room. send
// delivers a serialized voice.* message to participantID without blocking.
type VoiceRoomFactory func(send func(ctx context.Context, participantID string, msg []byte)) VoiceRoom

// SpaceRoom handles space.* avatar synchronization messages for one interview room.
// The interview room calls its methods one at a time from the room goroutine.
type SpaceRoom interface {
	// Join registers participantID and sends the current avatar snapshot without blocking.
	Join(ctx context.Context, participantID string)
	// Receive handles a serialized space.* message from participantID without blocking.
	Receive(ctx context.Context, participantID string, data []byte)
	// Leave removes participantID's avatar state.
	Leave(ctx context.Context, participantID string)
}

// SpaceRoomFactory creates a [SpaceRoom] for a new interview room. send
// delivers a serialized space.* message to participantID without blocking.
type SpaceRoomFactory func(send func(ctx context.Context, participantID string, msg []byte)) SpaceRoom

// InterviewRoom runs the interview stage of one interview room.
type InterviewRoom interface {
	// Join registers participantID with role and sends the current stage
	// snapshot without blocking.
	Join(ctx context.Context, participantID, role string)
	// Receive handles a serialized interview.* message from participantID without blocking.
	Receive(ctx context.Context, participantID string, data []byte)
	// Leave removes participantID from the interview stage without blocking.
	Leave(ctx context.Context, participantID string)
	// Dropout permanently removes participantID after its grace period expires
	// during SEATING or INTERVIEWING without blocking.
	Dropout(ctx context.Context, participantID string)
	// Close stops the interview stage timers without blocking when the
	// interview room is removed.
	Close()
}

// InterviewRoomFactory creates an [InterviewRoom] once the reservation of the
// interview room with interviewID is loaded. send delivers a serialized
// interview.* message to participantID without blocking, and onStageChange
// notifies the room whenever the interview enters a stage without blocking.
type InterviewRoomFactory func(send func(ctx context.Context, participantID string, msg []byte), onStageChange func(ctx context.Context, stage string), interviewID string, reservation Reservation) InterviewRoom

const (
	stageWaiting      = "WAITING"
	stageSeating      = "SEATING"
	stageInterviewing = "INTERVIEWING"
	stageFinished     = "FINISHED"
	stageCanceled     = "CANCELED"
)

const (
	voiceGroupInterviewer = "interviewer"
	voiceGroupAll         = "all"
)

const (
	defaultGracePeriod        = 5 * time.Minute
	defaultReservationTimeout = 5 * time.Second
	noShowDeadline            = 10 * time.Minute
)

const (
	closeNormal        = 1000
	closeGoingAway     = 1001
	closeTryAgainLater = 1013
	closeForbidden     = 4003
	closeReplaced      = 4009
	closeNoShow        = 4010
	closeRoomNotOpen   = 4012
)

const (
	typeJoin         = "room.join"
	typeLeave        = "room.leave"
	typeSetReady     = "room.setReady"
	typeJoined       = "room.joined"
	typeParticipants = "room.participants"
	typeError        = "room.error"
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

// conn is a client WebSocket connection seen by a room. Its methods must not
// block because the room goroutine calls them.
type conn interface {
	send(msg []byte)
	close(code int, reason string)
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
	ParticipantID string `json:"participantId"`
	Nickname      string `json:"nickname"`
	Role          Role   `json:"role"`
	Avatar        string `json:"avatar"`
	State         State  `json:"state"`
	Ready         bool   `json:"ready"`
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

func parseSetReady(payload jsontext.Value) (bool, *parseError) {
	// A bool cannot tell a missing field from false.
	var p struct {
		Ready *bool `json:"ready"`
	}
	if err := json.Unmarshal(payload, &p); err != nil {
		return false, unmarshalError(err, "/payload")
	}
	if p.Ready == nil {
		return false, &parseError{cause: causeMissingField, field: "/payload/ready"}
	}
	return *p.Ready, nil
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

type sessionState int

const (
	sessionUnjoined sessionState = iota
	sessionJoining
	sessionJoined
)

// session handles messages from one authenticated connection.
type session struct {
	hub      *hub
	memberID string
	conn     conn

	mu    sync.Mutex
	state sessionState
	room  *room
}

func (h *hub) newSession(memberID string, c conn) *session {
	return &session{
		hub:      h,
		memberID: memberID,
		conn:     c,
	}
}

// handleMessage processes one client message from the connection's read loop.
func (s *session) handleMessage(ctx context.Context, data []byte) {
	typ, payload, parseErr := parseEnvelope(data)
	if parseErr != nil {
		s.sendError(parseErr)
		return
	}
	switch typ {
	case typeJoin:
		s.handleJoin(ctx, payload)
	case typeLeave:
		s.handleLeave(ctx)
	case typeSetReady:
		s.handleSetReady(payload)
	default:
		if strings.HasPrefix(typ, "voice.") && s.hub.newVoiceRoom != nil {
			s.handleVoice(ctx, data)
			return
		}
		if strings.HasPrefix(typ, "space.") && s.hub.newSpaceRoom != nil {
			s.handleSpace(ctx, data)
			return
		}
		if strings.HasPrefix(typ, "interview.") && s.hub.newInterviewRoom != nil {
			s.handleInterview(ctx, data)
			return
		}
		s.sendError(&parseError{cause: causeUnknownType, field: "/type"})
	}
}

func (s *session) handleVoice(ctx context.Context, data []byte) {
	s.mu.Lock()
	if s.state != sessionJoined {
		s.mu.Unlock()
		s.sendError(&parseError{cause: causeNotJoined})
		return
	}
	r := s.room
	s.mu.Unlock()

	voiceCtx := context.WithoutCancel(ctx)
	r.post(func() { r.handleVoiceMessage(voiceCtx, s.memberID, s.conn, data) })
}

func (s *session) handleSpace(ctx context.Context, data []byte) {
	s.mu.Lock()
	if s.state != sessionJoined {
		s.mu.Unlock()
		s.sendError(&parseError{cause: causeNotJoined})
		return
	}
	r := s.room
	s.mu.Unlock()

	spaceCtx := context.WithoutCancel(ctx)
	r.post(func() { r.handleSpaceMessage(spaceCtx, s.memberID, s.conn, data) })
}

func (s *session) handleInterview(ctx context.Context, data []byte) {
	s.mu.Lock()
	if s.state != sessionJoined {
		s.mu.Unlock()
		s.sendError(&parseError{cause: causeNotJoined})
		return
	}
	r := s.room
	s.mu.Unlock()

	interviewCtx := context.WithoutCancel(ctx)
	r.post(func() { r.handleInterviewMessage(interviewCtx, s.memberID, s.conn, data) })
}

func (s *session) handleJoin(ctx context.Context, payload jsontext.Value) {
	s.mu.Lock()
	if s.state != sessionUnjoined {
		s.mu.Unlock()
		s.sendError(&parseError{cause: causeAlreadyJoined})
		return
	}
	interviewID, parseErr := parseJoin(payload)
	if parseErr != nil {
		s.mu.Unlock()
		s.sendError(parseErr)
		return
	}
	s.state = sessionJoining
	s.mu.Unlock()

	r := s.hub.join(ctx, interviewID, s)
	s.mu.Lock()
	s.room = r
	s.mu.Unlock()
}

func (s *session) handleLeave(ctx context.Context) {
	s.mu.Lock()
	if s.state != sessionJoined {
		s.mu.Unlock()
		s.sendError(&parseError{cause: causeNotJoined})
		return
	}
	r := s.room
	s.mu.Unlock()

	leaveCtx := context.WithoutCancel(ctx)
	r.post(func() { r.handleLeave(leaveCtx, s.memberID, s.conn) })
}

func (s *session) handleSetReady(payload jsontext.Value) {
	s.mu.Lock()
	if s.state != sessionJoined {
		s.mu.Unlock()
		s.sendError(&parseError{cause: causeNotJoined})
		return
	}
	r := s.room
	s.mu.Unlock()

	ready, parseErr := parseSetReady(payload)
	if parseErr != nil {
		s.sendError(parseErr)
		return
	}
	r.post(func() { r.handleSetReady(s.memberID, s.conn, ready) })
}

func (s *session) markJoined(r *room) {
	s.mu.Lock()
	s.state = sessionJoined
	s.room = r
	s.mu.Unlock()
}

// disconnect notifies the session's room that the connection closed.
func (s *session) disconnect(ctx context.Context) {
	s.mu.Lock()
	r := s.room
	s.mu.Unlock()
	if r == nil {
		return
	}
	discCtx := context.WithoutCancel(ctx)
	r.post(func() { r.handleDisconnect(discCtx, s.memberID, s.conn) })
}

func (s *session) sendError(e *parseError) {
	s.conn.send(marshalServerMessage(typeError, e.payload()))
}

// hub owns the map of active interview rooms.
// Lock order: hub.mu -> room.mu.
type hub struct {
	store              ReservationStore
	attendanceRecorder AttendanceRecorder
	dropoutReporter    DropoutReporter
	demoInterviewIDs   []string
	newVoiceRoom       VoiceRoomFactory
	newSpaceRoom       SpaceRoomFactory
	newInterviewRoom   InterviewRoomFactory
	logger             *slog.Logger
	gracePeriod        time.Duration
	reservationTimeout time.Duration
	shutdownOnce       sync.Once
	shutdownCh         chan struct{}

	mu           sync.Mutex
	rooms        map[string]*room
	coreWG       sync.WaitGroup
	voiceCloseWG sync.WaitGroup
}

func newHub(store ReservationStore, logger *slog.Logger) *hub {
	return &hub{
		store:              store,
		logger:             logger,
		gracePeriod:        defaultGracePeriod,
		reservationTimeout: defaultReservationTimeout,
		shutdownCh:         make(chan struct{}),
		rooms:              make(map[string]*room),
	}
}

func (h *hub) isDemo(interviewID string) bool {
	return slices.Contains(h.demoInterviewIDs, interviewID)
}

// callCore runs fn on its own goroutine with a context that expires after
// reservationTimeout or when the hub shuts down. shutdown waits for fn to
// return.
func (h *hub) callCore(ctx context.Context, fn func(callCtx context.Context)) {
	h.coreWG.Go(func() {
		callCtx, cancel := context.WithTimeout(ctx, h.reservationTimeout)
		defer cancel()
		done := make(chan struct{})
		watcherDone := make(chan struct{})
		go func() {
			defer close(watcherDone)
			select {
			case <-h.shutdownCh:
				cancel()
			case <-done:
			}
		}()
		fn(callCtx)
		close(done)
		<-watcherDone
	})
}

func (h *hub) recordAttendance(ctx context.Context, r *room, memberID string, attendTime time.Time) {
	h.callCore(ctx, func(callCtx context.Context) {
		err := h.attendanceRecorder.RecordAttendance(callCtx, r.interviewID, memberID, attendTime)
		r.post(func() { r.handleAttendanceRecorded(ctx, memberID, err) })
	})
}

func (h *hub) reportDropout(ctx context.Context, r *room, memberID string, dropoutTime time.Time) {
	h.callCore(ctx, func(callCtx context.Context) {
		if err := h.dropoutReporter.ReportDropout(callCtx, r.interviewID, memberID, dropoutTime); err != nil {
			r.logger.WarnContext(ctx, "report dropout failed", "memberId", memberID, "err", err)
		}
	})
}

func (h *hub) join(ctx context.Context, interviewID string, s *session) *room {
	joinCtx := context.WithoutCancel(ctx)
	h.mu.Lock()
	r, ok := h.rooms[interviewID]
	var created bool
	if !ok {
		r = newRoom(h, interviewID)
		h.rooms[interviewID] = r
		created = true
	}
	// Post while holding h.mu so removeIfEmpty cannot delete r before the join
	// is queued.
	r.post(func() { r.handleJoin(joinCtx, s) })
	h.mu.Unlock()

	if created {
		// fetchReservation exits within reservationTimeout.
		go h.fetchReservation(joinCtx, r, interviewID)
	}
	return r
}

func (h *hub) fetchReservation(ctx context.Context, r *room, interviewID string) {
	fetchCtx, cancel := context.WithTimeout(ctx, h.reservationTimeout)
	defer cancel()
	res, err := h.store.Reservation(fetchCtx, interviewID)
	r.post(func() { r.handleReservationLoaded(ctx, res, err) })
}

// removeRoom unconditionally removes r from h.rooms if it is still registered.
func (h *hub) removeRoom(r *room) {
	h.mu.Lock()
	if h.rooms[r.interviewID] == r {
		delete(h.rooms, r.interviewID)
	}
	h.mu.Unlock()
}

// removeIfEmpty deletes r from h.rooms if r is still registered and has no
// pending work in its queue. It reports whether r was deleted. The caller must
// have seen r empty on the room goroutine.
func (h *hub) removeIfEmpty(r *room) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.rooms[r.interviewID] != r {
		return false
	}
	r.mu.Lock()
	hasWork := len(r.queue) > 0
	r.mu.Unlock()
	if hasWork {
		return false
	}
	delete(h.rooms, r.interviewID)
	return true
}

// shutdown cancels all grace timers and clears active rooms when the server
// shuts down.
func (h *hub) shutdown(ctx context.Context) {
	h.mu.Lock()
	rooms := make([]*room, 0, len(h.rooms))
	for _, r := range h.rooms {
		rooms = append(rooms, r)
	}
	clear(h.rooms)
	h.mu.Unlock()

	var wg sync.WaitGroup
	for _, r := range rooms {
		wg.Add(1)
		r.post(func() {
			defer wg.Done()
			r.shutdown(ctx)
		})
	}
	wg.Wait()
	h.shutdownOnce.Do(func() { close(h.shutdownCh) })
	h.coreWG.Wait()
	h.voiceCloseWG.Wait()
}

// room runs the state of one interview room on a single goroutine.
type room struct {
	hub         *hub
	interviewID string
	logger      *slog.Logger

	mu    sync.Mutex
	queue []func()
	busy  bool

	// The fields below are accessed only on the room goroutine.
	closed        bool
	loading       bool
	loadErrCode   int
	loadErrReason string
	pendingJoins  []*session
	schedule      Schedule
	members       map[string]Member
	attended      map[string]bool
	droppedOut    map[string]bool
	attending     map[string][]*session
	awayTimers    map[string]*time.Timer
	awayGen       map[string]int
	memberToPID   map[string]string
	pidToMember   map[string]string
	nextPID       int
	nextSeq       int
	participants  map[string]*participant
	stage         string
	voice         VoiceRoom
	space         SpaceRoom
	interview     InterviewRoom
}

type participant struct {
	pid           string
	seq           int
	member        Member
	state         State
	ready         bool
	conn          conn
	disconnectGen int
	graceTimer    *time.Timer
}

func newRoom(h *hub, interviewID string) *room {
	return &room{
		hub:          h,
		interviewID:  interviewID,
		logger:       h.logger.With("interviewId", interviewID),
		loading:      true,
		members:      make(map[string]Member),
		attended:     make(map[string]bool),
		droppedOut:   make(map[string]bool),
		attending:    make(map[string][]*session),
		awayTimers:   make(map[string]*time.Timer),
		awayGen:      make(map[string]int),
		memberToPID:  make(map[string]string),
		pidToMember:  make(map[string]string),
		participants: make(map[string]*participant),
	}
}

func (r *room) sendToParticipant(_ context.Context, participantID string, msg []byte) {
	r.post(func() {
		memberID, ok := r.pidToMember[participantID]
		if !ok {
			return
		}
		p, ok := r.participants[memberID]
		if !ok || p.state != StateConnected {
			return
		}
		p.conn.send(msg)
	})
}

func (r *room) handleVoiceMessage(ctx context.Context, memberID string, c conn, data []byte) {
	if r.voice == nil {
		return
	}
	p, ok := r.participants[memberID]
	if !ok || p.conn != c {
		return
	}
	r.voice.Receive(ctx, p.pid, data)
}

func (r *room) onStageChange(ctx context.Context, stage string) {
	stageCtx := context.WithoutCancel(ctx)
	r.post(func() { r.handleStageChange(stageCtx, stage) })
}

func (r *room) isTerminalStage() bool {
	return r.stage == stageFinished || r.stage == stageCanceled
}

func (r *room) isDropoutActive() bool {
	return !r.hub.isDemo(r.interviewID) && (r.stage == stageSeating || r.stage == stageInterviewing)
}

// keepAlive reports whether the room must stay registered even when it is
// empty. Removing it would lose who attended, which the no-show check and later
// joins depend on. The interview always reaches a terminal stage, so the room
// is removed eventually.
func (r *room) keepAlive() bool {
	return r.interview != nil && !r.hub.isDemo(r.interviewID) && !r.isTerminalStage() && len(r.attended) > 0
}

func (r *room) handleStageChange(ctx context.Context, stage string) {
	r.stage = stage
	if r.isTerminalStage() {
		r.stopAllGraceTimers()
		if r.voice != nil {
			v := r.voice
			r.voice = nil
			r.hub.voiceCloseWG.Go(func() {
				v.Close(ctx)
			})
		}
		var removed bool
		for memberID, p := range r.participants {
			if p.state == StateReconnecting {
				delete(r.participants, memberID)
				if r.space != nil {
					r.space.Leave(ctx, p.pid)
				}
				r.interview.Leave(ctx, p.pid)
				removed = true
			}
		}
		if removed {
			r.broadcastParticipants()
		}
		return
	}
	if stage == stageSeating && !r.hub.isDemo(r.interviewID) {
		r.startSeatingGraceTimers(ctx)
	}
	if r.voice != nil {
		r.syncVoiceGroups(ctx)
	}
}

func (r *room) startSeatingGraceTimers(ctx context.Context) {
	for memberID := range r.attended {
		if p, ok := r.participants[memberID]; ok {
			if p.state == StateConnected {
				continue
			}
			p.graceTimer.Stop()
			p.disconnectGen++
			gen := p.disconnectGen
			timerCtx := context.WithoutCancel(ctx)
			p.graceTimer = time.AfterFunc(r.hub.gracePeriod, func() {
				r.post(func() { r.handleGraceExpired(timerCtx, memberID, gen) })
			})
			continue
		}
		r.startAwayTimer(ctx, memberID)
	}
}

func (r *room) startAwayTimer(ctx context.Context, memberID string) {
	r.stopAwayTimer(memberID)
	gen := r.awayGen[memberID]
	timerCtx := context.WithoutCancel(ctx)
	r.awayTimers[memberID] = time.AfterFunc(r.hub.gracePeriod, func() {
		r.post(func() { r.handleAwayExpired(timerCtx, memberID, gen) })
	})
}

// stopAwayTimer stops memberID's away timer, if any, and invalidates a callback
// that has already fired.
func (r *room) stopAwayTimer(memberID string) {
	if t, ok := r.awayTimers[memberID]; ok {
		t.Stop()
		delete(r.awayTimers, memberID)
	}
	r.awayGen[memberID]++
}

func (r *room) stopAllGraceTimers() {
	for _, p := range r.participants {
		if p.graceTimer != nil {
			p.graceTimer.Stop()
			p.graceTimer = nil
		}
		p.disconnectGen++
	}
	for memberID, t := range r.awayTimers {
		t.Stop()
		delete(r.awayTimers, memberID)
		r.awayGen[memberID]++
	}
}

func (r *room) syncVoiceGroups(ctx context.Context) {
	groups := make(map[string]string, len(r.participants))
	for _, p := range r.participants {
		groups[p.pid] = r.voiceGroup(p.member.Role)
	}
	r.voice.SetGroups(ctx, groups)
}

func (r *room) voiceGroup(role Role) string {
	if r.stage == stageWaiting {
		if role == RoleInterviewer {
			return voiceGroupInterviewer
		}
		return ""
	}
	return voiceGroupAll
}

func (r *room) handleSpaceMessage(ctx context.Context, memberID string, c conn, data []byte) {
	p, ok := r.participants[memberID]
	if !ok || p.conn != c {
		return
	}
	r.space.Receive(ctx, p.pid, data)
}

func (r *room) handleInterviewMessage(ctx context.Context, memberID string, c conn, data []byte) {
	p, ok := r.participants[memberID]
	if !ok || p.conn != c {
		return
	}
	r.interview.Receive(ctx, p.pid, data)
}

func (r *room) post(f func()) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.queue = append(r.queue, f)
	if !r.busy {
		r.busy = true
		go r.run()
	}
}

// run processes the queue until it is empty. When the queue drains with no
// participants left, run removes the room from the hub unless keepAlive holds
// it. The hub also keeps the room if new work arrived in the meantime.
func (r *room) run() {
	for {
		r.mu.Lock()
		if len(r.queue) == 0 {
			if !r.loading && len(r.participants) == 0 && len(r.attending) == 0 && !r.keepAlive() {
				// removeIfEmpty takes hub.mu, which comes before room.mu.
				r.mu.Unlock()
				if r.hub.removeIfEmpty(r) && r.interview != nil {
					r.interview.Close()
				}
				r.mu.Lock()
			}
			if len(r.queue) == 0 {
				r.queue = nil
				r.busy = false
				r.mu.Unlock()
				return
			}
		}
		f := r.queue[0]
		r.queue[0] = nil
		r.queue = r.queue[1:]
		r.mu.Unlock()
		f()
	}
}

func (r *room) handleJoin(ctx context.Context, s *session) {
	if r.loading {
		r.pendingJoins = append(r.pendingJoins, s)
		return
	}
	if r.loadErrCode != 0 {
		s.conn.close(r.loadErrCode, r.loadErrReason)
		return
	}
	r.applyJoin(ctx, s)
}

func coreErrorCloseCode(err error) (int, string) {
	switch {
	case errors.Is(err, ErrNotOpen):
		return closeRoomNotOpen, "ROOM_NOT_OPEN"
	case errors.Is(err, ErrNotFound):
		return closeForbidden, "FORBIDDEN"
	default:
		return closeTryAgainLater, "Try Again Later"
	}
}

func (r *room) handleReservationLoaded(ctx context.Context, res Reservation, err error) {
	r.loading = false
	pending := r.pendingJoins
	r.pendingJoins = nil

	if err != nil {
		code, reason := coreErrorCloseCode(err)
		r.loadErrCode = code
		r.loadErrReason = reason
		r.hub.removeRoom(r)
		r.logger.WarnContext(ctx, "load reservation failed", "err", err)
		for _, s := range pending {
			s.conn.close(code, reason)
		}
		return
	}

	r.schedule = res.Schedule
	for _, m := range res.Members {
		r.members[m.MemberID] = m
	}
	if r.hub.newVoiceRoom != nil {
		r.voice = r.hub.newVoiceRoom(r.sendToParticipant)
	}
	if r.hub.newSpaceRoom != nil {
		r.space = r.hub.newSpaceRoom(r.sendToParticipant)
	}
	if r.hub.newInterviewRoom != nil {
		r.interview = r.hub.newInterviewRoom(r.sendToParticipant, r.onStageChange, r.interviewID, res)
	}
	for _, s := range pending {
		r.applyJoin(ctx, s)
	}
}

func (r *room) applyJoin(ctx context.Context, s *session) {
	member, ok := r.members[s.memberID]
	if !ok {
		s.conn.close(closeForbidden, "FORBIDDEN")
		return
	}

	now := time.Now()
	demo := r.hub.isDemo(r.interviewID)
	if r.isTerminalStage() {
		s.conn.close(closeRoomNotOpen, "ROOM_NOT_OPEN")
		return
	}
	if !demo {
		if !r.schedule.WaitingRoomOpenTime.IsZero() && now.Before(r.schedule.WaitingRoomOpenTime) {
			s.conn.close(closeRoomNotOpen, "ROOM_NOT_OPEN")
			return
		}
		if !r.schedule.StartTime.IsZero() && r.schedule.Duration > 0 && !now.Before(r.schedule.StartTime.Add(r.schedule.Duration)) {
			s.conn.close(closeRoomNotOpen, "ROOM_NOT_OPEN")
			return
		}
		if r.droppedOut[s.memberID] || (!r.schedule.WaitingRoomOpenTime.IsZero() && !r.attended[s.memberID] && !now.Before(r.schedule.WaitingRoomOpenTime.Add(noShowDeadline))) {
			s.conn.close(closeNoShow, "NO_SHOW")
			return
		}
		if r.hub.attendanceRecorder != nil && !r.attended[s.memberID] {
			if sessions, ok := r.attending[s.memberID]; ok {
				r.attending[s.memberID] = append(sessions, s)
				return
			}
			r.attending[s.memberID] = []*session{s}
			r.hub.recordAttendance(ctx, r, s.memberID, now)
			return
		}
	}

	r.completeJoin(ctx, s, member)
}

func (r *room) handleAttendanceRecorded(ctx context.Context, memberID string, err error) {
	if r.closed {
		return
	}
	sessions := r.attending[memberID]
	delete(r.attending, memberID)

	if err != nil {
		code, reason := coreErrorCloseCode(err)
		r.logger.WarnContext(ctx, "record attendance failed", "memberId", memberID, "err", err)
		for _, s := range sessions {
			s.conn.close(code, reason)
		}
		return
	}

	r.attended[memberID] = true
	if r.isTerminalStage() {
		for _, s := range sessions {
			s.conn.close(closeRoomNotOpen, "ROOM_NOT_OPEN")
		}
		return
	}
	member := r.members[memberID]
	if len(sessions) == 0 && r.interview != nil {
		// Every connection closed while the attendance was being recorded. The
		// interview still has to count the member and start its timers, or it
		// never ends and keepAlive holds the room forever.
		pid := r.assignPID(memberID)
		r.interview.Join(ctx, pid, string(member.Role))
		r.interview.Leave(ctx, pid)
		return
	}
	for _, s := range sessions {
		r.completeJoin(ctx, s, member)
	}
}

// assignPID returns memberID's participant ID, assigning one on first use.
func (r *room) assignPID(memberID string) string {
	pid, ok := r.memberToPID[memberID]
	if !ok {
		r.nextPID++
		pid = fmt.Sprintf("p%d", r.nextPID)
		r.memberToPID[memberID] = pid
		r.pidToMember[pid] = memberID
	}
	return pid
}

func (r *room) completeJoin(ctx context.Context, s *session, member Member) {
	r.attended[s.memberID] = true
	r.stopAwayTimer(s.memberID)

	pid := r.assignPID(s.memberID)

	var reconnected bool
	if existing, ok := r.participants[s.memberID]; ok {
		if existing.state == StateConnected {
			existing.conn.close(closeReplaced, "REPLACED")
		} else if existing.graceTimer != nil {
			existing.graceTimer.Stop()
			existing.graceTimer = nil
		}
		existing.state = StateConnected
		existing.conn = s.conn
		reconnected = true
	} else {
		r.nextSeq++
		r.participants[s.memberID] = &participant{
			pid:    pid,
			seq:    r.nextSeq,
			member: member,
			state:  StateConnected,
			conn:   s.conn,
		}
	}

	s.markJoined(r)
	s.conn.send(marshalServerMessage(typeJoined, joinedPayload{ParticipantID: pid}))
	r.broadcastParticipants()
	if r.voice != nil && (r.interview == nil || r.stage != "") {
		r.syncVoiceGroups(ctx)
	}
	if reconnected && r.voice != nil {
		r.voice.Reconnect(ctx, pid)
	}
	if r.space != nil {
		r.space.Join(ctx, pid)
	}
	if r.interview != nil {
		r.interview.Join(ctx, pid, string(member.Role))
	}
}

func (r *room) handleDisconnect(ctx context.Context, memberID string, c conn) {
	if r.loading {
		r.pendingJoins = slices.DeleteFunc(r.pendingJoins, func(s *session) bool {
			return s.conn == c
		})
		return
	}
	if sessions, ok := r.attending[memberID]; ok {
		r.attending[memberID] = slices.DeleteFunc(sessions, func(s *session) bool {
			return s.conn == c
		})
		return
	}
	p, ok := r.participants[memberID]
	if !ok || p.conn != c {
		return
	}
	if r.isTerminalStage() {
		delete(r.participants, memberID)
		if r.space != nil {
			r.space.Leave(ctx, p.pid)
		}
		r.interview.Leave(ctx, p.pid)
		r.broadcastParticipants()
		return
	}
	p.conn = nil
	p.state = StateReconnecting
	p.disconnectGen++
	gen := p.disconnectGen
	timerCtx := context.WithoutCancel(ctx)
	p.graceTimer = time.AfterFunc(r.hub.gracePeriod, func() {
		r.post(func() { r.handleGraceExpired(timerCtx, memberID, gen) })
	})
	if r.voice != nil {
		r.voice.Disconnect(ctx, p.pid)
	}
	r.broadcastParticipants()
}

func (r *room) handleGraceExpired(ctx context.Context, memberID string, gen int) {
	if r.closed || r.isTerminalStage() {
		return
	}
	p, ok := r.participants[memberID]
	if !ok || p.state != StateReconnecting || p.disconnectGen != gen {
		return
	}
	delete(r.participants, memberID)
	if r.voice != nil {
		r.voice.Leave(ctx, p.pid)
	}
	if r.space != nil {
		r.space.Leave(ctx, p.pid)
	}
	if r.isDropoutActive() {
		r.confirmDropout(ctx, memberID, p.pid)
	} else if r.interview != nil {
		r.interview.Leave(ctx, p.pid)
	}
	r.broadcastParticipants()
}

func (r *room) handleAwayExpired(ctx context.Context, memberID string, gen int) {
	if r.closed || r.isTerminalStage() || r.awayGen[memberID] != gen {
		return
	}
	delete(r.awayTimers, memberID)
	r.confirmDropout(ctx, memberID, r.memberToPID[memberID])
}

func (r *room) confirmDropout(ctx context.Context, memberID, pid string) {
	r.droppedOut[memberID] = true
	if r.hub.dropoutReporter != nil {
		r.hub.reportDropout(ctx, r, memberID, time.Now())
	}
	r.interview.Dropout(ctx, pid)
}

func (r *room) handleLeave(ctx context.Context, memberID string, c conn) {
	p, ok := r.participants[memberID]
	if !ok || p.conn != c {
		return
	}
	delete(r.participants, memberID)
	if r.voice != nil {
		r.voice.Leave(ctx, p.pid)
	}
	if r.space != nil {
		r.space.Leave(ctx, p.pid)
	}
	if r.interview != nil {
		r.interview.Leave(ctx, p.pid)
	}
	if r.isDropoutActive() {
		r.startAwayTimer(ctx, memberID)
	}
	c.close(closeNormal, "")
	r.broadcastParticipants()
}

func (r *room) handleSetReady(memberID string, c conn, ready bool) {
	p, ok := r.participants[memberID]
	if !ok || p.conn != c || p.ready == ready {
		return
	}
	p.ready = ready
	r.broadcastParticipants()
}

func (r *room) broadcastParticipants() {
	list := make([]*participant, 0, len(r.participants))
	for _, p := range r.participants {
		list = append(list, p)
	}
	slices.SortFunc(list, func(a, b *participant) int {
		return cmp.Compare(a.seq, b.seq)
	})
	payload := participantsPayload{
		Participants: make([]participantPayload, 0, len(list)),
	}
	for _, p := range list {
		payload.Participants = append(payload.Participants, participantPayload{
			ParticipantID: p.pid,
			Nickname:      p.member.Nickname,
			Role:          p.member.Role,
			Avatar:        p.member.Avatar,
			State:         p.state,
			Ready:         p.ready,
		})
	}
	data := marshalServerMessage(typeParticipants, payload)
	for _, p := range list {
		if p.state == StateConnected {
			p.conn.send(data)
		}
	}
}

func (r *room) shutdown(ctx context.Context) {
	r.closed = true
	r.pendingJoins = nil
	clear(r.attending)
	r.stopAllGraceTimers()
	clear(r.participants)
	if r.voice != nil {
		r.voice.Close(ctx)
	}
	if r.interview != nil {
		r.interview.Close()
	}
}
