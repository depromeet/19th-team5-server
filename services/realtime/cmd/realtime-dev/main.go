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

const (
	// devStartDelay is how long after a room is created its interview
	// starts, so WAITING can be tried locally.
	devStartDelay = 30 * time.Second
	// seatingDuration is a progress rule of realtime, not reservation data.
	seatingDuration = time.Minute
)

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
	driver := pion.NewDriver(udpConn, tcpListener, pion.Options{})
	voiceSrv := signaling.NewServer(driver, logger)

	roomSrv := room.NewServer(devTicketVerifier{}, devReservationStore{}, room.Options{
		Logger:         logger,
		OriginPatterns: originPatterns,
		NewVoiceRoom: func(send func(ctx context.Context, participantID string, msg []byte)) room.VoiceRoom {
			return voiceSrv.NewRoom(send)
		},
		NewSpaceRoom: func(send func(ctx context.Context, participantID string, msg []byte)) room.SpaceRoom {
			return space.NewRoom(send, logger)
		},
		NewInterviewRoom: newInterviewRoom(logger),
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

// devReservationStore returns four fixed participants for any interview ID,
// with an interview that starts devStartDelay after the room is created.
type devReservationStore struct{}

func (devReservationStore) Reservation(_ context.Context, _ string) (room.Reservation, error) {
	return room.Reservation{
		Members: []room.Member{
			{MemberID: "m1", Nickname: "면접관1", Role: room.RoleInterviewer, Avatar: "1"},
			{MemberID: "m2", Nickname: "면접관2", Role: room.RoleInterviewer, Avatar: "2"},
			{MemberID: "m3", Nickname: "면접자1", Role: room.RoleInterviewee, Avatar: "1"},
			{MemberID: "m4", Nickname: "면접자2", Role: room.RoleInterviewee, Avatar: "2"},
		},
		Schedule: room.Schedule{
			StartTime:      time.Now().Add(devStartDelay),
			CommonDuration: 5 * time.Minute,
			CustomDuration: 5 * time.Minute,
			FreeDuration:   5 * time.Minute,
		},
	}, nil
}

// newInterviewRoom starts each room's interview with its reserved timetable
// and counts the reserved interviewees.
func newInterviewRoom(logger *slog.Logger) room.InterviewRoomFactory {
	return func(send func(ctx context.Context, participantID string, msg []byte), res room.Reservation) room.InterviewRoom {
		interviewees := 0
		for _, m := range res.Members {
			if m.Role == room.RoleInterviewee {
				interviewees++
			}
		}
		return interview.NewRoom(send, interview.Options{
			Schedule: interview.Schedule{
				StartTime:       res.Schedule.StartTime,
				SeatingDuration: seatingDuration,
				CommonDuration:  res.Schedule.CommonDuration,
				CustomDuration:  res.Schedule.CustomDuration,
				FreeDuration:    res.Schedule.FreeDuration,
			},
			ExpectedInterviewees: interviewees,
			Logger:               logger,
		})
	}
}
