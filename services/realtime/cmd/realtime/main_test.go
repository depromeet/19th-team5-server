package main

import (
	"context"
	"encoding/base64"
	"encoding/json/v2"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/http"
	"net/netip"
	"os"
	"strings"
	"sync"
	"testing"
	"testing/synctest"
	"time"
	"uuid"

	"github.com/coder/websocket"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/interview"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/lobby"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/room"
	"github.com/google/go-cmp/cmp"
	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/metadata"
	"google.golang.org/grpc/status"
	"google.golang.org/protobuf/testing/protocmp"

	"github.com/depromeet/19th-team5-server/services/realtime/internal/interviewpb"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/lobbypb"
	"google.golang.org/genproto/googleapis/rpc/errdetails"
	"google.golang.org/protobuf/types/known/durationpb"
	"google.golang.org/protobuf/types/known/timestamppb"
)

func TestSplitList(t *testing.T) {
	// Compose passes an empty value when the variable is unset, and operators
	// may leave spaces or a trailing comma.
	in := " 5, ,7 ,"
	got := splitList(in)
	if diff := cmp.Diff([]string{"5", "7"}, got); diff != "" {
		t.Errorf("splitList(%q) mismatch (-want +got):\n%s", in, diff)
	}
}

func TestInterviewRoomFactory(t *testing.T) {
	demoIDs := []string{"5", "7"}
	tests := []struct {
		name        string
		interviewID string
		want        string
	}{
		// With two reserved interviewees, one sitting keeps SEATING.
		{name: "counts_interviewees", interviewID: "31", want: "SEATING"},
		// A listed demo room waits even though its start time has passed.
		{name: "demo_room_waits", interviewID: "7", want: "WAITING"},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				var (
					mu   sync.Mutex
					sent [][]byte
				)
				send := func(_ context.Context, _ string, msg []byte) {
					mu.Lock()
					sent = append(sent, msg)
					mu.Unlock()
				}
				ir := interviewRoomFactory(demoIDs, &fakeInterviewReporter{}, &asyncTracker{}, slog.New(slog.DiscardHandler))(send, nil, tt.interviewID, room.Reservation{
					Members: []room.Member{
						{MemberID: "m1", Role: room.RoleInterviewer},
						{MemberID: "m2", Role: room.RoleInterviewee},
						{MemberID: "m3", Role: room.RoleInterviewee},
					},
					Schedule: room.Schedule{
						StartTime: time.Now(),
						Duration:  4 * time.Minute,
					},
				})
				defer ir.Close()
				ctx := context.WithoutCancel(t.Context())
				ir.Join(ctx, "p1", "m1", string(room.RoleInterviewer))
				ir.Join(ctx, "p2", "m2", string(room.RoleInterviewee))
				ir.Join(ctx, "p3", "m3", string(room.RoleInterviewee))
				ir.Receive(ctx, "p2", []byte(`{"type":"interview.sit"}`))
				synctest.Wait()

				var stage string
				mu.Lock()
				for _, m := range sent {
					var msg struct {
						Type    string `json:"type"`
						Payload struct {
							Stage string `json:"stage"`
						} `json:"payload"`
					}
					if err := json.Unmarshal(m, &msg); err != nil {
						t.Fatalf("json.Unmarshal(%s) error = %v", m, err)
					}
					if msg.Type == "interview.state" {
						stage = msg.Payload.Stage
					}
				}
				mu.Unlock()
				if stage != tt.want {
					t.Errorf("interviewRoomFactory(%q)(_, %q, _): last interview.state stage = %q, want %q", demoIDs, tt.interviewID, stage, tt.want)
				}
			})
		})
	}
}

// TestRunWithLocalCore joins a room with a ticket issued by a local core, so
// that core's JWKS and tickets are checked against the real issuer. Start core
// as its README says and set REALTIME_TEST_CORE_URL (for example
// http://localhost:8080). Core has no gRPC server yet, so a fake serves
// GetInterview.
func TestRunWithLocalCore(t *testing.T) {
	coreURL := os.Getenv("REALTIME_TEST_CORE_URL")
	if coreURL == "" {
		t.Skip("REALTIME_TEST_CORE_URL is not set")
	}
	ctx := t.Context()

	var tokens struct {
		AccessToken string `json:"accessToken"`
	}
	email := fmt.Sprintf("realtime-%d@example.com", time.Now().UnixNano())
	verificationToken := verifyEmail(ctx, t, coreURL, email)
	postJSON(ctx, t, coreURL+"/api/v1/auth/signup", "", map[string]any{
		"email": email, "password": "realtime-test-1234", "verificationToken": verificationToken,
		"privacyConsent": map[string]any{"agreed": true, "version": currentPrivacyVersion(ctx, t, coreURL)},
	}, &tokens)
	memberID := jwtSubject(t, tokens.AccessToken)

	var lc net.ListenConfig
	lis, err := lc.Listen(ctx, "tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("Listen() error = %v", err)
	}
	gs := grpc.NewServer()
	interviewpb.RegisterInterviewServiceServer(gs, &fakeInterviewServer{resp: &interviewpb.Interview{
		Name:                "interviews/31",
		WaitingRoomOpenTime: timestamppb.New(time.Now()),
		StartTime:           timestamppb.New(time.Now().Add(time.Hour)),
		Duration:            durationpb.New(4 * time.Minute),
		Participants: []*interviewpb.Participant{
			{MemberId: memberID, Nickname: "면접관", Role: interviewpb.Participant_INTERVIEWER, AvatarId: 1},
		},
	}})
	go func() {
		// Serve returns after Stop; its error carries nothing for the test.
		_ = gs.Serve(lis)
	}()
	t.Cleanup(gs.Stop)

	httpAddr := freeTCPAddr(ctx, t)
	runCtx, cancel := context.WithCancel(ctx)
	done := make(chan error, 1)
	go func() {
		done <- run(runCtx, slog.New(slog.DiscardHandler), config{
			httpAddr:       httpAddr,
			voiceUDPAddr:   "127.0.0.1:0",
			voiceTCPAddr:   "127.0.0.1:0",
			jwksURL:        coreURL + "/.well-known/jwks.json",
			ticketIssuer:   coreURL,
			ticketAudience: "ws://localhost:8081",
			coreAddr:       lis.Addr().String(),
			coreToken:      "secret",
		})
	}()
	t.Cleanup(func() {
		cancel()
		if err := <-done; err != nil {
			t.Errorf("run() error = %v", err)
		}
	})

	// The verifier rejects tickets issued before it started.
	waitListening(ctx, t, httpAddr)
	var issued struct {
		Ticket string `json:"ticket"`
	}
	postJSON(ctx, t, coreURL+"/api/v1/auth/ws-ticket", tokens.AccessToken, nil, &issued)
	ws, resp, err := websocket.Dial(ctx, "ws://"+httpAddr+"/ws?ticket="+issued.Ticket, nil)
	if resp != nil && resp.Body != nil {
		// The handshake response body is unused; Close only releases it.
		_ = resp.Body.Close()
	}
	if err != nil {
		t.Fatalf("websocket.Dial() error = %v", err)
	}
	defer func() {
		// CloseNow fails only if the connection is already closed.
		_ = ws.CloseNow()
	}()
	join, err := json.Marshal(map[string]any{"type": "room.join", "payload": map[string]string{"interviewId": "31"}})
	if err != nil {
		t.Fatalf("json.Marshal() error = %v", err)
	}
	if err := ws.Write(ctx, websocket.MessageText, join); err != nil {
		t.Fatalf("Write(room.join) error = %v", err)
	}
	readCtx, cancelRead := context.WithTimeout(ctx, 5*time.Second)
	defer cancelRead()
	for {
		_, data, err := ws.Read(readCtx)
		if err != nil {
			t.Fatalf("Read() before room.joined error = %v", err)
		}
		var msg struct {
			Type string `json:"type"`
		}
		if err := json.Unmarshal(data, &msg); err != nil {
			t.Fatalf("json.Unmarshal(%s) error = %v", data, err)
		}
		if msg.Type == "room.joined" {
			return
		}
	}
}

