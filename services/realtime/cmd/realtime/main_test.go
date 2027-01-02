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
	"slices"
	"strings"
	"sync"
	"testing"
	"testing/synctest"
	"time"

	"github.com/coder/websocket"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/core"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/room"
	"github.com/google/go-cmp/cmp"
	"google.golang.org/grpc"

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
		onDemand    bool
		want        string
	}{
		// With two reserved interviewees, one sitting keeps SEATING.
		{name: "counts_interviewees", interviewID: "31", want: "SEATING"},
		// A listed demo room waits even though its start time has passed.
		{name: "demo_room_waits", interviewID: "7", want: "WAITING"},
		// A room without a start time waits only if it is on demand.
		{name: "on_demand_room_waits", interviewID: "31", onDemand: true, want: "WAITING"},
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
				startTime := time.Now()
				if tt.onDemand {
					startTime = time.Time{}
				}
				ir := interviewRoomFactory(t.Context(), demoIDs, 0, core.NewInterviewClient(&fakeInterviewServiceClient{}), &asyncTracker{}, slog.New(slog.DiscardHandler))(send, nil, tt.interviewID, room.Reservation{
					Members: []room.Member{
						{MemberID: "m1", Role: room.RoleInterviewer},
						{MemberID: "m2", Role: room.RoleInterviewee},
						{MemberID: "m3", Role: room.RoleInterviewee},
					},
					Schedule: room.Schedule{
						StartTime: startTime,
						Duration:  4 * time.Minute,
					},
					OnDemand: tt.onDemand,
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
					t.Errorf("interviewRoomFactory(_, %q)(_, %q, _): last interview.state stage = %q, want %q", demoIDs, tt.interviewID, stage, tt.want)
				}
			})
		})
	}
}

// fakeInterviewServer serves GetInterview with resp.
type fakeInterviewServer struct {
	interviewpb.UnimplementedInterviewServiceServer

	resp *interviewpb.Interview
}

func (s *fakeInterviewServer) GetInterview(context.Context, *interviewpb.GetInterviewRequest) (*interviewpb.Interview, error) {
	return s.resp, nil
}

// TestRunWithLocalCore joins a room with a ticket issued by a local core, so
// that core's JWKS and tickets are checked against the real issuer. Start core
// as its README says and set REALTIME_TEST_CORE_URL (for example
// http://localhost:8080). A fake serves GetInterview, so that the test does not
// need a reservation in core; the full-stack E2E covers core's gRPC server.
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
		ScheduleType:        interviewpb.Interview_REGULAR,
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
		// The body is read below; Close only releases it.
		_ = resp.Body.Close()
	}()
	var privacy struct {
		Version string `json:"version"`
	}
	if resp.StatusCode/100 != 2 {
		// Best-effort read for diagnostics before failing the test.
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

type outcomeCall struct {
	Name   string
	Reason interviewpb.CancelInterviewRequest_Reason
	At     time.Time
}

// fakeInterviewServiceClient records what rooms report and fails every report,
// except that FinishInterview and CancelInterview each succeed from call number
// okFrom on if it is set.
type fakeInterviewServiceClient struct {
	interviewpb.InterviewServiceClient

	okFrom int

	mu       sync.Mutex
	finished []outcomeCall
	canceled []outcomeCall
	asked    []string
}

func (f *fakeInterviewServiceClient) CreateInterviewQuestion(_ context.Context, req *interviewpb.CreateInterviewQuestionRequest, _ ...grpc.CallOption) (*interviewpb.InterviewQuestion, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.asked = append(f.asked, req.GetParent())
	return nil, errors.New("core unavailable")
}

func (f *fakeInterviewServiceClient) FinishInterview(_ context.Context, req *interviewpb.FinishInterviewRequest, _ ...grpc.CallOption) (*interviewpb.FinishInterviewResponse, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.finished = append(f.finished, outcomeCall{Name: req.GetName(), At: req.GetFinishTime().AsTime()})
	if f.okFrom > 0 && len(f.finished) >= f.okFrom {
		return &interviewpb.FinishInterviewResponse{}, nil
	}
	return nil, errors.New("core unavailable")
}

func (f *fakeInterviewServiceClient) CancelInterview(_ context.Context, req *interviewpb.CancelInterviewRequest, _ ...grpc.CallOption) (*interviewpb.CancelInterviewResponse, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.canceled = append(f.canceled, outcomeCall{Name: req.GetName(), Reason: req.GetReason(), At: req.GetCancelTime().AsTime()})
	if f.okFrom > 0 && len(f.canceled) >= f.okFrom {
		return &interviewpb.CancelInterviewResponse{}, nil
	}
	return nil, errors.New("core unavailable")
}

func TestInterviewRoomFactoryReportsOutcomes(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		var (
			tr   asyncTracker
			logs strings.Builder
		)
		fake := &fakeInterviewServiceClient{okFrom: 2}
		factory := interviewRoomFactory(t.Context(), []string{"7"}, 0, core.NewInterviewClient(fake), &tr, slog.New(slog.NewTextHandler(&logs, nil)))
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

		// The first report of each outcome fails and its retry succeeds.
		tr.closeAndWait()
		wantCanceled := slices.Repeat([]outcomeCall{{Name: "interviews/31", Reason: interviewpb.CancelInterviewRequest_INSUFFICIENT_PARTICIPANTS, At: open.Add(10 * time.Minute)}}, 2)
		if diff := cmp.Diff(wantCanceled, fake.canceled); diff != "" {
			t.Errorf("CancelInterview calls diff (-want +got):\n%s", diff)
		}
		wantFinished := slices.Repeat([]outcomeCall{{Name: "interviews/32", At: start.Add(5 * time.Minute)}}, 2)
		if diff := cmp.Diff(wantFinished, fake.finished); diff != "" {
			t.Errorf("FinishInterview calls diff (-want +got):\n%s", diff)
		}
		if got := strings.Count(logs.String(), "report interview outcome failed"); got != 2 {
			t.Errorf("failed reports logged = %d, want 2; logs:\n%s", got, logs.String())
		}

		// After closeAndWait the tracker drops new work.
		var runs int
		tr.goRun(func() { runs++ })
		if runs != 0 {
			t.Errorf("asyncTracker runs after closeAndWait = %d, want 0", runs)
		}
	})
}

