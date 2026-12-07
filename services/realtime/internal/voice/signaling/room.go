package signaling

import (
	"context"
	"errors"
	"log/slog"
	"sync"

	"github.com/depromeet/19th-team5-server/services/realtime/internal/voice/media"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/voice/protocol"
)

// Server creates voice signaling rooms backed by a [media.Driver].
type Server struct {
	driver media.Driver
	logger *slog.Logger
}

// NewServer returns a [Server] that opens media connections through driver.
func NewServer(driver media.Driver, logger *slog.Logger) *Server {
	if logger == nil {
		logger = slog.Default()
	}
	return &Server{driver: driver, logger: logger}
}

// NewRoom creates a [Room] whose outgoing messages are delivered through send.
// send must not block because the room goroutine calls it.
func (s *Server) NewRoom(send func(ctx context.Context, participantID string, msg []byte)) *Room {
	return &Room{
		driver:       s.driver,
		send:         send,
		logger:       s.logger,
		negotiations: make(map[string]*negotiation),
	}
}

// Room runs the signaling of one room. It handles client messages and timers
// one at a time on the room goroutine.
type Room struct {
	driver media.Driver
	// send sends msg to a participant. It must not block, because the room
	// goroutine calls it.
	send   func(ctx context.Context, participantID string, msg []byte)
	logger *slog.Logger

	mu    sync.Mutex
	queue []func()
	busy  bool

	// negotiations is keyed by participant ID. Only the room goroutine uses it.
	negotiations map[string]*negotiation
}

// Receive handles a client message on the room goroutine. It takes ownership
// of data, and the caller should not use data after this call. It is safe to
// call from multiple goroutines. It returns before the message is handled, and
// the message is handled even if ctx is cancelled.
func (r *Room) Receive(ctx context.Context, participantID string, data []byte) {
	ctx = context.WithoutCancel(ctx)
	r.post(func() { r.handle(ctx, participantID, data) })
}

// Leave removes participantID from voice signaling and closes its connection.
// It returns before the connection is closed.
func (r *Room) Leave(ctx context.Context, participantID string) {
	ctx = context.WithoutCancel(ctx)
	r.post(func() { r.leave(ctx, participantID) })
}

// Disconnect notifies the room that participantID's signaling connection was
// lost while its voice connection stays open for the grace period.
func (r *Room) Disconnect(_ context.Context, participantID string) {
	r.post(func() {
		if n, ok := r.negotiations[participantID]; ok {
			n.disconnect()
		}
	})
}

// Reconnect notifies the room that participantID's signaling connection is
// back. It resends any pending offer and syncs the other participants' mute
// states.
func (r *Room) Reconnect(ctx context.Context, participantID string) {
	ctx = context.WithoutCancel(ctx)
	r.post(func() { r.reconnect(ctx, participantID) })
}

// Close closes every voice connection in the room and returns after they are
// closed. It does not renegotiate or notify anyone, because the whole room is
// going away. It waits for every connection to close even if ctx is
// cancelled. The room must not be used after Close.
func (r *Room) Close(ctx context.Context) {
	done := make(chan struct{})
	r.post(func() {
		for _, n := range r.negotiations {
			n.leave(ctx)
		}
		clear(r.negotiations)
		close(done)
	})
	<-done
}

// post runs f on the room goroutine after the functions posted before it, and
// never blocks. It is safe to call from multiple goroutines. The room goroutine
// starts when f is posted to an empty queue and exits when the queue is empty
// again.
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

func (r *Room) handle(ctx context.Context, participantID string, data []byte) {
	msg, err := protocol.Parse(data)
	if err != nil {
		var parseErr *protocol.ParseError
		// Parse returns only a *ParseError.
		errors.As(err, &parseErr)
		r.sendMessage(ctx, participantID, parseErr.ErrorMessage())
		return
	}
	switch msg := msg.(type) {
	case protocol.Join:
		r.join(ctx, participantID)
	case protocol.Answer:
		if n, ok := r.negotiations[participantID]; ok {
			n.receiveAnswer(ctx, msg)
		}
	case protocol.Candidate:
		if n, ok := r.negotiations[participantID]; ok {
			n.receiveCandidate(ctx, msg)
		}
	case protocol.RestartICE:
		if n, ok := r.negotiations[participantID]; ok {
			n.restartICE(ctx)
		}
	case protocol.SetMuted:
		r.setMuted(ctx, participantID, msg.Muted)
	case protocol.Leave:
		r.leave(ctx, participantID)
	}
}