// verifyEmail verifies email the way signup requires and returns the
// verification token. Core's local and dev profiles fix the code to 111111.
func verifyEmail(ctx context.Context, t *testing.T, coreURL, email string) string {
	t.Helper()
	postJSON(ctx, t, coreURL+"/api/v1/auth/email-verifications", "", map[string]string{"email": email, "purpose": "SIGNUP"}, nil)
	var confirmed struct {
		VerificationToken string `json:"verificationToken"`
	}
	postJSON(ctx, t, coreURL+"/api/v1/auth/email-verifications/confirm", "", map[string]string{"email": email, "purpose": "SIGNUP", "code": "111111"}, &confirmed)
	if confirmed.VerificationToken == "" {
		t.Fatal("email verification returned empty verificationToken")
	}
	return confirmed.VerificationToken
}

// currentPrivacyVersion reads the privacy policy version core currently enforces,
// so signup keeps working when terms.privacy.current is bumped.
func currentPrivacyVersion(ctx context.Context, t *testing.T, coreURL string) string {
	t.Helper()
	url := coreURL + "/api/v1/terms/privacy"
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, url, nil) //nolint:gosec // url comes from REALTIME_TEST_CORE_URL
	if err != nil {
		t.Fatalf("http.NewRequest(%s) error = %v", url, err)
	}
	resp, err := http.DefaultClient.Do(req) //nolint:gosec // url comes from REALTIME_TEST_CORE_URL
	if err != nil {
		t.Fatalf("GET %s error = %v", url, err)
	}
	defer func() {
		_ = resp.Body.Close()
	}()
	var privacy struct {
		Version string `json:"version"`
	}
	if resp.StatusCode/100 != 2 {
		problem, _ := io.ReadAll(resp.Body)
		t.Fatalf("GET %s status = %d, want 2xx; body: %s", url, resp.StatusCode, problem)
	}
	if err := json.UnmarshalRead(resp.Body, &privacy); err != nil || privacy.Version == "" {
		t.Fatalf("GET %s response decode error = %v, version = %q", url, err, privacy.Version)
	}
	return privacy.Version
}

// postJSON posts body to url with an optional bearer token and, when out is
// not nil, decodes the JSON response into out.
func postJSON(ctx context.Context, t *testing.T, url, token string, body, out any) {
	t.Helper()
	data, err := json.Marshal(body)
	if err != nil {
		t.Fatalf("json.Marshal() error = %v", err)
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, url, strings.NewReader(string(data))) //nolint:gosec // url comes from REALTIME_TEST_CORE_URL
	if err != nil {
		t.Fatalf("http.NewRequest(%s) error = %v", url, err)
	}
	req.Header.Set("Content-Type", "application/json")
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	resp, err := http.DefaultClient.Do(req) //nolint:gosec // url comes from REALTIME_TEST_CORE_URL
	if err != nil {
		t.Fatalf("POST %s error = %v", url, err)
	}
	defer func() {
		// The response body is fully read below.
		_ = resp.Body.Close()
	}()
	if resp.StatusCode/100 != 2 {
		// Best-effort read for diagnostics before failing the test.
		problem, _ := io.ReadAll(resp.Body)
		t.Fatalf("POST %s status = %d, want 2xx; body: %s", url, resp.StatusCode, problem)
	}
	if out == nil {
		return
	}
	if err := json.UnmarshalRead(resp.Body, out); err != nil {
		t.Fatalf("POST %s response decode error = %v", url, err)
	}
}

// jwtSubject returns the sub claim of a JWT without verifying it.
func jwtSubject(t *testing.T, jwt string) string {
	t.Helper()
	parts := strings.Split(jwt, ".")
	if len(parts) != 3 {
		t.Fatalf("JWT has %d parts, want 3", len(parts))
	}
	payload, err := base64.RawURLEncoding.DecodeString(parts[1])
	if err != nil {
		t.Fatalf("JWT payload decode error = %v", err)
	}
	var claims struct {
		Sub string `json:"sub"`
	}
	if err := json.Unmarshal(payload, &claims); err != nil {
		t.Fatalf("JWT payload %s decode error = %v", payload, err)
	}
	return claims.Sub
}

// freeTCPAddr returns a loopback address that was free a moment ago, for a
// server that only takes an address.
func freeTCPAddr(ctx context.Context, t *testing.T) string {
	t.Helper()
	var lc net.ListenConfig
	lis, err := lc.Listen(ctx, "tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("Listen() error = %v", err)
	}
	addr := lis.Addr().String()
	if err := lis.Close(); err != nil {
		t.Fatalf("Close() error = %v", err)
	}
	return addr
}

// waitListening waits until a server accepts TCP connections at addr.
func waitListening(ctx context.Context, t *testing.T, addr string) {
	t.Helper()
	var d net.Dialer
	deadline := time.Now().Add(5 * time.Second)
	for {
		conn, err := d.DialContext(ctx, "tcp", addr)
		if err == nil {
			if err := conn.Close(); err != nil {
				t.Fatalf("Close() error = %v", err)
			}
			return
		}
		if time.Now().After(deadline) {
			t.Fatalf("Dial(%s) error = %v", addr, err)
		}
		time.Sleep(50 * time.Millisecond)
	}
}

