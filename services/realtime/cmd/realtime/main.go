// Command realtime runs the interview room and lobby WebSocket servers and the
// voice SFU against core: tickets are verified with core's JWKS, and
// reservations and member profiles are loaded from core over gRPC.
package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"net/netip"
	"os"
	"os/signal"
	"slices"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/depromeet/19th-team5-server/services/realtime/internal/core"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/interview"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/lobby"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/room"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/space"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/ticket"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/voice/media/pion"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/voice/signaling"

	"github.com/depromeet/19th-team5-server/services/realtime/internal/interviewpb"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/lobbypb"
)

// coreTokenEnv names the environment variable with the shared gRPC token, so
// that the token does not show up in the process list.
const coreTokenEnv = "REALTIME_CORE_TOKEN"

const coreCallTimeout = 5 * time.Second

// voiceUDPReadBuffer is the receive buffer size of the voice UDP socket in
// bytes.
const voiceUDPReadBuffer = 4 << 20

// Outcome reports are retried because core cannot always recover a lost one:
// an on-demand interview that finished can start over, and members of an
// interview canceled midway may not get their tickets back.
const (
	reportAttempts   = 5
	reportRetryDelay = 5 * time.Second
)

type config struct {
	httpAddr       string
	voiceUDPAddr   string
	voiceTCPAddr   string
	voicePublicIP  netip.Addr
	originPatterns []string
	jwksURL        string
	ticketIssuer   string
	ticketAudience string
	coreAddr       string
	coreToken      string
	// demoInterviewIDs are the interviews whose interviewer starts them from
	// WAITING at any time.
	demoInterviewIDs []string
	// earlyFinishAfter is how long after the start an interviewer may first
	// end an interview; zero allows it at any time.
	earlyFinishAfter time.Duration
}

func main() {
	httpAddr := flag.String("http_addr", "", "HTTP listen address (required)")
	voiceUDPAddr := flag.String("voice_udp_addr", "", "voice UDP listen address (required)")
	voiceTCPAddr := flag.String("voice_tcp_addr", "", "voice TCP listen address (required)")
	voicePublicIP := flag.String("voice_public_ip", "", "public IPv4 address advertised in WebRTC ICE host candidates")
	origins := flag.String("origins", "", "comma-separated allowed WebSocket origin patterns")
	jwksURL := flag.String("jwks_url", "", "core JWKS URL (required)")
	ticketIssuer := flag.String("ticket_issuer", "", "required iss claim of WebSocket tickets (required)")
	ticketAudience := flag.String("ticket_audience", "", "aud value WebSocket tickets must carry (required)")
	coreGRPCAddr := flag.String("core_grpc_addr", "", "core gRPC address (required)")
	demoInterviewIDs := flag.String("demo_interview_ids", "", "comma-separated IDs of demo interview rooms, whose interviewer starts the interview at any time")
	earlyFinishAfter := flag.Duration("early_finish_after", 15*time.Minute, "how long after the start an interviewer may first end an interview (0 for any time); demo rooms ignore it")
	flag.Parse()

	logger := slog.New(slog.NewTextHandler(os.Stderr, nil))

	cfg := config{
		httpAddr:         *httpAddr,
		voiceUDPAddr:     *voiceUDPAddr,
		voiceTCPAddr:     *voiceTCPAddr,
		jwksURL:          *jwksURL,
		ticketIssuer:     *ticketIssuer,
		ticketAudience:   *ticketAudience,
		coreAddr:         *coreGRPCAddr,
		coreToken:        os.Getenv(coreTokenEnv),
		originPatterns:   splitList(*origins),
		demoInterviewIDs: splitList(*demoInterviewIDs),
		earlyFinishAfter: *earlyFinishAfter,
	}
	var missing []string
	for _, f := range []struct{ name, value string }{
		{"-http_addr", cfg.httpAddr},
		{"-voice_udp_addr", cfg.voiceUDPAddr},
		{"-voice_tcp_addr", cfg.voiceTCPAddr},
		{"-jwks_url", cfg.jwksURL},
		{"-ticket_issuer", cfg.ticketIssuer},
		{"-ticket_audience", cfg.ticketAudience},
		{"-core_grpc_addr", cfg.coreAddr},
		{coreTokenEnv, cfg.coreToken},
	} {
		if f.value == "" {
			missing = append(missing, f.name)
		}
	}
	if len(missing) > 0 {
		logger.Error("missing required settings", "settings", missing)
		os.Exit(2)
	}
	if *voicePublicIP != "" {
		addr, err := parsePublicIP(*voicePublicIP)
		if err != nil {
			logger.Error("invalid -voice_public_ip", "value", *voicePublicIP, "err", err)
			os.Exit(2)
		}
		cfg.voicePublicIP = addr
	}

	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	err := run(ctx, logger, cfg)
	stop()
	if err != nil {
		logger.Error("realtime server failed", "err", err)
		os.Exit(1)
	}
}

