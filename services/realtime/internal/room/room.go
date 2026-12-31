// Package room manages interview rooms, WebSocket sessions, and message routing.
package room

import (
	"cmp"
	"context"
	"encoding/json/jsontext"
	"errors"
	"fmt"
	"log/slog"
	"slices"
	"strings"
	"sync"
	"time"

	"github.com/coder/websocket"
)

var (
	// ErrNotOpen reports that the interview of a room was canceled or has
	// finished.
	ErrNotOpen = errors.New("room is not open")
	// ErrNotFound reports that no interview or reservation matches the request.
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
	MemberID         string
	Nickname         string
	Role             Role
	Avatar           string
	CareerLevel      string
	IntervieweeCount int
	InterviewerCount int
}

// Schedule is the timetable of an interview that core reserved.
type Schedule struct {
	// WaitingRoomOpenTime is when the waiting room opens.
	WaitingRoomOpenTime time.Time
	// StartTime is when seating begins. It is zero for an on-demand interview
	// that has not started.
	StartTime time.Time
	// Duration is how long the interview lasts, counted from StartTime.
	Duration time.Duration
}

// Reservation is what core reserved for an interview room.
type Reservation struct {
	Members  []Member
	Schedule Schedule
	// OnDemand reports that an admin starts the interview. Its members can
	// change until then.
	OnDemand bool
}

// ReservationStore returns the reservation of an interview room. It returns
// [ErrNotOpen] if the interview is already canceled or finished, and
// [ErrNotFound] if no interview has the ID. Rooms load their reservations
// concurrently, so implementations must be safe for simultaneous use by
// multiple goroutines.
type ReservationStore interface {
	Reservation(ctx context.Context, interviewID string) (Reservation, error)
}

// AttendanceRecorder records a participant's attendance in an interview room.
// It returns [ErrNotOpen] if the interview is already canceled or finished, and
// [ErrNotFound] if the interview or reservation does not exist.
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
	// Join registers participantID, the member memberID, with role and sends the current stage
	// snapshot without blocking.
	Join(ctx context.Context, participantID, memberID, role string)
	// Receive handles a serialized interview.* message from participantID without blocking.
	Receive(ctx context.Context, participantID string, data []byte)
	// Leave removes participantID from the interview stage without blocking.
	Leave(ctx context.Context, participantID string)
	// Dropout permanently removes participantID after its grace period expires
	// during SEATING or INTERVIEWING without blocking.
	Dropout(ctx context.Context, participantID string)
	// Start moves an on-demand interview from WAITING to SEATING without
	// blocking. startTime is when core started it.
	Start(ctx context.Context, startTime time.Time)
	// Attend records that participantID, with role, attended the interview,
	// without blocking. participantID may already have left.
	Attend(participantID, role string)
	// HoldNoShowCheck delays the no-show check while a participant's
	// attendance is being recorded, without blocking.
	HoldNoShowCheck()
	// ReleaseNoShowCheck ends one hold without blocking. The caller calls
	// Attend first if the attendance was recorded.
	ReleaseNoShowCheck(ctx context.Context)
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
	defaultGracePeriod = 5 * time.Minute
	defaultCoreTimeout = 5 * time.Second
	// noShowDeadline must equal the constant of the same name in package
	// interview, which cancels an interview with too few participants.
	noShowDeadline = 10 * time.Minute
	// refreshInterval is the pause between two reservation loads of an
	// on-demand interview that has not started.
	refreshInterval = 2 * time.Second
)

const (
	closeForbidden   websocket.StatusCode = 4003
	closeReplaced    websocket.StatusCode = 4009
	closeNoShow      websocket.StatusCode = 4010
	closeRoomNotOpen websocket.StatusCode = 4012
)