var (
	testStart = time.Date(2026, 12, 4, 10, 20, 0, 0, time.UTC)
	testOpen  = time.Date(2026, 12, 4, 10, 0, 0, 0, time.UTC)
)

type fakeInterviewServer struct {
	interviewpb.UnimplementedInterviewServiceServer

	resp      *interviewpb.Interview
	err       error
	attendErr error
	cancelErr error
	askErr    error

	mu             sync.Mutex
	gotName        string
	gotAuths       []string
	gotAttendReqs  []*interviewpb.RecordAttendanceRequest
	gotDropoutReqs []*interviewpb.ReportDropoutRequest
	gotFinishReqs  []*interviewpb.FinishInterviewRequest
	gotCancelReqs  []*interviewpb.CancelInterviewRequest
	gotAskReqs     []*interviewpb.CreateInterviewQuestionRequest
}

func (s *fakeInterviewServer) CreateInterviewQuestion(_ context.Context, req *interviewpb.CreateInterviewQuestionRequest) (*interviewpb.InterviewQuestion, error) {
	s.mu.Lock()
	s.gotAskReqs = append(s.gotAskReqs, req)
	s.mu.Unlock()
	if s.askErr != nil {
		return nil, s.askErr
	}
	return &interviewpb.InterviewQuestion{QuestionId: "101"}, nil
}

func (s *fakeInterviewServer) GetInterview(ctx context.Context, req *interviewpb.GetInterviewRequest) (*interviewpb.Interview, error) {
	md, _ := metadata.FromIncomingContext(ctx)
	s.mu.Lock()
	s.gotName = req.GetName()
	s.gotAuths = md.Get("authorization")
	s.mu.Unlock()
	return s.resp, s.err
}

func (s *fakeInterviewServer) RecordAttendance(_ context.Context, req *interviewpb.RecordAttendanceRequest) (*interviewpb.RecordAttendanceResponse, error) {
	s.mu.Lock()
	s.gotAttendReqs = append(s.gotAttendReqs, req)
	s.mu.Unlock()
	if s.attendErr != nil {
		return nil, s.attendErr
	}
	return &interviewpb.RecordAttendanceResponse{}, nil
}

func (s *fakeInterviewServer) ReportDropout(_ context.Context, req *interviewpb.ReportDropoutRequest) (*interviewpb.ReportDropoutResponse, error) {
	s.mu.Lock()
	s.gotDropoutReqs = append(s.gotDropoutReqs, req)
	s.mu.Unlock()
	return &interviewpb.ReportDropoutResponse{}, nil
}

func (s *fakeInterviewServer) FinishInterview(_ context.Context, req *interviewpb.FinishInterviewRequest) (*interviewpb.FinishInterviewResponse, error) {
	s.mu.Lock()
	s.gotFinishReqs = append(s.gotFinishReqs, req)
	s.mu.Unlock()
	return &interviewpb.FinishInterviewResponse{}, nil
}

func (s *fakeInterviewServer) CancelInterview(_ context.Context, req *interviewpb.CancelInterviewRequest) (*interviewpb.CancelInterviewResponse, error) {
	s.mu.Lock()
	s.gotCancelReqs = append(s.gotCancelReqs, req)
	s.mu.Unlock()
	if s.cancelErr != nil {
		return nil, s.cancelErr
	}
	return &interviewpb.CancelInterviewResponse{}, nil
}

// newTestStore serves srv on a loopback TCP port and returns a coreClient
// connected to it with dialCore, so the test goes through the same transport
// as production.
func newTestStore(ctx context.Context, t *testing.T, srv *fakeInterviewServer) coreClient {
	t.Helper()
	var lc net.ListenConfig
	lis, err := lc.Listen(ctx, "tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("Listen() error = %v", err)
	}
	gs := grpc.NewServer()
	interviewpb.RegisterInterviewServiceServer(gs, srv)
	go func() {
		// Serve returns after Stop; its error carries nothing for the test.
		_ = gs.Serve(lis)
	}()
	t.Cleanup(gs.Stop)

	conn, err := dialCore(lis.Addr().String(), "secret")
	if err != nil {
		t.Fatalf("dialCore() error = %v", err)
	}
	t.Cleanup(func() {
		if err := conn.Close(); err != nil {
			t.Errorf("Close() error = %v", err)
		}
	})
	return coreClient{core: interviewpb.NewInterviewServiceClient(conn)}
}

func validResponse() *interviewpb.Interview {
	return &interviewpb.Interview{
		Name:                "interviews/31",
		WaitingRoomOpenTime: timestamppb.New(testOpen),
		StartTime:           timestamppb.New(testStart),
		Duration:            durationpb.New(30 * time.Minute),
		Participants: []*interviewpb.Participant{
			{MemberId: "m1", Nickname: "면접관", Role: interviewpb.Participant_INTERVIEWER, AvatarId: 1, CareerLevel: interviewpb.Participant_OVER_3Y, IntervieweeCount: 1, InterviewerCount: 3},
			{MemberId: "m2", Nickname: "면접자", Role: interviewpb.Participant_INTERVIEWEE, AvatarId: 2, CareerLevel: interviewpb.Participant_Y1_TO_3, IntervieweeCount: 2, InterviewerCount: 0},
			{MemberId: "m3", Nickname: "신입", Role: interviewpb.Participant_INTERVIEWEE, AvatarId: 1, CareerLevel: interviewpb.Participant_UNDER_1Y},
			{MemberId: "m4", Nickname: "미입력", Role: interviewpb.Participant_INTERVIEWER, AvatarId: 2, CareerLevel: interviewpb.Participant_CAREER_LEVEL_UNSPECIFIED},
		},
	}
}

