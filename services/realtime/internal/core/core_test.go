package core

import (
	"context"
	"errors"
	"net"
	"sync"
	"testing"
	"time"
	"uuid"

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
	"google.golang.org/protobuf/types/known/durationpb"
	"google.golang.org/protobuf/types/known/timestamppb"
)

var (
	testStart = time.Date(2026, 12, 4, 10, 20, 0, 0, time.UTC)
	testOpen  = time.Date(2026, 12, 4, 10, 0, 0, 0, time.UTC)
)

type fakeInterviewServer struct {
	interviewpb.UnimplementedInterviewServiceServer

	resp      *interviewpb.Interview
	err       error
	attendErr error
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
	return &interviewpb.CancelInterviewResponse{}, nil
}

// newTestInterviewClient serves srv on a loopback TCP port and returns an InterviewClient
// connected to it with Dial, so the test goes through the same transport
// as production.
func newTestInterviewClient(ctx context.Context, t *testing.T, srv *fakeInterviewServer) InterviewClient {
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

	conn, err := Dial(lis.Addr().String(), "secret")
	if err != nil {
		t.Fatalf("Dial() error = %v", err)
	}
	t.Cleanup(func() {
		if err := conn.Close(); err != nil {
			t.Errorf("Close() error = %v", err)
		}
	})
	return NewInterviewClient(interviewpb.NewInterviewServiceClient(conn))
}

func validResponse() *interviewpb.Interview {
	return &interviewpb.Interview{
		Name:                "interviews/31",
		ScheduleType:        interviewpb.Interview_REGULAR,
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

func TestInterviewClientReservation(t *testing.T) {
	srv := &fakeInterviewServer{resp: validResponse()}
	client := newTestInterviewClient(t.Context(), t, srv)

	got, err := client.Reservation(t.Context(), "31")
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
		t.Errorf("Reservation(31) request name = %q, want %q", srv.gotName, "interviews/31")
	}
	if diff := cmp.Diff([]string{"Bearer secret"}, srv.gotAuths); diff != "" {
		t.Errorf("Reservation(31) authorization metadata mismatch (-want +got):\n%s", diff)
	}
}

func TestInterviewClientReservationOnDemand(t *testing.T) {
	tests := []struct {
		name      string
		startTime *timestamppb.Timestamp
		want      time.Time
	}{
		{name: "not_started"},
		{name: "started", startTime: timestamppb.New(testStart), want: testStart},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			resp := validResponse()
			resp.ScheduleType = interviewpb.Interview_ON_DEMAND
			resp.StartTime = tt.startTime
			resp.Participants = nil
			client := newTestInterviewClient(t.Context(), t, &fakeInterviewServer{resp: resp})

			got, err := client.Reservation(t.Context(), "31")
			if err != nil {
				t.Fatalf("Reservation() error = %v", err)
			}
			want := room.Reservation{
				Members: []room.Member{},
				Schedule: room.Schedule{
					WaitingRoomOpenTime: testOpen,
					StartTime:           tt.want,
					Duration:            30 * time.Minute,
				},
				OnDemand: true,
			}
			if diff := cmp.Diff(want, got); diff != "" {
				t.Errorf("Reservation() mismatch (-want +got):\n%s", diff)
			}
		})
	}
}

func TestInterviewClientReservationStatusErrors(t *testing.T) {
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
			client := newTestInterviewClient(t.Context(), t, &fakeInterviewServer{err: status.Error(tt.code, "core error")})

			_, err := client.Reservation(t.Context(), "31")
			if err == nil {
				t.Fatalf("Reservation() with core status %v succeeded, want error", tt.code)
			}
			for _, sentinel := range []error{room.ErrNotOpen, room.ErrNotFound} {
				if got, want := errors.Is(err, sentinel), errors.Is(tt.want, sentinel); got != want {
					t.Errorf("errors.Is(%v, %v) = %t, want %t", err, sentinel, got, want)
				}
			}
		})
	}
}

func TestInterviewClientReservationInvalidResponse(t *testing.T) {
	tests := []struct {
		name   string
		modify func(in *interviewpb.Interview)
	}{
		{
			name: "unspecified_schedule_type",
			modify: func(in *interviewpb.Interview) {
				in.ScheduleType = interviewpb.Interview_SCHEDULE_TYPE_UNSPECIFIED
			},
		},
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
			client := newTestInterviewClient(t.Context(), t, &fakeInterviewServer{resp: resp})

			if _, err := client.Reservation(t.Context(), "31"); err == nil {
				t.Errorf("Reservation() with %s response succeeded, want error", tt.name)
			}
		})
	}
}