func (r *Room) join(ctx context.Context, participantID string) {
	r.leave(ctx, participantID)
	logger := r.logger.With("participantId", participantID)
	var n *negotiation
	conn, err := r.driver.Open(ctx, participantID, func() {
		// The posted function runs on the room goroutine after join returns,
		// so n is set by then. If the participant has left or joined again
		// since, n is closed.
		r.post(func() { n.restartICE(ctx) })
	})
	if err != nil {
		logger.WarnContext(ctx, "open connection failed", "err", err)
		r.sendMessage(ctx, participantID, connectionFailed("open-connection", "the server could not open the voice connection"))
		return
	}
	n = newNegotiation(
		conn,
		func(ctx context.Context, msg protocol.ServerMessage) { r.sendMessage(ctx, participantID, msg) },
		r.post,
		logger,
	)
	for otherID, other := range r.negotiations {
		if other.state == stateClosed {
			continue
		}
		subscribe(ctx, n, other)
		subscribe(ctx, other, n)
		other.renegotiationNeeded(ctx)
		// A new participant takes the others to be unmuted.
		if other.muted {
			r.sendMessage(ctx, participantID, protocol.Muted{ParticipantID: otherID, Muted: true})
		}
	}
	r.negotiations[participantID] = n
	n.renegotiationNeeded(ctx)
}

func subscribe(ctx context.Context, subscriber, publisher *negotiation) {
	if err := subscriber.conn.Subscribe(ctx, publisher.conn); err != nil {
		subscriber.logger.WarnContext(ctx, "subscribe failed", "err", err)
	}
}

func (r *Room) leave(ctx context.Context, participantID string) {
	n, ok := r.negotiations[participantID]
	if !ok {
		return
	}
	n.leave(ctx)
	delete(r.negotiations, participantID)
	if n.muted {
		// The participant is unmuted when they join again.
		r.sendOthers(ctx, participantID, protocol.Muted{ParticipantID: participantID, Muted: false})
	}
	for _, other := range r.negotiations {
		other.renegotiationNeeded(ctx)
	}
}

func (r *Room) reconnect(ctx context.Context, participantID string) {
	n, ok := r.negotiations[participantID]
	if !ok || n.state == stateClosed {
		return
	}
	n.reconnect(ctx)
	for otherID, other := range r.negotiations {
		if otherID == participantID || other.state == stateClosed {
			continue
		}
		r.sendMessage(ctx, participantID, protocol.Muted{ParticipantID: otherID, Muted: other.muted})
	}
}

// setMuted mutes or unmutes the participant's voice, and tells the others if
// that changes it.
func (r *Room) setMuted(ctx context.Context, participantID string, muted bool) {
	n, ok := r.negotiations[participantID]
	// A closed connection must not be used.
	if !ok || n.state == stateClosed || n.muted == muted {
		return
	}
	n.conn.SetMuted(muted)
	n.muted = muted
	r.sendOthers(ctx, participantID, protocol.Muted{ParticipantID: participantID, Muted: muted})
}

// sendOthers sends msg to every participant but participantID.
func (r *Room) sendOthers(ctx context.Context, participantID string, msg protocol.ServerMessage) {
	for id := range r.negotiations {
		if id != participantID {
			r.sendMessage(ctx, id, msg)
		}
	}
}

func (r *Room) sendMessage(ctx context.Context, participantID string, msg protocol.ServerMessage) {
	data, err := protocol.Marshal(msg)
	if err != nil {
		r.logger.WarnContext(ctx, "marshal message failed", "participantId", participantID, "err", err)
		return
	}
	r.send(ctx, participantID, data)
}