func TestReservationStore(t *testing.T) {
	srv := &fakeInterviewServer{resp: validResponse()}
	store := newTestStore(t.Context(), t, srv)

	got, err := store.Reservation(t.Context(), "31")
	if err != nil {
		t.Fatalf("Reservation() error = %v", err)
	}
	want := room.Reservation{
		Members: []room.Member{
			{MemberID: "m1", Nickname: "면접관", Role: room.RoleInterviewer, Avatar: "1", CareerLevel: "OVER_3Y", IntervieweeCount: 1, InterviewerCount: 3},
			{MemberID: "m2", Nickname: "면접자", Role: room.RoleInterviewee, Avatar: "2", CareerLevel: "Y1_TO_3", IntervieweeCount: 2, InterviewerCount: 0},
			{MemberID: "m3", Nickname: "신입", Role: room.RoleInterviewee, Avatar: "1", CareerLevel: "UNDER_1Y"},
			{MemberID: "m4", Nickname: "미입력", Role: room.RoleInterviewer, Avatar: "2"},
		},
		Schedule: room.Schedule{
			WaitingRoomOpenTime: testOpen,
			StartTime:           testStart,
			Duration:            30 * time.Minute,
		},
	}
	if diff := cmp.Diff(want, got); diff != "" {
		t.Errorf("Reservation() mismatch (-want +got):\n%s", diff)
	}
	srv.mu.Lock()
	defer srv.mu.Unlock()
	if srv.gotName != "interviews/31" {
		t.Errorf("request name = %q, want %q", srv.gotName, "interviews/31")
	}
	if diff := cmp.Diff([]string{"Bearer secret"}, srv.gotAuths); diff != "" {
		t.Errorf("authorization metadata mismatch (-want +got):\n%s", diff)
	}
}

func TestReservationStoreStatusErrors(t *testing.T) {
	tests := []struct {
		name string
		code codes.Code
		want error
	}{
		{name: "failed_precondition", code: codes.FailedPrecondition, want: room.ErrNotOpen},
		{name: "not_found", code: codes.NotFound, want: room.ErrNotFound},
		{name: "unavailable", code: codes.Unavailable},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			store := newTestStore(t.Context(), t, &fakeInterviewServer{err: status.Error(tt.code, "core error")})

			_, err := store.Reservation(t.Context(), "31")
			if err == nil {
				t.Fatal("Reservation() succeeded, want error")
			}
			for _, sentinel := range []error{room.ErrNotOpen, room.ErrNotFound} {
				if got, want := errors.Is(err, sentinel), errors.Is(tt.want, sentinel); got != want {
					t.Errorf("errors.Is(%v, %v) = %t, want %t", err, sentinel, got, want)
				}
			}
		})
	}
}

func TestReservationStoreInvalidResponse(t *testing.T) {
	tests := []struct {
		name   string
		modify func(in *interviewpb.Interview)
	}{
		{
			name:   "missing_start_time",
			modify: func(in *interviewpb.Interview) { in.StartTime = nil },
		},
		{
			name:   "missing_duration",
			modify: func(in *interviewpb.Interview) { in.Duration = nil },
		},
		{
			name:   "zero_duration",
			modify: func(in *interviewpb.Interview) { in.Duration = durationpb.New(0) },
		},
		{
			name:   "unspecified_role",
			modify: func(in *interviewpb.Interview) { in.Participants[0].Role = interviewpb.Participant_ROLE_UNSPECIFIED },
		},
		{
			name:   "empty_member_id",
			modify: func(in *interviewpb.Interview) { in.Participants[0].MemberId = "" },
		},
		{
			name:   "non_positive_avatar_id",
			modify: func(in *interviewpb.Interview) { in.Participants[0].AvatarId = 0 },
		},
		{
			name:   "missing_waiting_room_open_time",
			modify: func(in *interviewpb.Interview) { in.WaitingRoomOpenTime = nil },
		},
		{
			name:   "waiting_room_open_time_after_start_time",
			modify: func(in *interviewpb.Interview) { in.WaitingRoomOpenTime = timestamppb.New(testStart.Add(time.Minute)) },
		},
		{
			name: "unknown_career_level",
			modify: func(in *interviewpb.Interview) {
				in.Participants[0].CareerLevel = interviewpb.Participant_CareerLevel(99)
			},
		},
		{
			name:   "negative_interviewee_count",
			modify: func(in *interviewpb.Interview) { in.Participants[0].IntervieweeCount = -1 },
		},
		{
			name:   "negative_interviewer_count",
			modify: func(in *interviewpb.Interview) { in.Participants[0].InterviewerCount = -1 },
		},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			resp := validResponse()
			tt.modify(resp)
			store := newTestStore(t.Context(), t, &fakeInterviewServer{resp: resp})

			if _, err := store.Reservation(t.Context(), "31"); err == nil {
				t.Error("Reservation() succeeded, want error")
			}
		})
	}
}

func TestParsePublicIP(t *testing.T) {
	input := "::ffff:203.0.113.10"
	got, err := parsePublicIP(input)
	if err != nil {
		t.Fatalf("parsePublicIP(%q) error = %v", input, err)
	}
	want := netip.MustParseAddr("203.0.113.10")
	if got != want {
		t.Errorf("parsePublicIP(%q) = %v, want %v", input, got, want)
	}

	for _, input := range []string{"not-an-ip", "2001:db8::1"} {
		if _, err := parsePublicIP(input); err == nil {
			t.Errorf("parsePublicIP(%q) succeeded, want error", input)
		}
	}
}

func TestCoreClientLifecycleRPCs(t *testing.T) {
	srv := &fakeInterviewServer{resp: validResponse()}
	client := newTestStore(t.Context(), t, srv)

	cancelAt := testOpen.Add(10 * time.Minute)
	dropoutAt := testStart.Add(6 * time.Minute)
	finishAt := testStart.Add(30 * time.Minute)
	if err := client.RecordAttendance(t.Context(), "31", "m1", testOpen); err != nil {
		t.Fatalf("RecordAttendance() error = %v", err)
	}
	if err := client.ReportDropout(t.Context(), "31", "m2", dropoutAt); err != nil {
		t.Fatalf("ReportDropout() error = %v", err)
	}
	if err := client.FinishInterview(t.Context(), "31", finishAt); err != nil {
		t.Fatalf("FinishInterview() error = %v", err)
	}
	if err := client.CancelInterview(t.Context(), "31", "INSUFFICIENT_PARTICIPANTS", cancelAt); err != nil {
		t.Fatalf("CancelInterview(INSUFFICIENT_PARTICIPANTS) error = %v", err)
	}
	if err := client.CancelInterview(t.Context(), "31", "ROLE_EMPTY", dropoutAt); err != nil {
		t.Fatalf("CancelInterview(ROLE_EMPTY) error = %v", err)
	}

	wantAttend := []*interviewpb.RecordAttendanceRequest{{
		Name:       "interviews/31",
		MemberId:   "m1",
		AttendTime: timestamppb.New(testOpen),
	}}
	wantDropout := []*interviewpb.ReportDropoutRequest{{
		Name:        "interviews/31",
		MemberId:    "m2",
		DropoutTime: timestamppb.New(dropoutAt),
	}}
	wantFinish := []*interviewpb.FinishInterviewRequest{{
		Name:       "interviews/31",
		FinishTime: timestamppb.New(finishAt),
	}}
	wantCancel := []*interviewpb.CancelInterviewRequest{
		{
			Name:       "interviews/31",
			Reason:     interviewpb.CancelInterviewRequest_INSUFFICIENT_PARTICIPANTS,
			CancelTime: timestamppb.New(cancelAt),
		},
		{
			Name:       "interviews/31",
			Reason:     interviewpb.CancelInterviewRequest_ROLE_EMPTY,
			CancelTime: timestamppb.New(dropoutAt),
		},
	}
	srv.mu.Lock()
	if diff := cmp.Diff(wantAttend, srv.gotAttendReqs, protocmp.Transform()); diff != "" {
		t.Errorf("RecordAttendance requests mismatch (-want +got):\n%s", diff)
	}
	if diff := cmp.Diff(wantDropout, srv.gotDropoutReqs, protocmp.Transform()); diff != "" {
		t.Errorf("ReportDropout requests mismatch (-want +got):\n%s", diff)
	}
	if diff := cmp.Diff(wantFinish, srv.gotFinishReqs, protocmp.Transform()); diff != "" {
		t.Errorf("FinishInterview requests mismatch (-want +got):\n%s", diff)
	}
	if diff := cmp.Diff(wantCancel, srv.gotCancelReqs, protocmp.Transform()); diff != "" {
		t.Errorf("CancelInterview requests mismatch (-want +got):\n%s", diff)
	}
	srv.mu.Unlock()

	srvErr := &fakeInterviewServer{attendErr: status.Error(codes.FailedPrecondition, "canceled")}
	clientErr := newTestStore(t.Context(), t, srvErr)
	if err := clientErr.RecordAttendance(t.Context(), "31", "m1", testOpen); !errors.Is(err, room.ErrNotOpen) {
		t.Errorf("RecordAttendance(FailedPrecondition) error = %v, want ErrNotOpen", err)
	}
}

