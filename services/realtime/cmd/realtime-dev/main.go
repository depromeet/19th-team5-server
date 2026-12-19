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
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/depromeet/19th-team5-server/services/realtime/internal/interview"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/lobby"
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
)

func main() {
	httpAddr := flag.String("http_addr", "127.0.0.1:8080", "HTTP listen address")
	voiceUDPAddr := flag.String("voice_udp_addr", "127.0.0.1:50000", "voice UDP listen address")
	voiceTCPAddr := flag.String("voice_tcp_addr", "127.0.0.1:50000", "voice TCP listen address")
	origins := flag.String("origins", "", "comma-separated allowed WebSocket origin patterns")
	startDelay := flag.Duration("start_delay", devStartDelay, "delay before SEATING starts")
	flag.Parse()

	logger := slog.New(slog.NewTextHandler(os.Stderr, nil))

	var originPatterns []string
	for p := range strings.SplitSeq(*origins, ",") {
		if p = strings.TrimSpace(p); p != "" {
			originPatterns = append(originPatterns, p)
		}
	}

	if err := run(logger, *httpAddr, *voiceUDPAddr, *voiceTCPAddr, originPatterns, *startDelay); err != nil {
		logger.Error("realtime-dev server failed", "err", err)
		os.Exit(1)
	}
}

func run(logger *slog.Logger, httpAddr, voiceUDPAddr, voiceTCPAddr string, originPatterns []string, startDelay time.Duration) error {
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

	roomSrv := room.NewServer(devTicketVerifier{}, devReservationStore{startDelay: startDelay}, room.Options{
		Logger:         logger,
		OriginPatterns: originPatterns,
		NewVoiceRoom: func(send func(ctx context.Context, participantID string, msg []byte)) room.VoiceRoom {
			return voiceSrv.NewRoom(send)
		},
		NewSpaceRoom: func(send func(ctx context.Context, participantID string, msg []byte)) room.SpaceRoom {
			return space.NewRoom(send)
		},
		NewInterviewRoom: newInterviewRoom,
	})

	lobbySrv := lobby.NewServer(devTicketVerifier{}, devMemberStore{}, lobby.Options{
		Logger:         logger,
		OriginPatterns: originPatterns,
		ChatStore:      newDevChatStore(),
		NewSpaceRoom: func(send func(ctx context.Context, participantID string, msg []byte)) lobby.SpaceRoom {
			return space.NewRoom(send)
		},
	})

	mux := http.NewServeMux()
	mux.Handle("/ws", roomSrv)
	mux.Handle("/ws/lobby", lobbySrv)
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
	if err := lobbySrv.Shutdown(shutdownCtx); err != nil {
		logger.Warn("lobby server shutdown failed", "err", err)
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
// with an interview that starts startDelay after the room is created.
type devReservationStore struct {
	startDelay time.Duration
}

func (s devReservationStore) Reservation(_ context.Context, _ string) (room.Reservation, error) {
	return room.Reservation{
		Members: []room.Member{
			{MemberID: "m1", Nickname: "면접관1", Role: room.RoleInterviewer, Avatar: "1", CareerLevel: "OVER_3Y", IntervieweeCount: 1, InterviewerCount: 3},
			{MemberID: "m2", Nickname: "면접관2", Role: room.RoleInterviewer, Avatar: "2", CareerLevel: "Y1_TO_3", IntervieweeCount: 2, InterviewerCount: 1},
			{MemberID: "m3", Nickname: "면접자1", Role: room.RoleInterviewee, Avatar: "1", CareerLevel: "UNDER_1Y", IntervieweeCount: 0, InterviewerCount: 0},
			{MemberID: "m4", Nickname: "면접자2", Role: room.RoleInterviewee, Avatar: "2", IntervieweeCount: 1, InterviewerCount: 0},
		},
		Schedule: room.Schedule{
			WaitingRoomOpenTime: time.Now(),
			StartTime:           time.Now().Add(s.startDelay),
			// One minute of seating and 15 minutes of interviewing.
			Duration: 16 * time.Minute,
		},
	}, nil
}

type devMemberStore struct{}

func (devMemberStore) Member(_ context.Context, memberID string) (lobby.Member, error) {
	avatar := "1"
	career := "Y1_TO_3"
	if len(memberID)%2 == 0 {
		avatar = "2"
		career = ""
	}
	return lobby.Member{
		MemberID:         memberID,
		Nickname:         "로비_" + memberID,
		Avatar:           avatar,
		CareerLevel:      career,
		IntervieweeCount: 1,
		InterviewerCount: 2,
	}, nil
}

type devChatStore struct {
	mu       sync.Mutex
	nextID   int
	messages map[string]lobby.ChatMessage
}

func newDevChatStore() *devChatStore {
	return &devChatStore{
		messages: make(map[string]lobby.ChatMessage),
	}
}

func (s *devChatStore) CreateChatMessage(_ context.Context, in lobby.ChatMessageInput) (lobby.ChatMessage, error) {
	s.mu.Lock()
	defer s.mu.Unlock()

	var replyTarget *lobby.ChatReply
	if in.ReplyTargetMessageID != "" {
		orig, ok := s.messages[in.ReplyTargetMessageID]
		if !ok {
			return lobby.ChatMessage{}, lobby.ErrReplyTargetNotFound
		}
		replyTarget = &lobby.ChatReply{
			MessageID:      orig.MessageID,
			SenderNickname: orig.SenderNickname,
			Text:           orig.Text,
		}
	}
	s.nextID++
	msg := lobby.ChatMessage{
		MessageID:      strconv.Itoa(s.nextID),
		SenderNickname: "로비_" + in.MemberID,
		Text:           in.Text,
		CreateTime:     time.Now(),
		ReplyTarget:    replyTarget,
	}
	s.messages[msg.MessageID] = msg
	return msg, nil
}

// newInterviewRoom starts each room's interview with its reserved timetable
// and counts the reserved interviewees.
func newInterviewRoom(send func(ctx context.Context, participantID string, msg []byte), onStageChange func(ctx context.Context, stage string), _ string, res room.Reservation) room.InterviewRoom {
	var interviewees int
	for _, m := range res.Members {
		if m.Role == room.RoleInterviewee {
			interviewees++
		}
	}
	return interview.NewRoom(send, interview.Options{
		Schedule:             interview.Schedule(res.Schedule),
		ExpectedInterviewees: interviewees,
		OnStageChange:        onStageChange,
	})
}