// run serves until ctx is done or the HTTP server fails.
func run(ctx context.Context, logger *slog.Logger, cfg config) error {
	// Fetching the JWKS at startup surfaces a wrong -jwks_url right after a
	// deploy.
	verifier, err := ticket.NewVerifier(ctx, ticket.Options{
		JWKSURL:  cfg.jwksURL,
		Issuer:   cfg.ticketIssuer,
		Audience: cfg.ticketAudience,
		Logger:   logger,
	})
	if err != nil {
		return fmt.Errorf("load JWKS: %w", err)
	}
	defer verifier.Close()

	coreConn, err := core.Dial(cfg.coreAddr, cfg.coreToken)
	if err != nil {
		return err
	}
	defer func() {
		if err := coreConn.Close(); err != nil {
			logger.Warn("core gRPC close failed", "err", err)
		}
	}()

	var lc net.ListenConfig
	udpConn, err := lc.ListenPacket(ctx, "udp4", cfg.voiceUDPAddr)
	if err != nil {
		return err
	}
	// All voice rooms share this socket, and the default Linux buffer drops
	// packets in bursts. Linux silently caps the size at net.core.rmem_max.
	if err := udpConn.(*net.UDPConn).SetReadBuffer(voiceUDPReadBuffer); err != nil {
		return errors.Join(err, udpConn.Close())
	}
	tcpListener, err := lc.Listen(ctx, "tcp4", cfg.voiceTCPAddr)
	if err != nil {
		return errors.Join(err, udpConn.Close())
	}
	driver := pion.NewDriver(udpConn, tcpListener, pion.Options{PublicIP: cfg.voicePublicIP})
	voiceSrv := signaling.NewServer(driver, logger)
	interviewCore := core.NewInterviewClient(interviewpb.NewInterviewServiceClient(coreConn))
	lobbyCore := core.NewLobbyClient(lobbypb.NewLobbyServiceClient(coreConn))
	var coreTracker asyncTracker

	retryCtx, stopRetries := context.WithCancel(ctx)
	roomSrv := room.NewServer(verifier, interviewCore, room.Options{
		Logger:             logger,
		OriginPatterns:     cfg.originPatterns,
		AttendanceRecorder: interviewCore,
		DropoutReporter:    interviewCore,
		DemoInterviewIDs:   cfg.demoInterviewIDs,
		NewVoiceRoom: func(send func(ctx context.Context, participantID string, msg []byte)) room.VoiceRoom {
			return voiceSrv.NewRoom(send)
		},
		NewSpaceRoom: func(send func(ctx context.Context, participantID string, msg []byte)) room.SpaceRoom {
			return space.NewRoom(send)
		},
		NewInterviewRoom: interviewRoomFactory(retryCtx, cfg.demoInterviewIDs, cfg.earlyFinishAfter, interviewCore, &coreTracker, logger),
	})
	lobbySrv := lobby.NewServer(verifier, lobbyCore, lobby.Options{
		Logger:         logger,
		OriginPatterns: cfg.originPatterns,
		ChatStore:      lobbyCore,
		NewSpaceRoom: func(send func(ctx context.Context, participantID string, msg []byte)) lobby.SpaceRoom {
			return space.NewRoom(send)
		},
	})

	mux := http.NewServeMux()
	mux.Handle("/ws", roomSrv)
	mux.Handle("/ws/lobby", lobbySrv)
	httpSrv := &http.Server{
		Addr:              cfg.httpAddr,
		Handler:           mux,
		ReadHeaderTimeout: 5 * time.Second,
	}

	errCh := make(chan error, 1)
	go func() {
		logger.Info("realtime server listening", "http", cfg.httpAddr, "voiceUdp", udpConn.LocalAddr().String(), "voiceTcp", tcpListener.Addr().String())
		if err := httpSrv.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
			errCh <- err
		}
		close(errCh)
	}()

	var serveErr error
	select {
	case serveErr = <-errCh:
	case <-ctx.Done():
		logger.Info("shutting down realtime server")
	}
	// The HTTP server may have failed with ctx still active.
	stopRetries()

	shutdownCtx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()

	if err := httpSrv.Shutdown(shutdownCtx); err != nil {
		logger.Warn("HTTP server shutdown failed", "err", err)
	}
	if err := roomSrv.Shutdown(shutdownCtx); err != nil {
		logger.Warn("room server shutdown failed", "err", err)
	}
	if err := lobbySrv.Shutdown(shutdownCtx); err != nil {
		logger.Warn("lobby server shutdown failed", "err", err)
	}
	coreTracker.closeAndWait()
	if err := driver.Close(); err != nil {
		logger.Warn("voice driver close failed", "err", err)
	}
	return serveErr
}