type outcomeCall struct {
	InterviewID string
	Reason      string
	At          time.Time
}

// fakeInterviewReporter records what rooms report and fails every report.
type fakeInterviewReporter struct {
	mu       sync.Mutex
	finished []outcomeCall
	canceled []outcomeCall
	asked    []string
}

func (f *fakeInterviewReporter) CreateInterviewQuestion(_ context.Context, interviewID string, _ interview.Question) (string, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.asked = append(f.asked, interviewID)
	return "", errors.New("core unavailable")
}

func (f *fakeInterviewReporter) FinishInterview(_ context.Context, interviewID string, finishTime time.Time) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.finished = append(f.finished, outcomeCall{InterviewID: interviewID, At: finishTime})
	return errors.New("core unavailable")
}

func (f *fakeInterviewReporter) CancelInterview(_ context.Context, interviewID, reason string, cancelTime time.Time) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.canceled = append(f.canceled, outcomeCall{InterviewID: interviewID, Reason: reason, At: cancelTime})
	return errors.New("core unavailable")
}

func TestInterviewRoomFactoryReportsOutcomes(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		var (
			tr   asyncTracker
			logs strings.Builder
		)
		rep := &fakeInterviewReporter{}
		factory := interviewRoomFactory([]string{"7"}, rep, &tr, slog.New(slog.NewTextHandler(&logs, nil)))
		open := time.Now()
		resCancel := room.Reservation{
			Members: []room.Member{{MemberID: "m1", Role: room.RoleInterviewer}},
			Schedule: room.Schedule{
				WaitingRoomOpenTime: open,
				StartTime:           open.Add(20 * time.Minute),
				Duration:            30 * time.Minute,
			},
		}
		noop := func(context.Context, string, []byte) {}
		irReal := factory(noop, nil, "31", resCancel)
		irDemo := factory(noop, nil, "7", resCancel)
		defer irReal.Close()
		defer irDemo.Close()

		ctx := context.WithoutCancel(t.Context())
		irReal.Join(ctx, "p1", "m1", string(room.RoleInterviewer))
		irDemo.Join(ctx, "p1", "m1", string(room.RoleInterviewer))
		time.Sleep(10 * time.Minute)
		synctest.Wait()

		wantCanceled := []outcomeCall{{InterviewID: "31", Reason: "INSUFFICIENT_PARTICIPANTS", At: open.Add(10 * time.Minute)}}
		if diff := cmp.Diff(wantCanceled, rep.canceled); diff != "" {
			t.Errorf("CancelInterview calls diff (-want +got):\n%s", diff)
		}

		// A finished interview is reported for a regular room but not for a demo room.
		start := time.Now()
		resFinish := room.Reservation{
			Members: []room.Member{
				{MemberID: "m1", Role: room.RoleInterviewer},
				{MemberID: "m2", Role: room.RoleInterviewee},
			},
			Schedule: room.Schedule{
				StartTime: start,
				Duration:  5 * time.Minute,
			},
		}
		irRealFinish := factory(noop, nil, "32", resFinish)
		irDemoFinish := factory(noop, nil, "7", resFinish)
		defer irRealFinish.Close()
		defer irDemoFinish.Close()

		irRealFinish.Join(ctx, "p1", "m1", string(room.RoleInterviewer))
		irRealFinish.Join(ctx, "p2", "m2", string(room.RoleInterviewee))
		irDemoFinish.Join(ctx, "p1", "m1", string(room.RoleInterviewer))
		irDemoFinish.Join(ctx, "p2", "m2", string(room.RoleInterviewee))
		irDemoFinish.Receive(ctx, "p1", []byte(`{"type":"interview.advanceStage","payload":{"expectedStage":"WAITING"}}`))
		time.Sleep(5 * time.Minute)
		synctest.Wait()

		wantFinished := []outcomeCall{{InterviewID: "32", At: start.Add(5 * time.Minute)}}
		if diff := cmp.Diff(wantFinished, rep.finished); diff != "" {
			t.Errorf("FinishInterview calls diff (-want +got):\n%s", diff)
		}
		if got := strings.Count(logs.String(), "report interview outcome failed"); got != 2 {
			t.Errorf("failed reports logged = %d, want 2; logs:\n%s", got, logs.String())
		}

		// After closeAndWait the tracker drops new work.
		tr.closeAndWait()
		var runs int
		tr.goRun(func() { runs++ })
		if runs != 0 {
			t.Errorf("asyncTracker runs after closeAndWait = %d, want 0", runs)
		}
	})
}

