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

	"github.com/coder/websocket"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/room"
	"github.com/google/go-cmp/cmp"
	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/metadata"
	"google.golang.org/grpc/status"

	"github.com/depromeet/19th-team5-server/services/realtime/internal/interviewpb"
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
				ir := interviewRoomFactory(demoIDs)(send, nil, tt.interviewID, room.Reservation{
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
				ir.Join(ctx, "p1", string(room.RoleInterviewer))
				ir.Join(ctx, "p2", string(room.RoleInterviewee))
				ir.Join(ctx, "p3", string(room.RoleInterviewee))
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
	postJSON(ctx, t, coreURL+"/api/v1/auth/signup", "", map[string]string{"email": email, "password": "realtime-test-1234"}, &tokens)
	memberID := jwtSubject(t, tokens.AccessToken)

	var lc net.ListenConfig
	lis, err := lc.Listen(ctx, "tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("Listen() error = %v", err)
	}
	gs := grpc.NewServer()
	interviewpb.RegisterInterviewServiceServer(gs, &fakeInterviewServer{resp: &interviewpb.Interview{
		Name:      "interviews/31",
		StartTime: timestamppb.New(time.Now().Add(time.Hour)),
		Duration:  durationpb.New(4 * time.Minute),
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

// postJSON posts body to url with an optional bearer token and decodes the
// JSON response into out.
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

var testStart = time.Date(2026, 12, 4, 10, 0, 0, 0, time.UTC)

type fakeInterviewServer struct {
	interviewpb.UnimplementedInterviewServiceServer

	resp *interviewpb.Interview
	err  error

	mu       sync.Mutex
	gotName  string
	gotAuths []string
}

func (s *fakeInterviewServer) GetInterview(ctx context.Context, req *interviewpb.GetInterviewRequest) (*interviewpb.Interview, error) {
	md, _ := metadata.FromIncomingContext(ctx)
	s.mu.Lock()
	s.gotName = req.GetName()
	s.gotAuths = md.Get("authorization")
	s.mu.Unlock()
	return s.resp, s.err
}

// newTestStore serves srv on a loopback TCP port and returns a
// reservationStore connected to it with dialCore, so the test goes through
// the same transport as production.
func newTestStore(ctx context.Context, t *testing.T, srv *fakeInterviewServer) reservationStore {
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
	return reservationStore{core: interviewpb.NewInterviewServiceClient(conn)}
}

func validResponse() *interviewpb.Interview {
	return &interviewpb.Interview{
		Name:      "interviews/31",
		StartTime: timestamppb.New(testStart),
		Duration:  durationpb.New(30 * time.Minute),
		Participants: []*interviewpb.Participant{
			{MemberId: "m1", Nickname: "면접관", Role: interviewpb.Participant_INTERVIEWER, AvatarId: 1},
			{MemberId: "m2", Nickname: "면접자", Role: interviewpb.Participant_INTERVIEWEE, AvatarId: 2},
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
			{MemberID: "m1", Nickname: "면접관", Role: room.RoleInterviewer, Avatar: "1"},
			{MemberID: "m2", Nickname: "면접자", Role: room.RoleInterviewee, Avatar: "2"},
		},
		Schedule: room.Schedule{
			StartTime: testStart,
			Duration:  30 * time.Minute,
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
