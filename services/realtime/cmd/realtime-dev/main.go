// Command realtime-dev runs the interview room WebSocket and voice SFU server
// with development fakes and a browser test page.
package main

import (
	"context"
	_ "embed"
	"errors"
	"flag"
	"log/slog"
	"net"
	"net/http"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"

	"github.com/depromeet/19th-team5-server/services/realtime/internal/interview"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/room"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/space"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/voice/media/pion"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/voice/signaling"
)

//go:embed index.html
var indexPage []byte

// devStartDelay is how long after a room is created its interview starts, so
// WAITING can be tried locally before core supplies real timetables.
const devStartDelay = 30 * time.Second

func main() {
	httpAddr := flag.String("http", "127.0.0.1:8080", "HTTP listen address")
	voiceUDPAddr := flag.String("voice_udp", "127.0.0.1:50000", "voice UDP listen address")
	voiceTCPAddr := flag.String("voice_tcp", "127.0.0.1:50000", "voice TCP listen address")
	originsFlag := flag.String("origins", "", "comma-separated allowed WebSocket origin patterns")
	flag.Parse()

	logger := slog.New(slog.NewTextHandler(os.Stderr, nil))

	var originPatterns []string
	if *originsFlag != "" {
		for p := range strings.SplitSeq(*originsFlag, ",") {
			if p = strings.TrimSpace(p); p != "" {
				originPatterns = append(originPatterns, p)
			}
		}
	}

	if err := run(logger, *httpAddr, *voiceUDPAddr, *voiceTCPAddr, originPatterns); err != nil {
		logger.Error("realtime-dev server failed", "err", err)
		os.Exit(1)
	}
}

func run(logger *slog.Logger, httpAddr, voiceUDPAddr, voiceTCPAddr string, originPatterns []string) error {
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()

	var lc net.ListenConfig
	udpConn, err := lc.ListenPacket(ctx, "udp4", voiceUDPAddr)
	if err != nil {
		return err
	}
	tcpListener, err := lc.Listen(ctx, "tcp4", voiceTCPAddr)
	if err != nil {
		return errors.Join(err, udpConn.Close())
	}
	driver := pion.NewDriver(udpConn, tcpListener)
	voiceSrv := signaling.NewServer(driver, logger)

	roomSrv := room.NewServer(devTicketVerifier{}, devParticipantStore{}, room.Options{
		Logger:         logger,
		OriginPatterns: originPatterns,
		NewVoiceRoom: func(send func(ctx context.Context, participantID string, msg []byte)) room.VoiceRoom {
			return voiceSrv.NewRoom(send)
		},
		NewSpaceRoom: func(send func(ctx context.Context, participantID string, msg []byte)) room.SpaceRoom {
			return space.NewRoom(send, logger)
		},
		NewInterviewRoom: func(send func(ctx context.Context, participantID string, msg []byte)) room.InterviewRoom {
			return interview.NewRoom(send, interview.Options{
				Schedule: interview.Schedule{
					StartTime:       time.Now().Add(devStartDelay),
					SeatingDuration: time.Minute,
					CommonDuration:  5 * time.Minute,
					CustomDuration:  5 * time.Minute,
					FreeDuration:    5 * time.Minute,
				},
				Logger: logger,
			})
		},
	})

	mux := http.NewServeMux()
	mux.Handle("/ws", roomSrv)
	mux.HandleFunc("GET /{$}", func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		// Best-effort write to the HTTP client; nothing to recover if the connection drops.
		_, _ = w.Write(indexPage)
	})
	httpSrv := &http.Server{
		Addr:              httpAddr,
		Handler:           mux,
		ReadHeaderTimeout: 5 * time.Second,
	}

	errCh := make(chan error, 1)
	go func() {
		logger.Info("realtime-dev server listening", "http", httpAddr, "voiceUdp", udpConn.LocalAddr().String(), "voiceTcp", tcpListener.Addr().String())
		if err := httpSrv.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
			errCh <- err
		}
		close(errCh)
	}()

	var serveErr error
	select {
	case serveErr = <-errCh:
	case <-ctx.Done():
		logger.Info("shutting down realtime-dev server")
	}

	shutdownCtx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()

	if err := httpSrv.Shutdown(shutdownCtx); err != nil {
		logger.Warn("HTTP server shutdown failed", "err", err)
	}
	if err := roomSrv.Shutdown(shutdownCtx); err != nil {
		logger.Warn("room server shutdown failed", "err", err)
	}
	if err := driver.Close(); err != nil {
		logger.Warn("voice driver close failed", "err", err)
	}
	return serveErr
}

// devTicketVerifier treats the ticket query parameter itself as the member ID.
type devTicketVerifier struct{}

func (devTicketVerifier) Verify(_ context.Context, ticket string) (string, error) {
	return ticket, nil
}

// devParticipantStore returns four fixed participants for any interview ID.
type devParticipantStore struct{}

func (devParticipantStore) Participants(_ context.Context, _ string) ([]room.Member, error) {
	return []room.Member{
		{MemberID: "m1", Nickname: "면접관1", Role: room.RoleInterviewer, Avatar: "boy"},
		{MemberID: "m2", Nickname: "면접관2", Role: room.RoleInterviewer, Avatar: "girl"},
		{MemberID: "m3", Nickname: "면접자1", Role: room.RoleInterviewee, Avatar: "boy"},
		{MemberID: "m4", Nickname: "면접자2", Role: room.RoleInterviewee, Avatar: "girl"},
	}, nil
}