func TestCoreClientCreateInterviewQuestion(t *testing.T) {
	srv := &fakeInterviewServer{}
	client := newTestStore(t.Context(), t, srv)
	q := interview.Question{InterviewerMemberID: "m1", TargetMemberID: "m2", Text: "q", AskTime: testStart}

	got, err := client.CreateInterviewQuestion(t.Context(), "31", q)
	if err != nil || got != "101" {
		t.Errorf("CreateInterviewQuestion() = (%q, %v), want (%q, nil)", got, err, "101")
	}

	srv.mu.Lock()
	defer srv.mu.Unlock()
	want := []*interviewpb.CreateInterviewQuestionRequest{{
		Parent: "interviews/31",
		InterviewQuestion: &interviewpb.InterviewQuestion{
			InterviewerMemberId: "m1",
			TargetMemberId:      "m2",
			Text:                "q",
			AskTime:             timestamppb.New(testStart),
		},
	}}
	ignoreID := protocmp.IgnoreFields(&interviewpb.CreateInterviewQuestionRequest{}, "request_id")
	if diff := cmp.Diff(want, srv.gotAskReqs, protocmp.Transform(), ignoreID); diff != "" {
		t.Fatalf("CreateInterviewQuestion requests mismatch (-want +got):\n%s", diff)
	}
	id := srv.gotAskReqs[0].GetRequestId()
	if _, err := uuid.Parse(id); err != nil {
		t.Errorf("CreateInterviewQuestion() sent request_id %q, want a UUID: %v", id, err)
	}
}

func TestCoreClientCreateInterviewQuestionErrors(t *testing.T) {
	for _, tt := range []struct {
		code        codes.Code
		wantInvalid bool
	}{
		{codes.InvalidArgument, true},
		{codes.Unavailable, false},
	} {
		client := newTestStore(t.Context(), t, &fakeInterviewServer{askErr: status.Error(tt.code, "failed")})
		_, err := client.CreateInterviewQuestion(t.Context(), "31", interview.Question{AskTime: testStart})
		if err == nil || errors.Is(err, interview.ErrInvalidQuestion) != tt.wantInvalid {
			t.Errorf("CreateInterviewQuestion() with %v error = %v, want ErrInvalidQuestion %t", tt.code, err, tt.wantInvalid)
		}
	}
}

func TestInterviewRoomFactorySavesQuestions(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		var (
			tr   asyncTracker
			logs strings.Builder
		)
		rep := &fakeInterviewReporter{}
		factory := interviewRoomFactory([]string{"7"}, rep, &tr, slog.New(slog.NewTextHandler(&logs, nil)))
		res := room.Reservation{
			Members: []room.Member{
				{MemberID: "m1", Role: room.RoleInterviewer},
				{MemberID: "m2", Role: room.RoleInterviewee},
			},
			Schedule: room.Schedule{StartTime: time.Now(), Duration: 5 * time.Minute},
		}
		ctx := context.WithoutCancel(t.Context())
		noop := func(context.Context, string, []byte) {}
		// A regular room saves its question and a demo room does not.
		for _, id := range []string{"31", "7"} {
			ir := factory(noop, nil, id, res)
			defer ir.Close()
			ir.Join(ctx, "p1", "m1", string(room.RoleInterviewer))
			ir.Join(ctx, "p2", "m2", string(room.RoleInterviewee))
			ir.Receive(ctx, "p1", []byte(`{"type":"interview.advanceStage","payload":{"expectedStage":"WAITING"}}`))
			ir.Receive(ctx, "p2", []byte(`{"type":"interview.sit"}`))
			ir.Receive(ctx, "p1", []byte(`{"type":"interview.askQuestion","payload":{"targetParticipantId":"p2","text":"q"}}`))
			synctest.Wait()
		}

		if diff := cmp.Diff([]string{"31"}, rep.asked); diff != "" {
			t.Errorf("CreateInterviewQuestion calls diff (-want +got):\n%s", diff)
		}
		if got := strings.Count(logs.String(), "save question failed"); got != 1 {
			t.Errorf("interviewRoomFactory rooms logged %d failed saves, want 1; logs:\n%s", got, logs.String())
		}
	})
}

type fakeLobbyServer struct {
	lobbypb.UnimplementedLobbyServiceServer

	mu         sync.Mutex
	resp       *lobbypb.Member
	err        error
	gotName    string
	gotAuths   []string
	chatResp   *lobbypb.ChatMessage
	chatErr    error
	gotChatReq *lobbypb.CreateChatMessageRequest
}

func (f *fakeLobbyServer) GetMember(ctx context.Context, req *lobbypb.GetMemberRequest) (*lobbypb.Member, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.gotName = req.GetName()
	if md, ok := metadata.FromIncomingContext(ctx); ok {
		f.gotAuths = md.Get("authorization")
	}
	if f.err != nil {
		return nil, f.err
	}
	return f.resp, nil
}

func (f *fakeLobbyServer) CreateChatMessage(ctx context.Context, req *lobbypb.CreateChatMessageRequest) (*lobbypb.ChatMessage, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.gotChatReq = req
	if md, ok := metadata.FromIncomingContext(ctx); ok {
		f.gotAuths = md.Get("authorization")
	}
	if f.chatErr != nil {
		return nil, f.chatErr
	}
	return f.chatResp, nil
}

func newTestLobbyClient(ctx context.Context, t *testing.T, srv lobbypb.LobbyServiceServer) lobbyClient {
	t.Helper()
	var lc net.ListenConfig
	lis, err := lc.Listen(ctx, "tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("Listen() error = %v", err)
	}
	gs := grpc.NewServer()
	lobbypb.RegisterLobbyServiceServer(gs, srv)
	go func() {
		_ = gs.Serve(lis)
	}()
	t.Cleanup(gs.Stop)

	conn, err := dialCore(lis.Addr().String(), "secret")
	if err != nil {
		t.Fatalf("dialCore() error = %v", err)
	}
	t.Cleanup(func() {
		if err := conn.Close(); err != nil {
			t.Errorf("Close() error = %v", err)
		}
	})
	return lobbyClient{core: lobbypb.NewLobbyServiceClient(conn)}
}