// parsePublicIP parses s as an IPv4 address, unmapping IPv4-mapped IPv6 forms.
func parsePublicIP(s string) (netip.Addr, error) {
	addr, err := netip.ParseAddr(s)
	if err != nil {
		return netip.Addr{}, err
	}
	addr = addr.Unmap()
	if !addr.Is4() {
		return netip.Addr{}, fmt.Errorf("must be an IPv4 address, got %s", addr)
	}
	return addr, nil
}

// asyncTracker tracks asynchronous core RPC goroutines and prevents new ones
// from starting once closeAndWait begins, avoiding WaitGroup.Add/Wait races.
type asyncTracker struct {
	mu     sync.Mutex
	closed bool
	wg     sync.WaitGroup
}

func (t *asyncTracker) goRun(fn func()) {
	t.mu.Lock()
	defer t.mu.Unlock()
	if !t.closed {
		t.wg.Go(fn)
	}
}

func (t *asyncTracker) closeAndWait() {
	t.mu.Lock()
	t.closed = true
	t.mu.Unlock()
	t.wg.Wait()
}

// interviewRoomFactory returns a factory that starts each room's interview
// with its reserved timetable and counts the reserved interviewees. When an
// interview finishes or is canceled, the room reports it to reporter on a
// goroutine tracked by tracker. Questions are saved through reporter before the
// room shares them. An interviewer cannot end an interview until
// earlyFinishAfter has passed since its start. Rooms listed in demoInterviewIDs
// ignore their start time and that limit, wait for an interviewer to start
// them, and report nothing.
//
// A failed report is retried up to reportAttempts calls in total. Retries stop
// when ctx is done, so that a shutdown does not wait for them.
func interviewRoomFactory(ctx context.Context, demoInterviewIDs []string, earlyFinishAfter time.Duration, reporter core.InterviewClient, tracker *asyncTracker, logger *slog.Logger) room.InterviewRoomFactory {
	report := func(roomCtx context.Context, interviewID, outcome string, call func(ctx context.Context) error) {
		tracker.goRun(func() {
			for attempt := 1; ; attempt++ {
				callCtx, cancel := context.WithTimeout(context.WithoutCancel(roomCtx), coreCallTimeout)
				err := call(callCtx)
				cancel()
				if err == nil { // if NO error
					return
				}
				logger.WarnContext(roomCtx, "report interview outcome failed", "interviewId", interviewID, "outcome", outcome, "attempt", attempt, "err", err)
				if attempt == reportAttempts {
					return
				}
				select {
				case <-time.After(reportRetryDelay):
				case <-ctx.Done():
					return
				}
			}
		})
	}
	return func(send func(ctx context.Context, participantID string, msg []byte), onStageChange func(ctx context.Context, stage string), interviewID string, res room.Reservation) room.InterviewRoom {
		var interviewees int
		for _, m := range res.Members {
			if m.Role == room.RoleInterviewee {
				interviewees++
			}
		}
		demo := slices.Contains(demoInterviewIDs, interviewID)
		opts := interview.Options{
			Schedule:             interview.Schedule(res.Schedule),
			ExpectedInterviewees: interviewees,
			ManualStart:          demo,
			OnDemand:             res.OnDemand,
			OnStageChange:        onStageChange,
		}
		if !demo {
			opts.EarlyFinishAfter = earlyFinishAfter
			opts.SaveQuestion = func(ctx context.Context, q interview.Question) (string, error) {
				callCtx, cancel := context.WithTimeout(ctx, coreCallTimeout)
				defer cancel()
				id, err := reporter.CreateInterviewQuestion(callCtx, interviewID, q)
				if err != nil {
					logger.WarnContext(ctx, "save question failed", "interviewId", interviewID, "err", err)
				}
				return id, err
			}
			opts.OnFinish = func(ctx context.Context, finishTime time.Time) {
				report(ctx, interviewID, "FINISHED", func(ctx context.Context) error {
					return reporter.FinishInterview(ctx, interviewID, finishTime)
				})
			}
			opts.OnCancel = func(ctx context.Context, reason interview.CancelReason, cancelTime time.Time) {
				report(ctx, interviewID, string(reason), func(ctx context.Context) error {
					return reporter.CancelInterview(ctx, interviewID, reason, cancelTime)
				})
			}
		}
		return interview.NewRoom(send, opts)
	}
}

// splitList splits a comma-separated flag value into trimmed, non-blank items.
func splitList(s string) []string {
	var items []string
	for item := range strings.SplitSeq(s, ",") {
		if item = strings.TrimSpace(item); item != "" {
			items = append(items, item)
		}
	}
	return items
}
