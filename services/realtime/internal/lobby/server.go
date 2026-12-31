package lobby

import (
	"context"
	"errors"
	"log/slog"
	"net/http"
	"sync"
	"time"

	"github.com/coder/websocket"
)

const (
	defaultPingInterval     = 10 * time.Second
	defaultMemberTimeout    = 5 * time.Second
	defaultPresenceInterval = 1 * time.Second
	sendQueueSize           = 64
)

// TicketVerifier verifies a one-time WebSocket ticket and returns the
// authenticated member ID.
type TicketVerifier interface {
	Verify(ctx context.Context, ticket string) (memberID string, err error)
}

// Options configures a [Server]. Zero values use defaults.
type Options struct {
	Logger         *slog.Logger
	OriginPatterns []string
	// NewSpaceRoom creates a space room for each lobby channel. If nil,
	// space.* messages are rejected as unknown-type.
	NewSpaceRoom SpaceRoomFactory
	// ChatStore validates and persists world chat messages. If nil, chat.*
	// messages are rejected as unknown-type.
	ChatStore ChatStore
	// PingInterval is how often the server sends WebSocket pings. Defaults to 10s.
	PingInterval time.Duration
	// PresenceInterval is the debounce interval for broadcasting
	// lobby.presence to all connected lobby members. Defaults to 1s.
	PresenceInterval time.Duration
}

// Server serves WebSocket connections for the 3D lobby (/ws/lobby).
type Server struct {
	verifier       TicketVerifier
	store          MemberStore
	hub            *hub
	logger         *slog.Logger
	originPatterns []string
	pingInterval   time.Duration

	mu            sync.Mutex
	closed        bool
	conns         map[*wsConn]struct{}
	memberCancels map[*context.CancelFunc]struct{}
	wg            sync.WaitGroup
}

// NewServer creates a [Server] backed by verifier and store.
func NewServer(verifier TicketVerifier, store MemberStore, opts Options) *Server {
	logger := opts.Logger
	if logger == nil {
		logger = slog.Default()
	}
	pingInterval := opts.PingInterval
	if pingInterval <= 0 {
		pingInterval = defaultPingInterval
	}
	presenceInterval := opts.PresenceInterval
	if presenceInterval <= 0 {
		presenceInterval = defaultPresenceInterval
	}
	h := newHub(opts.NewSpaceRoom, opts.ChatStore, presenceInterval, logger)
	return &Server{
		verifier:       verifier,
		store:          store,
		hub:            h,
		logger:         logger,
		originPatterns: opts.OriginPatterns,
		pingInterval:   pingInterval,
		conns:          make(map[*wsConn]struct{}),
		memberCancels:  make(map[*context.CancelFunc]struct{}),
	}
}

// ServeHTTP accepts only GET, verifies the ticket query parameter, upgrades
// the request to a WebSocket connection, loads the member profile, and runs
// the lobby session until it closes.
func (s *Server) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	// Reject before Verify: it consumes the ticket, and websocket.Accept would
	// reject a non-GET handshake only afterwards (RFC 6455 section 4.2.1).
	if r.Method != http.MethodGet {
		w.Header().Set("Allow", http.MethodGet)
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	ticket := r.URL.Query().Get("ticket")
	if ticket == "" {
		http.Error(w, "unauthorized", http.StatusUnauthorized)
		return
	}
	memberID, err := s.verifier.Verify(r.Context(), ticket)
	if err != nil {
		// Never log the query string because it carries the ticket.
		s.logger.WarnContext(r.Context(), "ticket verification failed", "path", r.URL.Path, "err", err)
		http.Error(w, "unauthorized", http.StatusUnauthorized)
		return
	}

	ws, err := websocket.Accept(w, r, &websocket.AcceptOptions{
		OriginPatterns: s.originPatterns,
	})
	if err != nil {
		return
	}

	// The connection outlives the request's cancellation (see http.Hijacker).
	connCtx, connCancel := context.WithCancel(context.WithoutCancel(r.Context()))
	wc := newWSConn(ws, connCancel)

	memberCtx, memberCancel := context.WithTimeout(connCtx, defaultMemberTimeout)
	s.mu.Lock()
	if s.closed {
		s.mu.Unlock()
		memberCancel()
		// Best-effort close on a connection rejected during shutdown.
		_ = ws.Close(websocket.StatusGoingAway, "server shutting down")
		connCancel()
		return
	}
	s.conns[wc] = struct{}{}
	s.memberCancels[&memberCancel] = struct{}{}
	s.wg.Add(1)
	s.mu.Unlock()

	defer func() {
		s.mu.Lock()
		delete(s.conns, wc)
		s.mu.Unlock()
		s.wg.Done()
	}()

	wc.startWriter(connCtx)
	pingDone := make(chan struct{})
	pingCtx, pingCancel := context.WithCancel(connCtx)
	go func() {
		defer close(pingDone)
		s.pingLoop(pingCtx, wc)
	}()

	// stop ends the ping loop and the writer once the read loop has ended.
	stop := func() {
		pingCancel()
		<-pingDone
		connCancel()
		<-wc.writeDone
	}

	member, err := s.store.Member(memberCtx, memberID)
	s.mu.Lock()
	delete(s.memberCancels, &memberCancel)
	shuttingDown := s.closed
	s.mu.Unlock()
	memberCancel()

	if shuttingDown || err != nil {
		switch {
		case shuttingDown:
			// Shutdown already sent 1001 Going Away.
		case errors.Is(err, ErrForbidden):
			wc.close(closeForbidden, "FORBIDDEN")
		default:
			s.logger.WarnContext(connCtx, "load lobby member failed", "memberId", memberID, "err", err)
			wc.close(websocket.StatusTryAgainLater, "Try Again Later")
		}
		// Read until the close handshake ends.
		for {
			if _, _, err := ws.Read(connCtx); err != nil {
				break
			}
		}
		stop()
		return
	}

	sess := s.hub.join(connCtx, member, wc)
	for {
		_, data, err := ws.Read(connCtx)
		if err != nil {
			break
		}
		s.hub.handleMessage(connCtx, sess, data)
	}
	stop()

	s.mu.Lock()
	shuttingDown = s.closed
	s.mu.Unlock()
	if !shuttingDown {
		s.hub.leave(connCtx, sess)
	}
}