func TestLobbyClientMember(t *testing.T) {
	tests := []struct {
		name string
		resp *lobbypb.Member
		want lobby.Member
	}{
		{
			name: "under_1y",
			resp: &lobbypb.Member{Name: "members/42", Nickname: "신입", AvatarId: 1, CareerLevel: lobbypb.Member_UNDER_1Y, IntervieweeCount: 0, InterviewerCount: 1},
			want: lobby.Member{MemberID: "42", Nickname: "신입", Avatar: "1", CareerLevel: "UNDER_1Y", IntervieweeCount: 0, InterviewerCount: 1},
		},
		{
			name: "y1_to_3",
			resp: &lobbypb.Member{Name: "members/42", Nickname: "주니어", AvatarId: 2, CareerLevel: lobbypb.Member_Y1_TO_3, IntervieweeCount: 2, InterviewerCount: 3},
			want: lobby.Member{MemberID: "42", Nickname: "주니어", Avatar: "2", CareerLevel: "Y1_TO_3", IntervieweeCount: 2, InterviewerCount: 3},
		},
		{
			name: "over_3y",
			resp: &lobbypb.Member{Name: "members/42", Nickname: "시니어", AvatarId: 1, CareerLevel: lobbypb.Member_OVER_3Y},
			want: lobby.Member{MemberID: "42", Nickname: "시니어", Avatar: "1", CareerLevel: "OVER_3Y"},
		},
		{
			name: "unspecified_career",
			resp: &lobbypb.Member{Name: "members/42", Nickname: "미입력", AvatarId: 2, CareerLevel: lobbypb.Member_CAREER_LEVEL_UNSPECIFIED},
			want: lobby.Member{MemberID: "42", Nickname: "미입력", Avatar: "2"},
		},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			srv := &fakeLobbyServer{resp: tt.resp}
			client := newTestLobbyClient(t.Context(), t, srv)

			got, err := client.Member(t.Context(), "42")
			if err != nil {
				t.Fatalf("Member() error = %v", err)
			}
			if diff := cmp.Diff(tt.want, got); diff != "" {
				t.Errorf("Member() mismatch (-want +got):\n%s", diff)
			}
			srv.mu.Lock()
			defer srv.mu.Unlock()
			if srv.gotName != "members/42" {
				t.Errorf("request name = %q, want %q", srv.gotName, "members/42")
			}
			if diff := cmp.Diff([]string{"Bearer secret"}, srv.gotAuths); diff != "" {
				t.Errorf("authorization metadata mismatch (-want +got):\n%s", diff)
			}
		})
	}
}

func TestLobbyClientStatusErrors(t *testing.T) {
	tests := []struct {
		name          string
		code          codes.Code
		wantForbidden bool
	}{
		{name: "failed_precondition", code: codes.FailedPrecondition, wantForbidden: true},
		{name: "not_found", code: codes.NotFound, wantForbidden: true},
		{name: "invalid_argument", code: codes.InvalidArgument, wantForbidden: true},
		{name: "unavailable", code: codes.Unavailable, wantForbidden: false},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			client := newTestLobbyClient(t.Context(), t, &fakeLobbyServer{err: status.Error(tt.code, "core error")})
			_, err := client.Member(t.Context(), "42")
			if err == nil {
				t.Fatal("Member() succeeded, want error")
			}
			if got := errors.Is(err, lobby.ErrForbidden); got != tt.wantForbidden {
				t.Errorf("errors.Is(%v, lobby.ErrForbidden) = %t, want %t", err, got, tt.wantForbidden)
			}
		})
	}
}

func TestLobbyClientInvalidResponse(t *testing.T) {
	tests := []struct {
		name   string
		modify func(m *lobbypb.Member)
	}{
		{name: "empty_nickname", modify: func(m *lobbypb.Member) { m.Nickname = "" }},
		{name: "non_positive_avatar_id", modify: func(m *lobbypb.Member) { m.AvatarId = 0 }},
		{name: "unknown_career_level", modify: func(m *lobbypb.Member) { m.CareerLevel = lobbypb.Member_CareerLevel(99) }},
		{name: "negative_interviewee_count", modify: func(m *lobbypb.Member) { m.IntervieweeCount = -1 }},
		{name: "negative_interviewer_count", modify: func(m *lobbypb.Member) { m.InterviewerCount = -1 }},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			resp := &lobbypb.Member{Name: "members/42", Nickname: "모잉", AvatarId: 1}
			tt.modify(resp)
			client := newTestLobbyClient(t.Context(), t, &fakeLobbyServer{resp: resp})
			_, err := client.Member(t.Context(), "42")
			if err == nil {
				t.Fatal("Member() succeeded, want error")
			}
			if errors.Is(err, lobby.ErrForbidden) {
				t.Errorf("invalid response error %v must not wrap ErrForbidden", err)
			}
		})
	}
}

func TestLobbyClientCreateChatMessage(t *testing.T) {
	ts := time.Date(2026, 12, 20, 12, 34, 56, 789_000_000, time.UTC)
	tests := []struct {
		name string
		in   lobby.ChatMessageInput
		resp *lobbypb.ChatMessage
		want lobby.ChatMessage
	}{
		{
			name: "plain_message",
			in:   lobby.ChatMessageInput{MemberID: "42", Text: "안녕하세요"},
			resp: &lobbypb.ChatMessage{
				Name:           "chatMessages/101",
				MessageId:      "101",
				SenderNickname: "모잉",
				Text:           "안녕하세요",
				CreateTime:     timestamppb.New(ts),
			},
			want: lobby.ChatMessage{
				MessageID:      "101",
				SenderNickname: "모잉",
				Text:           "안녕하세요",
				CreateTime:     ts,
			},
		},
		{
			name: "reply_message",
			in:   lobby.ChatMessageInput{MemberID: "42", Text: "답장", ReplyTargetMessageID: "100"},
			resp: &lobbypb.ChatMessage{
				Name:           "chatMessages/102",
				MessageId:      "102",
				SenderNickname: "모잉",
				Text:           "답장",
				CreateTime:     timestamppb.New(ts),
				ReplyTarget: &lobbypb.ChatReply{
					MessageId:      "100",
					SenderNickname: "탈퇴한 사용자",
					Text:           "원본",
				},
			},
			want: lobby.ChatMessage{
				MessageID:      "102",
				SenderNickname: "모잉",
				Text:           "답장",
				CreateTime:     ts,
				ReplyTarget: &lobby.ChatReply{
					MessageID:      "100",
					SenderNickname: "탈퇴한 사용자",
					Text:           "원본",
				},
			},
		},
	}

	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			srv := &fakeLobbyServer{chatResp: tt.resp}
			client := newTestLobbyClient(t.Context(), t, srv)

			got, err := client.CreateChatMessage(t.Context(), tt.in)
			if err != nil {
				t.Fatalf("CreateChatMessage(%+v) error = %v", tt.in, err)
			}
			if diff := cmp.Diff(tt.want, got); diff != "" {
				t.Errorf("CreateChatMessage(%+v) mismatch (-want +got):\n%s", tt.in, diff)
			}
			srv.mu.Lock()
			defer srv.mu.Unlock()
			if len(srv.gotChatReq.GetRequestId()) != 36 {
				t.Errorf("request_id = %q (len %d), want 36-char UUID", srv.gotChatReq.GetRequestId(), len(srv.gotChatReq.GetRequestId()))
			}
			wantReqMsg := &lobbypb.ChatMessage{
				MemberId:             tt.in.MemberID,
				Text:                 tt.in.Text,
				ReplyTargetMessageId: tt.in.ReplyTargetMessageID,
			}
			if diff := cmp.Diff(wantReqMsg, srv.gotChatReq.GetChatMessage(), protocmp.Transform()); diff != "" {
				t.Errorf("request chat_message mismatch (-want +got):\n%s", diff)
			}
		})
	}
}