func TestInterviewClientLifecycleRPCs(t *testing.T) {
	srv := &fakeInterviewServer{resp: validResponse()}
	client := newTestInterviewClient(t.Context(), t, srv)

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
	if err := client.CancelInterview(t.Context(), "31", interview.CancelReasonInsufficientParticipants, cancelAt); err != nil {
		t.Fatalf("CancelInterview(INSUFFICIENT_PARTICIPANTS) error = %v", err)
	}
	if err := client.CancelInterview(t.Context(), "31", interview.CancelReasonRoleEmpty, dropoutAt); err != nil {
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
	clientErr := newTestInterviewClient(t.Context(), t, srvErr)
	if err := clientErr.RecordAttendance(t.Context(), "31", "m1", testOpen); !errors.Is(err, room.ErrNotOpen) {
		t.Errorf("RecordAttendance(FailedPrecondition) error = %v, want ErrNotOpen", err)
	}
}

func TestInterviewClientCreateInterviewQuestion(t *testing.T) {
	srv := &fakeInterviewServer{}
	client := newTestInterviewClient(t.Context(), t, srv)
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

func TestInterviewClientCreateInterviewQuestionErrors(t *testing.T) {
	for _, tt := range []struct {
		code        codes.Code
		wantInvalid bool
	}{
		{codes.InvalidArgument, true},
		{codes.Unavailable, false},
	} {
		client := newTestInterviewClient(t.Context(), t, &fakeInterviewServer{askErr: status.Error(tt.code, "failed")})
		_, err := client.CreateInterviewQuestion(t.Context(), "31", interview.Question{AskTime: testStart})
		if err == nil || errors.Is(err, interview.ErrInvalidQuestion) != tt.wantInvalid {
			t.Errorf("CreateInterviewQuestion() with %v error = %v, want ErrInvalidQuestion %t", tt.code, err, tt.wantInvalid)
		}
	}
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

func newTestLobbyClient(ctx context.Context, t *testing.T, srv lobbypb.LobbyServiceServer) LobbyClient {
	t.Helper()
	var lc net.ListenConfig
	lis, err := lc.Listen(ctx, "tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("Listen() error = %v", err)
	}
	gs := grpc.NewServer()
	lobbypb.RegisterLobbyServiceServer(gs, srv)
	go func() {
		// Serve returns after Stop; its error carries nothing for the test.
		_ = gs.Serve(lis)
	}()
	t.Cleanup(gs.Stop)

	conn, err := Dial(lis.Addr().String(), "secret")
	if err != nil {
		t.Fatalf("Dial() error = %v", err)
	}
	t.Cleanup(func() {
		if err := conn.Close(); err != nil {
			t.Errorf("Close() error = %v", err)
		}
	})
	return NewLobbyClient(lobbypb.NewLobbyServiceClient(conn))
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
				t.Errorf("Member(42) request name = %q, want %q", srv.gotName, "members/42")
			}
			if diff := cmp.Diff([]string{"Bearer secret"}, srv.gotAuths); diff != "" {
				t.Errorf("Member(42) authorization metadata mismatch (-want +got):\n%s", diff)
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
				t.Fatalf("Member() with core status %v succeeded, want error", tt.code)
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
				t.Fatalf("Member() with %s response succeeded, want error", tt.name)
			}
			if errors.Is(err, lobby.ErrForbidden) {
				t.Errorf("Member() with %s response error = %v, want no ErrForbidden", tt.name, err)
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
				SenderAvatarId: 2,
				Text:           "안녕하세요",
				CreateTime:     timestamppb.New(ts),
			},
			want: lobby.ChatMessage{
				MessageID:      "101",
				SenderNickname: "모잉",
				SenderAvatar:   "2",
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
				SenderAvatarId: 2,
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
				SenderAvatar:   "2",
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
				t.Errorf("CreateChatMessage(%+v) request_id = %q (len %d), want 36-char UUID", tt.in, srv.gotChatReq.GetRequestId(), len(srv.gotChatReq.GetRequestId()))
			}
			wantReqMsg := &lobbypb.ChatMessage{
				MemberId:             tt.in.MemberID,
				Text:                 tt.in.Text,
				ReplyTargetMessageId: tt.in.ReplyTargetMessageID,
			}
			if diff := cmp.Diff(wantReqMsg, srv.gotChatReq.GetChatMessage(), protocmp.Transform()); diff != "" {
				t.Errorf("CreateChatMessage(%+v) request chat_message mismatch (-want +got):\n%s", tt.in, diff)
			}
		})
	}
}

func TestLobbyClientCreateChatMessageErrors(t *testing.T) {
	tests := []struct {
		name    string
		grpcErr error
		wantErr error
	}{
		{
			name:    "invalid_argument",
			grpcErr: status.Error(codes.InvalidArgument, "too long"),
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
				t.Fatalf("CreateChatMessage() with core error %v succeeded, want error", tt.grpcErr)
			}
			if tt.wantErr != nil {
				if !errors.Is(err, tt.wantErr) {
					t.Errorf("CreateChatMessage() error = %v, want wrapping %v", err, tt.wantErr)
				}
				return
			}
			for _, sentinel := range []error{lobby.ErrInvalidChatText, lobby.ErrReplyTargetNotFound, lobby.ErrForbidden} {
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
			SenderAvatarId: 2,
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
			name:   "zero_sender_avatar_id",
			in:     lobby.ChatMessageInput{MemberID: "42", Text: "hello"},
			modify: func(m *lobbypb.ChatMessage) { m.SenderAvatarId = 0 },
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
				t.Fatalf("CreateChatMessage() with %s response succeeded, want error", tt.name)
			}
			for _, sentinel := range []error{lobby.ErrInvalidChatText, lobby.ErrReplyTargetNotFound, lobby.ErrForbidden} {
				if errors.Is(err, sentinel) {
					t.Errorf("CreateChatMessage() with %s response error = %v, must not wrap %v", tt.name, err, sentinel)
				}
			}
		})
	}
}