func TestInterviewRoomFactoryStopsRetryingReports(t *testing.T) {
	tests := []struct {
		name     string
		shutdown bool
		want     int
	}{
		{name: "attempts_run_out", want: reportAttempts},
		{name: "shutdown", shutdown: true, want: 1},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				ctx, cancel := context.WithCancel(t.Context())
				defer cancel()
				var tr asyncTracker
				fake := &fakeInterviewServiceClient{}
				factory := interviewRoomFactory(ctx, nil, 0, core.NewInterviewClient(fake), &tr, slog.New(slog.DiscardHandler))
				start := time.Now()
				ir := factory(func(context.Context, string, []byte) {}, nil, "31", room.Reservation{
					Schedule: room.Schedule{StartTime: start, Duration: 5 * time.Minute},
				})
				defer ir.Close()
				ir.Join(context.WithoutCancel(ctx), "p1", "m1", string(room.RoleInterviewer))
				time.Sleep(5 * time.Minute)
				synctest.Wait()
				if tt.shutdown {
					cancel()
				}
				tr.closeAndWait()

				want := slices.Repeat([]outcomeCall{{Name: "interviews/31", At: start.Add(5 * time.Minute)}}, tt.want)
				if diff := cmp.Diff(want, fake.finished); diff != "" {
					t.Errorf("FinishInterview calls with shutdown = %t diff (-want +got):\n%s", tt.shutdown, diff)
				}
			})
		})
	}
}

func TestInterviewRoomFactorySavesQuestions(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		var (
			tr   asyncTracker
			logs strings.Builder
		)
		fake := &fakeInterviewServiceClient{}
		factory := interviewRoomFactory(t.Context(), []string{"7"}, 0, core.NewInterviewClient(fake), &tr, slog.New(slog.NewTextHandler(&logs, nil)))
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

		if diff := cmp.Diff([]string{"interviews/31"}, fake.asked); diff != "" {
			t.Errorf("CreateInterviewQuestion calls diff (-want +got):\n%s", diff)
		}
		if got := strings.Count(logs.String(), "save question failed"); got != 1 {
			t.Errorf("interviewRoomFactory rooms logged %d failed saves, want 1; logs:\n%s", got, logs.String())
		}
	})
}

func TestInterviewRoomFactoryLimitsEarlyFinish(t *testing.T) {
	tests := []struct {
		name        string
		interviewID string
		want        string
	}{
		{name: "regular_room_keeps_interviewing", interviewID: "31", want: "INTERVIEWING"},
		{name: "demo_room_finishes", interviewID: "7", want: "FINISHED"},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				var tr asyncTracker
				factory := interviewRoomFactory(t.Context(), []string{"7"}, 15*time.Minute, core.NewInterviewClient(&fakeInterviewServiceClient{}), &tr, slog.New(slog.DiscardHandler))
				var (
					mu    sync.Mutex
					stage string
				)
				send := func(_ context.Context, _ string, msg []byte) {
					var m struct {
						Type    string `json:"type"`
						Payload struct {
							Stage string `json:"stage"`
						} `json:"payload"`
					}
					if err := json.Unmarshal(msg, &m); err != nil {
						t.Errorf("json.Unmarshal(%s) error = %v", msg, err)
					}
					mu.Lock()
					defer mu.Unlock()
					if m.Type == "interview.state" {
						stage = m.Payload.Stage
					}
				}
				ir := factory(send, nil, tt.interviewID, room.Reservation{
					Members: []room.Member{
						{MemberID: "m1", Role: room.RoleInterviewer},
						{MemberID: "m2", Role: room.RoleInterviewee},
					},
					Schedule: room.Schedule{StartTime: time.Now(), Duration: 30 * time.Minute},
				})
				defer ir.Close()
				ctx := context.WithoutCancel(t.Context())
				ir.Join(ctx, "p1", "m1", string(room.RoleInterviewer))
				ir.Join(ctx, "p2", "m2", string(room.RoleInterviewee))
				// A demo room waits for its interviewer; the others refuse this.
				ir.Receive(ctx, "p1", []byte(`{"type":"interview.advanceStage","payload":{"expectedStage":"WAITING"}}`))
				ir.Receive(ctx, "p2", []byte(`{"type":"interview.sit"}`))
				ir.Receive(ctx, "p1", []byte(`{"type":"interview.advanceStage","payload":{"expectedStage":"INTERVIEWING"}}`))
				synctest.Wait()
				tr.closeAndWait()

				mu.Lock()
				defer mu.Unlock()
				if stage != tt.want {
					t.Errorf("room %s after an immediate early finish: stage = %q, want %q", tt.interviewID, stage, tt.want)
				}
			})
		})
	}
}