func TestLobbyClientCreateChatMessageErrors(t *testing.T) {
	withErrorInfo := func(t *testing.T, reason, domain string) error {
		t.Helper()
		st, err := status.New(codes.InvalidArgument, "rejected").WithDetails(&errdetails.ErrorInfo{
			Reason: reason,
			Domain: domain,
		})
		if err != nil {
			t.Fatalf("WithDetails() error = %v", err)
		}
		return st.Err()
	}

	tests := []struct {
		name    string
		grpcErr error
		wantErr error
	}{
		{
			name:    "invalid_argument_plain",
			grpcErr: status.Error(codes.InvalidArgument, "too long"),
			wantErr: lobby.ErrInvalidChatText,
		},
		{
			name:    "profanity_error_info",
			grpcErr: withErrorInfo(t, profanityErrorReason, lobbyErrorDomain),
			wantErr: lobby.ErrProfanity,
		},
		{
			name:    "different_error_info_domain",
			grpcErr: withErrorInfo(t, profanityErrorReason, "other.domain.v1"),
			wantErr: lobby.ErrInvalidChatText,
		},
		{
			name:    "not_found",
			grpcErr: status.Error(codes.NotFound, "missing reply target"),
			wantErr: lobby.ErrReplyTargetNotFound,
		},
		{
			name:    "permission_denied",
			grpcErr: status.Error(codes.PermissionDenied, "withdrawn"),
			wantErr: lobby.ErrForbidden,
		},
		{
			name:    "unavailable",
			grpcErr: status.Error(codes.Unavailable, "core down"),
			wantErr: nil,
		},
	}

	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			client := newTestLobbyClient(t.Context(), t, &fakeLobbyServer{chatErr: tt.grpcErr})
			_, err := client.CreateChatMessage(t.Context(), lobby.ChatMessageInput{MemberID: "42", Text: "hello"})
			if err == nil {
				t.Fatal("CreateChatMessage() succeeded, want error")
			}
			if tt.wantErr != nil {
				if !errors.Is(err, tt.wantErr) {
					t.Errorf("CreateChatMessage() error = %v, want wrapping %v", err, tt.wantErr)
				}
				return
			}
			for _, sentinel := range []error{lobby.ErrInvalidChatText, lobby.ErrProfanity, lobby.ErrReplyTargetNotFound, lobby.ErrForbidden} {
				if errors.Is(err, sentinel) {
					t.Errorf("CreateChatMessage() error = %v, must not wrap %v", err, sentinel)
				}
			}
		})
	}
}

func TestLobbyClientCreateChatMessageInvalidResponse(t *testing.T) {
	ts := time.Date(2026, 12, 20, 12, 0, 0, 0, time.UTC)
	validResp := func() *lobbypb.ChatMessage {
		return &lobbypb.ChatMessage{
			Name:           "chatMessages/101",
			MessageId:      "101",
			SenderNickname: "모잉",
			Text:           "hello",
			CreateTime:     timestamppb.New(ts),
		}
	}

	tests := []struct {
		name   string
		in     lobby.ChatMessageInput
		modify func(m *lobbypb.ChatMessage)
	}{
		{
			name:   "empty_name",
			in:     lobby.ChatMessageInput{MemberID: "42", Text: "hello"},
			modify: func(m *lobbypb.ChatMessage) { m.Name = "" },
		},
		{
			name:   "empty_message_id",
			in:     lobby.ChatMessageInput{MemberID: "42", Text: "hello"},
			modify: func(m *lobbypb.ChatMessage) { m.MessageId = "" },
		},
		{
			name:   "empty_sender_nickname",
			in:     lobby.ChatMessageInput{MemberID: "42", Text: "hello"},
			modify: func(m *lobbypb.ChatMessage) { m.SenderNickname = "" },
		},
		{
			name:   "empty_text",
			in:     lobby.ChatMessageInput{MemberID: "42", Text: "hello"},
			modify: func(m *lobbypb.ChatMessage) { m.Text = "" },
		},
		{
			name:   "nil_create_time",
			in:     lobby.ChatMessageInput{MemberID: "42", Text: "hello"},
			modify: func(m *lobbypb.ChatMessage) { m.CreateTime = nil },
		},
		{
			name:   "missing_reply_target_when_requested",
			in:     lobby.ChatMessageInput{MemberID: "42", Text: "hello", ReplyTargetMessageID: "100"},
			modify: func(_ *lobbypb.ChatMessage) {},
		},
		{
			name: "reply_target_empty_message_id",
			in:   lobby.ChatMessageInput{MemberID: "42", Text: "hello", ReplyTargetMessageID: "100"},
			modify: func(m *lobbypb.ChatMessage) {
				m.ReplyTarget = &lobbypb.ChatReply{SenderNickname: "원본", Text: "hi"}
			},
		},
		{
			name: "reply_target_empty_sender_nickname",
			in:   lobby.ChatMessageInput{MemberID: "42", Text: "hello", ReplyTargetMessageID: "100"},
			modify: func(m *lobbypb.ChatMessage) {
				m.ReplyTarget = &lobbypb.ChatReply{MessageId: "100", Text: "hi"}
			},
		},
		{
			name: "reply_target_empty_text",
			in:   lobby.ChatMessageInput{MemberID: "42", Text: "hello", ReplyTargetMessageID: "100"},
			modify: func(m *lobbypb.ChatMessage) {
				m.ReplyTarget = &lobbypb.ChatReply{MessageId: "100", SenderNickname: "원본"}
			},
		},
	}

	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			resp := validResp()
			tt.modify(resp)
			client := newTestLobbyClient(t.Context(), t, &fakeLobbyServer{chatResp: resp})
			_, err := client.CreateChatMessage(t.Context(), tt.in)
			if err == nil {
				t.Fatal("CreateChatMessage() succeeded, want error")
			}
			for _, sentinel := range []error{lobby.ErrInvalidChatText, lobby.ErrProfanity, lobby.ErrReplyTargetNotFound, lobby.ErrForbidden} {
				if errors.Is(err, sentinel) {
					t.Errorf("invalid response error %v must not wrap %v", err, sentinel)
				}
			}
		})
	}
}