// conn is a client WebSocket connection seen by a room. Its methods must not
// block because the room goroutine calls them.
type conn interface {
	send(msg []byte)
	close(code websocket.StatusCode, reason string)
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
	case typeCompleteMicCheck:
		s.handleMicCheck(ctx)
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

// joinedRoom returns the room the session has joined. If it has not joined one,
// joinedRoom sends room.error and returns nil.
func (s *session) joinedRoom() *room {
	s.mu.Lock()
	joined, r := s.state == sessionJoined, s.room
	s.mu.Unlock()
	if !joined {
		s.sendError(&parseError{cause: causeNotJoined})
		return nil
	}
	return r
}

func (s *session) handleVoice(ctx context.Context, data []byte) {
	r := s.joinedRoom()
	if r == nil {
		return
	}
	voiceCtx := context.WithoutCancel(ctx)
	r.post(func() { r.handleVoiceMessage(voiceCtx, s.memberID, s.conn, data) })
}

func (s *session) handleSpace(ctx context.Context, data []byte) {
	r := s.joinedRoom()
	if r == nil {
		return
	}
	spaceCtx := context.WithoutCancel(ctx)
	r.post(func() { r.handleSpaceMessage(spaceCtx, s.memberID, s.conn, data) })
}

func (s *session) handleInterview(ctx context.Context, data []byte) {
	r := s.joinedRoom()
	if r == nil {
		return
	}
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
	r := s.joinedRoom()
	if r == nil {
		return
	}
	leaveCtx := context.WithoutCancel(ctx)
	r.post(func() { r.handleLeave(leaveCtx, s.memberID, s.conn) })
}

func (s *session) handleMicCheck(ctx context.Context) {
	r := s.joinedRoom()
	if r == nil {
		return
	}
	checkCtx := context.WithoutCancel(ctx)
	r.post(func() { r.handleMicCheck(checkCtx, s.memberID, s.conn) })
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
	coreTimeout        time.Duration
	shutdownOnce       sync.Once
	shutdownCh         chan struct{}

	mu           sync.Mutex
	rooms        map[string]*room
	coreWG       sync.WaitGroup
	voiceCloseWG sync.WaitGroup
}

func newHub(store ReservationStore, logger *slog.Logger) *hub {
	return &hub{
		store:       store,
		logger:      logger,
		gracePeriod: defaultGracePeriod,
		coreTimeout: defaultCoreTimeout,
		shutdownCh:  make(chan struct{}),
		rooms:       make(map[string]*room),
	}
}

func (h *hub) isDemo(interviewID string) bool {
	return slices.Contains(h.demoInterviewIDs, interviewID)
}

// callCore runs fn on its own goroutine with a context that expires after
// coreTimeout or when the hub shuts down. shutdown waits for fn to
// return.
func (h *hub) callCore(ctx context.Context, fn func(callCtx context.Context)) {
	h.coreWG.Go(func() {
		callCtx, cancel := context.WithTimeout(ctx, h.coreTimeout)
		defer cancel()
		go func() {
			select {
			case <-h.shutdownCh:
				cancel()
			case <-callCtx.Done():
			}
		}()
		fn(callCtx)
	})
}

func (h *hub) recordAttendance(ctx context.Context, r *room, memberID string, attendTime time.Time) {
	h.callCore(ctx, func(callCtx context.Context) {
		err := h.attendanceRecorder.RecordAttendance(callCtx, r.interviewID, memberID, attendTime)
		r.post(func() { r.handleAttendanceRecorded(ctx, memberID, err) })
	})
}

func (h *hub) refreshReservation(ctx context.Context, r *room) {
	h.callCore(ctx, func(callCtx context.Context) {
		res, err := h.store.Reservation(callCtx, r.interviewID)
		r.post(func() { r.handleReservationRefreshed(ctx, res, err) })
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
		// fetchReservation exits within coreTimeout.
		go h.fetchReservation(joinCtx, r, interviewID)
	}
	return r
}

func (h *hub) fetchReservation(ctx context.Context, r *room, interviewID string) {
	fetchCtx, cancel := context.WithTimeout(ctx, h.coreTimeout)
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
	loadErrCode   websocket.StatusCode
	loadErrReason string
	// pendingJoins are the joins waiting for a reservation load.
	pendingJoins []*session
	// refreshJoins are the held joins that the refresh in progress answers.
	refreshJoins []*session
	refreshing   bool
	refreshTimer *time.Timer
	onDemand     bool
	schedule     Schedule
	members      map[string]Member
	attended     map[string]bool
	droppedOut   map[string]bool
	attending    map[string]bool
	noShowTimer  *time.Timer
	awayTimers   map[string]*time.Timer
	awayGen      map[string]int
	memberToPID  map[string]string
	pidToMember  map[string]string
	nextPID      int
	nextSeq      int
	participants map[string]*participant
	stage        string
	voice        VoiceRoom
	space        SpaceRoom
	interview    InterviewRoom
}

type participant struct {
	pid           string
	seq           int
	member        Member
	state         State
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
		attending:    make(map[string]bool),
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

// tracksAbsence reports whether no-shows and dropouts count in the room.
func (r *room) tracksAbsence() bool {
	return !r.onDemand && !r.hub.isDemo(r.interviewID)
}

// awaitingStart reports whether the room is waiting for an admin to start it.
func (r *room) awaitingStart() bool {
	return r.onDemand && r.schedule.StartTime.IsZero()
}

func (r *room) isDropoutActive() bool {
	return r.tracksAbsence() && (r.stage == stageSeating || r.stage == stageInterviewing)
}

// keepAlive reports whether the room must stay registered even when it is
// empty. Removing it would lose who attended, which the no-show check and later
// joins depend on, or the finish report of an on-demand interview that has
// started. Either interview always reaches a terminal stage, so the room is
// removed eventually.
func (r *room) keepAlive() bool {
	if r.onDemand {
		return r.stage != "" && !r.awaitingStart() && !r.isTerminalStage()
	}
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
				r.remove(ctx, memberID, p)
				removed = true
			}
		}
		if removed {
			r.broadcastParticipants()
		}
		return
	}
	if stage == stageSeating && r.tracksAbsence() {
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
			p.graceTimer = time.AfterFunc(r.hub.gracePeriod, func() {
				r.post(func() { r.handleGraceExpired(ctx, memberID, gen) })
			})
			continue
		}
		r.startAwayTimer(ctx, memberID)
	}
}