func (s *Server) pingLoop(ctx context.Context, wc *wsConn) {
	ticker := time.NewTicker(s.pingInterval)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			pingCtx, cancel := context.WithTimeout(ctx, s.pingInterval)
			err := wc.ws.Ping(pingCtx)
			cancel()
			if err != nil {
				wc.closeNow()
				return
			}
		}
	}
}

// Shutdown cancels in-flight member lookups and chat saves, closes all active
// WebSocket connections with 1001 Going Away, and waits for connection
// goroutines to exit until ctx expires. If ctx expires first, remaining
// connections are closed immediately. It then stops hub timers and waits for
// the canceled chat saves to return even if ctx has expired.
func (s *Server) Shutdown(ctx context.Context) error {
	s.mu.Lock()
	if s.closed {
		s.mu.Unlock()
		return nil
	}
	s.closed = true
	conns := make([]*wsConn, 0, len(s.conns))
	for wc := range s.conns {
		conns = append(conns, wc)
	}
	cancels := make([]context.CancelFunc, 0, len(s.memberCancels))
	for cancel := range s.memberCancels {
		cancels = append(cancels, *cancel)
	}
	s.mu.Unlock()

	for _, cancel := range cancels {
		cancel()
	}
	s.hub.cancelChats()
	// Send 1001 Going Away before cancelling connCtx so the close frame can be
	// written on the socket.
	for _, wc := range conns {
		wc.close(websocket.StatusGoingAway, "server shutting down")
	}

	done := make(chan struct{})
	go func() {
		s.wg.Wait()
		close(done)
	}()

	var err error
	select {
	case <-done:
	case <-ctx.Done():
		for _, wc := range conns {
			wc.closeNow()
		}
		<-done
		err = ctx.Err()
	}

	s.hub.shutdown()
	return err
}

// wsConn wraps a coder/websocket Conn with a bounded send queue and writer
// goroutine so callers on hub operations never block and message order is
// preserved per connection.
type wsConn struct {
	ws     *websocket.Conn
	cancel context.CancelFunc

	sendCh       chan []byte
	writeDone    chan struct{}
	closeOnce    sync.Once
	closeNowOnce sync.Once
}

func newWSConn(ws *websocket.Conn, cancel context.CancelFunc) *wsConn {
	return &wsConn{
		ws:        ws,
		cancel:    cancel,
		sendCh:    make(chan []byte, sendQueueSize),
		writeDone: make(chan struct{}),
	}
}

// startWriter starts the writer goroutine, which closes writeDone and exits
// when ctx is done or a write fails.
func (c *wsConn) startWriter(ctx context.Context) {
	go func() {
		defer close(c.writeDone)
		for {
			select {
			case <-ctx.Done():
				return
			case msg := <-c.sendCh:
				if err := c.ws.Write(ctx, websocket.MessageText, msg); err != nil {
					c.closeNow()
					return
				}
			}
		}
	}()
}

// send enqueues msg for the writer goroutine. If the queue is full, the
// connection is treated as slow and closed immediately with CloseNow.
func (c *wsConn) send(msg []byte) {
	select {
	case c.sendCh <- msg:
	default:
		c.closeNow()
	}
}

// close performs an asynchronous WebSocket close handshake with code and reason.
func (c *wsConn) close(code websocket.StatusCode, reason string) {
	c.closeOnce.Do(func() {
		// The goroutine exits when the close handshake ends, within the
		// handshake timeout of coder/websocket.
		go func() {
			// The connection is already being torn down; read loop cleanup handles
			// disconnect regardless of whether the close handshake succeeds.
			_ = c.ws.Close(code, reason)
		}()
	})
}

// closeNow immediately closes the underlying socket without a close handshake.
func (c *wsConn) closeNow() {
	c.closeNowOnce.Do(func() {
		// While close waits for its handshake, CloseNow only waits for close.
		// Cancelling the read loop's context closes the socket and ends both.
		c.cancel()
		// Best-effort immediate close; the underlying connection may already be closed.
		_ = c.ws.CloseNow()
	})
}
