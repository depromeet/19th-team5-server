// Command realtime runs the interview room WebSocket and voice SFU server
// against core: tickets are verified with core's JWKS and reservations are
// loaded from core over gRPC.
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
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
	"uuid"

	"github.com/depromeet/19th-team5-server/services/realtime/internal/interview"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/lobby"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/room"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/space"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/ticket"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/voice/media/pion"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/voice/signaling"
	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/credentials/insecure"
	"google.golang.org/grpc/status"

	"github.com/depromeet/19th-team5-server/services/realtime/internal/interviewpb"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/lobbypb"
	"google.golang.org/genproto/googleapis/rpc/errdetails"
	"google.golang.org/protobuf/types/known/timestamppb"
)

// coreTokenEnv names the environment variable with the shared gRPC token, so
// that the token does not show up in the process list.
const coreTokenEnv = "REALTIME_CORE_TOKEN"

const coreCallTimeout = 5 * time.Second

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

	coreConn, err := dialCore(cfg.coreAddr, cfg.coreToken)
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
	tcpListener, err := lc.Listen(ctx, "tcp4", cfg.voiceTCPAddr)
	if err != nil {
		return errors.Join(err, udpConn.Close())
	}
	driver := pion.NewDriver(udpConn, tcpListener, pion.Options{PublicIP: cfg.voicePublicIP})
	voiceSrv := signaling.NewServer(driver, logger)
	core := coreClient{core: interviewpb.NewInterviewServiceClient(coreConn)}
	lobbyCore := lobbyClient{core: lobbypb.NewLobbyServiceClient(coreConn)}
	var coreTracker asyncTracker

	roomSrv := room.NewServer(verifier, core, room.Options{
		Logger:             logger,
		OriginPatterns:     cfg.originPatterns,
		AttendanceRecorder: core,
		DropoutReporter:    core,
		DemoInterviewIDs:   cfg.demoInterviewIDs,
		NewVoiceRoom: func(send func(ctx context.Context, participantID string, msg []byte)) room.VoiceRoom {
			return voiceSrv.NewRoom(send)
		},
		NewSpaceRoom: func(send func(ctx context.Context, participantID string, msg []byte)) room.SpaceRoom {
			return space.NewRoom(send)
		},
		NewInterviewRoom: interviewRoomFactory(cfg.demoInterviewIDs, core, &coreTracker, logger),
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
	if t.closed {
		t.mu.Unlock()
		return
	}
	t.wg.Add(1)
	t.mu.Unlock()
	go func() {
		defer t.wg.Done()
		fn()
	}()
}

func (t *asyncTracker) closeAndWait() {
	t.mu.Lock()
	t.closed = true
	t.mu.Unlock()
	t.wg.Wait()
}

// interviewReporter reports what happens in an interview. Rooms report
// concurrently, so implementations must be safe for simultaneous use by
// multiple goroutines.
type interviewReporter interface {
	// CreateInterviewQuestion saves q and returns its ID. It returns an error
	// wrapping [interview.ErrInvalidQuestion] if the text is invalid.
	CreateInterviewQuestion(ctx context.Context, interviewID string, q interview.Question) (string, error)
	FinishInterview(ctx context.Context, interviewID string, finishTime time.Time) error
	CancelInterview(ctx context.Context, interviewID, reason string, cancelTime time.Time) error
}

// interviewRoomFactory returns a factory that starts each room's interview
// with its reserved timetable and counts the reserved interviewees. When an
// interview finishes or is canceled, the room reports it to reporter on a
// goroutine tracked by tracker. Questions are saved through reporter before the
// room shares them. Rooms listed in demoInterviewIDs ignore their
// start time, wait for an interviewer to start them, and report nothing.
func interviewRoomFactory(demoInterviewIDs []string, reporter interviewReporter, tracker *asyncTracker, logger *slog.Logger) room.InterviewRoomFactory {
	report := func(ctx context.Context, interviewID, outcome string, call func(ctx context.Context) error) {
		tracker.goRun(func() {
			callCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), coreCallTimeout)
			defer cancel()
			if err := call(callCtx); err != nil {
				logger.WarnContext(ctx, "report interview outcome failed", "interviewId", interviewID, "outcome", outcome, "err", err)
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
			OnStageChange:        onStageChange,
		}
		if !demo {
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
			opts.OnCancel = func(ctx context.Context, reason string, cancelTime time.Time) {
				report(ctx, interviewID, reason, func(ctx context.Context) error {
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

// dialCore returns a connection to the core gRPC server at target that sends
// token with every call, without TLS (ADR-0009). It does not connect until
// the first call. Call Close on the connection when done.
func dialCore(target, token string) (*grpc.ClientConn, error) {
	return grpc.NewClient(target,
		grpc.WithTransportCredentials(insecure.NewCredentials()),
		grpc.WithPerRPCCredentials(bearerToken(token)),
	)
}

// bearerToken sends the shared token as "authorization: Bearer <token>".
type bearerToken string

func (t bearerToken) GetRequestMetadata(context.Context, ...string) (map[string]string, error) {
	return map[string]string{"authorization": "Bearer " + string(t)}, nil
}

// RequireTransportSecurity returns false because v1 has no TLS (ADR-0009).
func (bearerToken) RequireTransportSecurity() bool {
	return false
}

// coreClient talks to core's InterviewService over gRPC.
type coreClient struct {
	core interviewpb.InterviewServiceClient
}

func mapCoreError(err error) error {
	switch status.Code(err) {
	case codes.FailedPrecondition:
		return fmt.Errorf("%w: %w", room.ErrNotOpen, err)
	case codes.NotFound, codes.InvalidArgument:
		return fmt.Errorf("%w: %w", room.ErrNotFound, err)
	}
	return err
}

// Reservation returns the reservation of the interview with interviewID. It
// maps FAILED_PRECONDITION to [room.ErrNotOpen], NOT_FOUND and
// INVALID_ARGUMENT to [room.ErrNotFound], and rejects a response that breaks
// the contract's validity rules (RFC-0001).
func (c coreClient) Reservation(ctx context.Context, interviewID string) (room.Reservation, error) {
	resp, err := c.core.GetInterview(ctx, &interviewpb.GetInterviewRequest{Name: "interviews/" + interviewID})
	if err != nil {
		return room.Reservation{}, mapCoreError(err)
	}
	return reservationFromProto(resp)
}

// RecordAttendance records a participant's first attendance in the waiting
// room, using the same gRPC status mapping as [coreClient.Reservation].
func (c coreClient) RecordAttendance(ctx context.Context, interviewID, memberID string, attendTime time.Time) error {
	_, err := c.core.RecordAttendance(ctx, &interviewpb.RecordAttendanceRequest{
		Name:       "interviews/" + interviewID,
		MemberId:   memberID,
		AttendTime: timestamppb.New(attendTime),
	})
	if err != nil {
		return mapCoreError(err)
	}
	return nil
}

// ReportDropout reports that a participant's grace period expired during
// SEATING or INTERVIEWING.
func (c coreClient) ReportDropout(ctx context.Context, interviewID, memberID string, dropoutTime time.Time) error {
	_, err := c.core.ReportDropout(ctx, &interviewpb.ReportDropoutRequest{
		Name:        "interviews/" + interviewID,
		MemberId:    memberID,
		DropoutTime: timestamppb.New(dropoutTime),
	})
	return err
}

// FinishInterview reports that an interview finished and records the actual
// finish time.
func (c coreClient) FinishInterview(ctx context.Context, interviewID string, finishTime time.Time) error {
	_, err := c.core.FinishInterview(ctx, &interviewpb.FinishInterviewRequest{
		Name:       "interviews/" + interviewID,
		FinishTime: timestamppb.New(finishTime),
	})
	return err
}

// CancelInterview reports that an interview was canceled by the realtime server.
func (c coreClient) CancelInterview(ctx context.Context, interviewID, reason string, cancelTime time.Time) error {
	var pbReason interviewpb.CancelInterviewRequest_Reason
	switch reason {
	case "INSUFFICIENT_PARTICIPANTS":
		pbReason = interviewpb.CancelInterviewRequest_INSUFFICIENT_PARTICIPANTS
	case "ROLE_EMPTY":
		pbReason = interviewpb.CancelInterviewRequest_ROLE_EMPTY
	}
	_, err := c.core.CancelInterview(ctx, &interviewpb.CancelInterviewRequest{
		Name:       "interviews/" + interviewID,
		Reason:     pbReason,
		CancelTime: timestamppb.New(cancelTime),
	})
	return err
}

// CreateInterviewQuestion saves q and returns the ID core assigns. It maps
// INVALID_ARGUMENT to [interview.ErrInvalidQuestion].
func (c coreClient) CreateInterviewQuestion(ctx context.Context, interviewID string, q interview.Question) (string, error) {
	resp, err := c.core.CreateInterviewQuestion(ctx, &interviewpb.CreateInterviewQuestionRequest{
		Parent: "interviews/" + interviewID,
		InterviewQuestion: &interviewpb.InterviewQuestion{
			InterviewerMemberId: q.InterviewerMemberID,
			TargetMemberId:      q.TargetMemberID,
			Text:                q.Text,
			AskTime:             timestamppb.New(q.AskTime),
		},
		RequestId: uuid.New().String(),
	})
	if status.Code(err) == codes.InvalidArgument {
		return "", fmt.Errorf("%w: %w", interview.ErrInvalidQuestion, err)
	}
	if err != nil {
		return "", err
	}
	return resp.GetQuestionId(), nil
}

// reservationFromProto converts a GetInterview response and rejects one that
// breaks the contract's validity rules (RFC-0001, RFC-0002).
func reservationFromProto(in *interviewpb.Interview) (room.Reservation, error) {
	if err := in.GetStartTime().CheckValid(); err != nil {
		return room.Reservation{}, fmt.Errorf("invalid start_time: %w", err)
	}
	if err := in.GetDuration().CheckValid(); err != nil {
		return room.Reservation{}, fmt.Errorf("invalid duration: %w", err)
	}
	duration := in.GetDuration().AsDuration()
	if duration <= 0 {
		return room.Reservation{}, fmt.Errorf("invalid duration: %v is not positive", duration)
	}
	startTime := in.GetStartTime().AsTime()
	if err := in.GetWaitingRoomOpenTime().CheckValid(); err != nil {
		return room.Reservation{}, fmt.Errorf("invalid waiting_room_open_time: %w", err)
	}
	openTime := in.GetWaitingRoomOpenTime().AsTime()
	if openTime.After(startTime) {
		return room.Reservation{}, fmt.Errorf("invalid waiting_room_open_time %v: after start_time %v", openTime, startTime)
	}
	out := room.Reservation{
		Members: make([]room.Member, 0, len(in.GetParticipants())),
		Schedule: room.Schedule{
			WaitingRoomOpenTime: openTime,
			StartTime:           startTime,
			Duration:            duration,
		},
	}
	for _, p := range in.GetParticipants() {
		var role room.Role
		switch p.GetRole() {
		case interviewpb.Participant_INTERVIEWER:
			role = room.RoleInterviewer
		case interviewpb.Participant_INTERVIEWEE:
			role = room.RoleInterviewee
		default:
			return room.Reservation{}, fmt.Errorf("participant %q has invalid role %v", p.GetMemberId(), p.GetRole())
		}
		var careerLevel string
		switch p.GetCareerLevel() {
		case interviewpb.Participant_CAREER_LEVEL_UNSPECIFIED:
		case interviewpb.Participant_UNDER_1Y:
			careerLevel = "UNDER_1Y"
		case interviewpb.Participant_Y1_TO_3:
			careerLevel = "Y1_TO_3"
		case interviewpb.Participant_OVER_3Y:
			careerLevel = "OVER_3Y"
		default:
			return room.Reservation{}, fmt.Errorf("participant %q has invalid career_level %v", p.GetMemberId(), p.GetCareerLevel())
		}
		switch {
		case p.GetMemberId() == "":
			return room.Reservation{}, errors.New("participant has empty member_id")
		case p.GetAvatarId() <= 0:
			return room.Reservation{}, fmt.Errorf("participant %q has invalid avatar_id %d", p.GetMemberId(), p.GetAvatarId())
		case p.GetIntervieweeCount() < 0:
			return room.Reservation{}, fmt.Errorf("participant %q has negative interviewee_count %d", p.GetMemberId(), p.GetIntervieweeCount())
		case p.GetInterviewerCount() < 0:
			return room.Reservation{}, fmt.Errorf("participant %q has negative interviewer_count %d", p.GetMemberId(), p.GetInterviewerCount())
		}
		out.Members = append(out.Members, room.Member{
			MemberID:         p.GetMemberId(),
			Nickname:         p.GetNickname(),
			Role:             role,
			Avatar:           strconv.Itoa(int(p.GetAvatarId())),
			CareerLevel:      careerLevel,
			IntervieweeCount: int(p.GetIntervieweeCount()),
			InterviewerCount: int(p.GetInterviewerCount()),
		})
	}
	return out, nil
}

// lobbyClient talks to core's LobbyService over gRPC.
type lobbyClient struct {
	core lobbypb.LobbyServiceClient
}

// Member loads the public profile for memberID. It maps FAILED_PRECONDITION,
// NOT_FOUND, and INVALID_ARGUMENT to [lobby.ErrForbidden], and rejects a
// response that breaks the contract's validity rules (RFC-0003).
func (c lobbyClient) Member(ctx context.Context, memberID string) (lobby.Member, error) {
	resp, err := c.core.GetMember(ctx, &lobbypb.GetMemberRequest{Name: "members/" + memberID})
	if err != nil {
		switch status.Code(err) {
		case codes.FailedPrecondition, codes.NotFound, codes.InvalidArgument:
			return lobby.Member{}, fmt.Errorf("%w: %w", lobby.ErrForbidden, err)
		}
		return lobby.Member{}, err
	}
	return memberFromProto(memberID, resp)
}

func memberFromProto(memberID string, in *lobbypb.Member) (lobby.Member, error) {
	var careerLevel string
	switch in.GetCareerLevel() {
	case lobbypb.Member_CAREER_LEVEL_UNSPECIFIED:
	case lobbypb.Member_UNDER_1Y:
		careerLevel = "UNDER_1Y"
	case lobbypb.Member_Y1_TO_3:
		careerLevel = "Y1_TO_3"
	case lobbypb.Member_OVER_3Y:
		careerLevel = "OVER_3Y"
	default:
		return lobby.Member{}, fmt.Errorf("member %q has invalid career_level %v", memberID, in.GetCareerLevel())
	}
	switch {
	case in.GetNickname() == "":
		return lobby.Member{}, fmt.Errorf("member %q has empty nickname", memberID)
	case in.GetAvatarId() <= 0:
		return lobby.Member{}, fmt.Errorf("member %q has invalid avatar_id %d", memberID, in.GetAvatarId())
	case in.GetIntervieweeCount() < 0:
		return lobby.Member{}, fmt.Errorf("member %q has negative interviewee_count %d", memberID, in.GetIntervieweeCount())
	case in.GetInterviewerCount() < 0:
		return lobby.Member{}, fmt.Errorf("member %q has negative interviewer_count %d", memberID, in.GetInterviewerCount())
	}
	return lobby.Member{
		MemberID:         memberID,
		Nickname:         in.GetNickname(),
		Avatar:           strconv.Itoa(int(in.GetAvatarId())),
		CareerLevel:      careerLevel,
		IntervieweeCount: int(in.GetIntervieweeCount()),
		InterviewerCount: int(in.GetInterviewerCount()),
	}, nil
}

const (
	lobbyErrorDomain     = "depromeet.lobby.v1"
	profanityErrorReason = "PROFANITY_DETECTED"
)

// CreateChatMessage validates and persists a world chat message via core. It
// maps INVALID_ARGUMENT with ErrorInfo(PROFANITY_DETECTED, depromeet.lobby.v1)
// to [lobby.ErrProfanity], other INVALID_ARGUMENT errors to
// [lobby.ErrInvalidChatText], NOT_FOUND to [lobby.ErrReplyTargetNotFound], and
// PERMISSION_DENIED to [lobby.ErrForbidden] (RFC-0003).
func (c lobbyClient) CreateChatMessage(ctx context.Context, in lobby.ChatMessageInput) (lobby.ChatMessage, error) {
	resp, err := c.core.CreateChatMessage(ctx, &lobbypb.CreateChatMessageRequest{
		ChatMessage: &lobbypb.ChatMessage{
			MemberId:             in.MemberID,
			Text:                 in.Text,
			ReplyTargetMessageId: in.ReplyTargetMessageID,
		},
		RequestId: uuid.New().String(),
	})
	if err != nil {
		switch status.Code(err) {
		case codes.InvalidArgument:
			if isProfanityError(err) {
				return lobby.ChatMessage{}, fmt.Errorf("%w: %w", lobby.ErrProfanity, err)
			}
			return lobby.ChatMessage{}, fmt.Errorf("%w: %w", lobby.ErrInvalidChatText, err)
		case codes.NotFound:
			return lobby.ChatMessage{}, fmt.Errorf("%w: %w", lobby.ErrReplyTargetNotFound, err)
		case codes.PermissionDenied:
			return lobby.ChatMessage{}, fmt.Errorf("%w: %w", lobby.ErrForbidden, err)
		}
		return lobby.ChatMessage{}, err
	}
	return chatMessageFromProto(resp, in.ReplyTargetMessageID != "")
}

func isProfanityError(err error) bool {
	for _, detail := range status.Convert(err).Details() {
		if info, ok := detail.(*errdetails.ErrorInfo); ok {
			if info.GetReason() == profanityErrorReason && info.GetDomain() == lobbyErrorDomain {
				return true
			}
		}
	}
	return false
}

func chatMessageFromProto(in *lobbypb.ChatMessage, wantReply bool) (lobby.ChatMessage, error) {
	switch {
	case in.GetName() == "":
		return lobby.ChatMessage{}, errors.New("chat message has empty name")
	case in.GetMessageId() == "":
		return lobby.ChatMessage{}, errors.New("chat message has empty message_id")
	case in.GetSenderNickname() == "":
		return lobby.ChatMessage{}, errors.New("chat message has empty sender_nickname")
	case in.GetText() == "":
		return lobby.ChatMessage{}, errors.New("chat message has empty text")
	}
	if err := in.GetCreateTime().CheckValid(); err != nil {
		return lobby.ChatMessage{}, fmt.Errorf("invalid create_time: %w", err)
	}
	out := lobby.ChatMessage{
		MessageID:      in.GetMessageId(),
		SenderNickname: in.GetSenderNickname(),
		Text:           in.GetText(),
		CreateTime:     in.GetCreateTime().AsTime(),
	}
	rt := in.GetReplyTarget()
	if wantReply && rt == nil {
		return lobby.ChatMessage{}, errors.New("chat reply response missing reply_target")
	}
	if rt != nil {
		switch {
		case rt.GetMessageId() == "":
			return lobby.ChatMessage{}, errors.New("reply_target has empty message_id")
		case rt.GetSenderNickname() == "":
			return lobby.ChatMessage{}, errors.New("reply_target has empty sender_nickname")
		case rt.GetText() == "":
			return lobby.ChatMessage{}, errors.New("reply_target has empty text")
		}
		out.ReplyTarget = &lobby.ChatReply{
			MessageID:      rt.GetMessageId(),
			SenderNickname: rt.GetSenderNickname(),
			Text:           rt.GetText(),
		}
	}
	return out, nil
}