func (r *room) startAwayTimer(ctx context.Context, memberID string) {
	r.stopAwayTimer(memberID)
	gen := r.awayGen[memberID]
	r.awayTimers[memberID] = time.AfterFunc(r.hub.gracePeriod, func() {
		r.post(func() { r.handleAwayExpired(ctx, memberID, gen) })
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
			if !r.loading && !r.refreshing && len(r.participants) == 0 && len(r.attending) == 0 && !r.keepAlive() {
				// removeIfEmpty takes hub.mu, which comes before room.mu.
				r.mu.Unlock()
				if r.hub.removeIfEmpty(r) {
					r.stopNoShowTimer()
					if r.interview != nil {
						r.interview.Close()
					}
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

func coreErrorCloseCode(err error) (websocket.StatusCode, string) {
	switch {
	case errors.Is(err, ErrNotOpen):
		return closeRoomNotOpen, "ROOM_NOT_OPEN"
	case errors.Is(err, ErrNotFound):
		return closeForbidden, "FORBIDDEN"
	default:
		return websocket.StatusTryAgainLater, "Try Again Later"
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

	r.onDemand = res.OnDemand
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
	// After the deadline no one who has not attended can join, so there is no
	// one to remove.
	if d := time.Until(r.noShowTime()); d > 0 && r.tracksAbsence() {
		r.noShowTimer = time.AfterFunc(d, func() {
			r.post(func() { r.handleNoShowDeadline(ctx) })
		})
	}
	for _, s := range pending {
		r.applyJoin(ctx, s)
	}
}

// scheduleRefresh arranges the next refresh of a room that waits for its start.
func (r *room) scheduleRefresh(ctx context.Context) {
	if !r.awaitingStart() || r.refreshing || r.refreshTimer != nil {
		return
	}
	r.refreshTimer = time.AfterFunc(refreshInterval, func() {
		r.post(func() {
			r.refreshTimer = nil
			r.refresh(ctx)
		})
	})
}

// refresh loads the reservation again to learn of a start, a cancellation, or
// new members. It does nothing if a refresh is in progress, the room no longer
// waits for its start, or no one is there to be told.
func (r *room) refresh(ctx context.Context) {
	if r.refreshing || !r.awaitingStart() || len(r.participants)+len(r.pendingJoins) == 0 {
		return
	}
	if r.refreshTimer != nil {
		r.refreshTimer.Stop()
		r.refreshTimer = nil
	}
	r.refreshing = true
	r.refreshJoins, r.pendingJoins = r.pendingJoins, nil
	r.hub.refreshReservation(ctx, r)
}

func (r *room) handleReservationRefreshed(ctx context.Context, res Reservation, err error) {
	r.refreshing = false
	joins := r.refreshJoins
	r.refreshJoins = nil
	if r.closed {
		return
	}
	if errors.Is(err, ErrNotOpen) {
		r.closeCanceled(ctx, joins)
		return
	}
	if err != nil {
		r.logger.WarnContext(ctx, "refresh reservation failed", "err", err)
		for _, s := range joins {
			s.conn.close(websocket.StatusTryAgainLater, "Try Again Later")
		}
	} else {
		r.applyRefresh(ctx, res, joins)
	}
	if len(r.pendingJoins) > 0 {
		r.refresh(ctx)
		return
	}
	r.scheduleRefresh(ctx)
}

// applyRefresh replaces the members with those of res, admits joins, and starts
// the interview if res has a start time.
func (r *room) applyRefresh(ctx context.Context, res Reservation, joins []*session) {
	r.schedule = res.Schedule
	clear(r.members)
	for _, m := range res.Members {
		r.members[m.MemberID] = m
	}
	var changed bool
	for memberID, p := range r.participants {
		if m, ok := r.members[memberID]; ok && m.Role == p.member.Role {
			if m != p.member {
				p.member = m
				changed = true
			}
			continue
		}
		if p.conn != nil {
			p.conn.close(closeForbidden, "FORBIDDEN")
		}
		r.remove(ctx, memberID, p)
		changed = true
	}
	if changed {
		r.broadcastParticipants()
	}
	if !r.awaitingStart() {
		// Members no longer change after the start, so this list also answers
		// the joins that arrived during the refresh.
		joins = append(joins, r.pendingJoins...)
		r.pendingJoins = nil
	}
	for _, s := range joins {
		if _, ok := r.members[s.memberID]; !ok {
			s.conn.close(closeForbidden, "FORBIDDEN")
			continue
		}
		r.applyJoin(ctx, s)
	}
	if !r.awaitingStart() {
		r.interview.Start(ctx, res.Schedule.StartTime)
	}
}

// closeCanceled closes every connection and removes the room after core
// canceled the interview.
func (r *room) closeCanceled(ctx context.Context, joins []*session) {
	r.loadErrCode, r.loadErrReason = coreErrorCloseCode(ErrNotOpen)
	for _, s := range slices.Concat(joins, r.pendingJoins) {
		s.conn.close(r.loadErrCode, r.loadErrReason)
	}
	for _, p := range r.participants {
		if p.conn != nil {
			p.conn.close(r.loadErrCode, r.loadErrReason)
		}
	}
	if v := r.voice; v != nil {
		r.voice = nil
		r.hub.voiceCloseWG.Go(func() { v.Close(ctx) })
	}
	r.shutdown(ctx)
	// Remove the room last so that hub.shutdown either waits for it or sees
	// the voice close it started.
	r.hub.removeRoom(r)
}

func (r *room) applyJoin(ctx context.Context, s *session) {
	member, ok := r.members[s.memberID]
	if !ok && r.awaitingStart() {
		// The member may have reserved after the last load.
		r.pendingJoins = append(r.pendingJoins, s)
		r.refresh(ctx)
		return
	}
	if !ok {
		s.conn.close(closeForbidden, "FORBIDDEN")
		return
	}

	now := time.Now()
	if r.isTerminalStage() {
		s.conn.close(closeRoomNotOpen, "ROOM_NOT_OPEN")
		return
	}
	if !r.hub.isDemo(r.interviewID) && !r.awaitingStart() {
		if now.Before(r.schedule.WaitingRoomOpenTime) {
			s.conn.close(closeRoomNotOpen, "ROOM_NOT_OPEN")
			return
		}
		if !now.Before(r.schedule.StartTime.Add(r.schedule.Duration)) {
			s.conn.close(closeRoomNotOpen, "ROOM_NOT_OPEN")
			return
		}
		// A member whose attendance is being recorded may have completed the
		// microphone check in time, so it is not a no-show yet.
		late := r.tracksAbsence() && !r.attended[s.memberID] && !r.attending[s.memberID] && !now.Before(r.noShowTime())
		if r.droppedOut[s.memberID] || late {
			s.conn.close(closeNoShow, "NO_SHOW")
			return
		}
	}

	r.completeJoin(ctx, s, member)
}

func (r *room) noShowTime() time.Time {
	return r.schedule.WaitingRoomOpenTime.Add(noShowDeadline)
}

// handleMicCheck records the attendance of a participant who completed the
// microphone check in time. A demo room has no attendance. An on-demand room has
// no deadline and records every check, because a member who canceled and reserved
// again has a new reservation to attend.
func (r *room) handleMicCheck(ctx context.Context, memberID string, c conn) {
	p, ok := r.participants[memberID]
	if !ok || p.conn != c {
		return
	}
	if r.hub.isDemo(r.interviewID) || r.isTerminalStage() || r.attending[memberID] {
		return
	}
	now := time.Now()
	if !r.onDemand && (r.attended[memberID] || !now.Before(r.noShowTime())) {
		return
	}
	if r.hub.attendanceRecorder == nil {
		r.attend(memberID)
		return
	}
	r.attending[memberID] = true
	if r.interview != nil {
		r.interview.HoldNoShowCheck()
	}
	r.hub.recordAttendance(ctx, r, memberID, now)
}

func (r *room) attend(memberID string) {
	r.attended[memberID] = true
	if r.interview != nil {
		r.interview.Attend(r.memberToPID[memberID], string(r.members[memberID].Role))
	}
}

func (r *room) handleAttendanceRecorded(ctx context.Context, memberID string, err error) {
	if r.closed {
		return
	}
	delete(r.attending, memberID)
	if r.interview != nil {
		defer r.interview.ReleaseNoShowCheck(ctx)
	}

	if err == nil { // if NO error
		r.attend(memberID)
		return
	}
	r.logger.WarnContext(ctx, "record attendance failed", "memberId", memberID, "err", err)
	p, ok := r.participants[memberID]
	if !ok {
		return
	}
	if p.conn != nil {
		p.conn.close(coreErrorCloseCode(err))
	}
	r.remove(ctx, memberID, p)
	r.broadcastParticipants()
}

// handleNoShowDeadline removes the participants who have not attended, except
// those whose attendance is being recorded.
func (r *room) handleNoShowDeadline(ctx context.Context) {
	var removed bool
	for memberID, p := range r.participants {
		if r.attended[memberID] || r.attending[memberID] {
			continue
		}
		if p.conn != nil {
			p.conn.close(closeNoShow, "NO_SHOW")
		}
		r.remove(ctx, memberID, p)
		removed = true
	}
	if removed {
		r.broadcastParticipants()
	}
}

// remove takes p out of the room and its features.
func (r *room) remove(ctx context.Context, memberID string, p *participant) {
	if p.graceTimer != nil {
		p.graceTimer.Stop()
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
}

func (r *room) stopNoShowTimer() {
	if r.noShowTimer != nil {
		r.noShowTimer.Stop()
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
		r.interview.Join(ctx, pid, s.memberID, string(member.Role))
	}
	r.scheduleRefresh(ctx)
}

func (r *room) handleDisconnect(ctx context.Context, memberID string, c conn) {
	left := func(s *session) bool { return s.conn == c }
	r.pendingJoins = slices.DeleteFunc(r.pendingJoins, left)
	r.refreshJoins = slices.DeleteFunc(r.refreshJoins, left)
	p, ok := r.participants[memberID]
	if !ok || p.conn != c {
		return
	}
	if r.isTerminalStage() {
		r.remove(ctx, memberID, p)
		r.broadcastParticipants()
		return
	}
	p.conn = nil
	p.state = StateReconnecting
	p.disconnectGen++
	gen := p.disconnectGen
	p.graceTimer = time.AfterFunc(r.hub.gracePeriod, func() {
		r.post(func() { r.handleGraceExpired(ctx, memberID, gen) })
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
	r.remove(ctx, memberID, p)
	if r.isDropoutActive() {
		r.startAwayTimer(ctx, memberID)
	}
	c.close(websocket.StatusNormalClosure, "")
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
			ParticipantID:    p.pid,
			Nickname:         p.member.Nickname,
			Role:             p.member.Role,
			Avatar:           p.member.Avatar,
			CareerLevel:      p.member.CareerLevel,
			IntervieweeCount: p.member.IntervieweeCount,
			InterviewerCount: p.member.InterviewerCount,
			State:            p.state,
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
	r.stopNoShowTimer()
	clear(r.participants)
	if r.voice != nil {
		r.voice.Close(ctx)
	}
	if r.interview != nil {
		r.interview.Close()
	}
}
