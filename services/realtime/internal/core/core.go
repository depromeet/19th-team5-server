// Package core calls core over gRPC and converts its responses to the values of
// the packages that use them.
package core

import (
	"context"
	"errors"
	"fmt"
	"strconv"
	"time"
	"uuid"

	"github.com/depromeet/19th-team5-server/services/realtime/internal/interview"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/lobby"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/room"
	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/credentials/insecure"
	"google.golang.org/grpc/status"

	"github.com/depromeet/19th-team5-server/services/realtime/internal/interviewpb"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/lobbypb"
	"google.golang.org/protobuf/types/known/timestamppb"
)

// Dial returns a connection to the core gRPC server at target that sends
// token with every call, without TLS (ADR-0009). It does not connect until
// the first call. Call Close on the connection when done.
func Dial(target, token string) (*grpc.ClientConn, error) {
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

// InterviewClient talks to core's InterviewService over gRPC. It is safe for
// simultaneous use by multiple goroutines.
type InterviewClient struct {
	stub interviewpb.InterviewServiceClient
}

// NewInterviewClient returns an [InterviewClient] that calls core through stub.
func NewInterviewClient(stub interviewpb.InterviewServiceClient) InterviewClient {
	return InterviewClient{stub: stub}
}

func roomError(err error) error {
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
func (c InterviewClient) Reservation(ctx context.Context, interviewID string) (room.Reservation, error) {
	resp, err := c.stub.GetInterview(ctx, &interviewpb.GetInterviewRequest{Name: "interviews/" + interviewID})
	if err != nil {
		return room.Reservation{}, roomError(err)
	}
	return reservationFromProto(resp)
}

// RecordAttendance records a participant's attendance, using the same gRPC
// status mapping as [InterviewClient.Reservation].
func (c InterviewClient) RecordAttendance(ctx context.Context, interviewID, memberID string, attendTime time.Time) error {
	_, err := c.stub.RecordAttendance(ctx, &interviewpb.RecordAttendanceRequest{
		Name:       "interviews/" + interviewID,
		MemberId:   memberID,
		AttendTime: timestamppb.New(attendTime),
	})
	if err != nil {
		return roomError(err)
	}
	return nil
}

// ReportDropout reports that a participant's grace period expired during
// SEATING or INTERVIEWING.
func (c InterviewClient) ReportDropout(ctx context.Context, interviewID, memberID string, dropoutTime time.Time) error {
	_, err := c.stub.ReportDropout(ctx, &interviewpb.ReportDropoutRequest{
		Name:        "interviews/" + interviewID,
		MemberId:    memberID,
		DropoutTime: timestamppb.New(dropoutTime),
	})
	return err
}

// FinishInterview reports that an interview finished and records the actual
// finish time.
func (c InterviewClient) FinishInterview(ctx context.Context, interviewID string, finishTime time.Time) error {
	_, err := c.stub.FinishInterview(ctx, &interviewpb.FinishInterviewRequest{
		Name:       "interviews/" + interviewID,
		FinishTime: timestamppb.New(finishTime),
	})
	return err
}

// CancelInterview reports that an interview was canceled by the realtime server.
func (c InterviewClient) CancelInterview(ctx context.Context, interviewID string, reason interview.CancelReason, cancelTime time.Time) error {
	var pbReason interviewpb.CancelInterviewRequest_Reason
	switch reason {
	case interview.CancelReasonInsufficientParticipants:
		pbReason = interviewpb.CancelInterviewRequest_INSUFFICIENT_PARTICIPANTS
	case interview.CancelReasonRoleEmpty:
		pbReason = interviewpb.CancelInterviewRequest_ROLE_EMPTY
	}
	_, err := c.stub.CancelInterview(ctx, &interviewpb.CancelInterviewRequest{
		Name:       "interviews/" + interviewID,
		Reason:     pbReason,
		CancelTime: timestamppb.New(cancelTime),
	})
	return err
}

// CreateInterviewQuestion saves q and returns the ID core assigns. It maps
// INVALID_ARGUMENT to [interview.ErrInvalidQuestion].
func (c InterviewClient) CreateInterviewQuestion(ctx context.Context, interviewID string, q interview.Question) (string, error) {
	resp, err := c.stub.CreateInterviewQuestion(ctx, &interviewpb.CreateInterviewQuestionRequest{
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
	var onDemand bool
	switch in.GetScheduleType() {
	case interviewpb.Interview_REGULAR:
	case interviewpb.Interview_ON_DEMAND:
		onDemand = true
	default:
		return room.Reservation{}, fmt.Errorf("invalid schedule_type %v", in.GetScheduleType())
	}
	// Core omits start_time only while an on-demand interview has not started.
	var startTime time.Time
	if in.GetStartTime() != nil || !onDemand {
		if err := in.GetStartTime().CheckValid(); err != nil {
			return room.Reservation{}, fmt.Errorf("invalid start_time: %w", err)
		}
		startTime = in.GetStartTime().AsTime()
	}
	if err := in.GetDuration().CheckValid(); err != nil {
		return room.Reservation{}, fmt.Errorf("invalid duration: %w", err)
	}
	duration := in.GetDuration().AsDuration()
	if duration <= 0 {
		return room.Reservation{}, fmt.Errorf("invalid duration: %v is not positive", duration)
	}
	if err := in.GetWaitingRoomOpenTime().CheckValid(); err != nil {
		return room.Reservation{}, fmt.Errorf("invalid waiting_room_open_time: %w", err)
	}
	openTime := in.GetWaitingRoomOpenTime().AsTime()
	if !startTime.IsZero() && openTime.After(startTime) {
		return room.Reservation{}, fmt.Errorf("invalid waiting_room_open_time %v: after start_time %v", openTime, startTime)
	}
	out := room.Reservation{
		Members: make([]room.Member, 0, len(in.GetParticipants())),
		Schedule: room.Schedule{
			WaitingRoomOpenTime: openTime,
			StartTime:           startTime,
			Duration:            duration,
		},
		OnDemand: onDemand,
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

// LobbyClient talks to core's LobbyService over gRPC. It is safe for
// simultaneous use by multiple goroutines.
type LobbyClient struct {
	stub lobbypb.LobbyServiceClient
}

// NewLobbyClient returns a [LobbyClient] that calls core through stub.
func NewLobbyClient(stub lobbypb.LobbyServiceClient) LobbyClient {
	return LobbyClient{stub: stub}
}

// Member loads the public profile for memberID. It maps FAILED_PRECONDITION,
// NOT_FOUND, and INVALID_ARGUMENT to [lobby.ErrForbidden], and rejects a
// response that breaks the contract's validity rules (RFC-0003).
func (c LobbyClient) Member(ctx context.Context, memberID string) (lobby.Member, error) {
	resp, err := c.stub.GetMember(ctx, &lobbypb.GetMemberRequest{Name: "members/" + memberID})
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

// CreateChatMessage validates and persists a world chat message via core. It
// maps INVALID_ARGUMENT to [lobby.ErrInvalidChatText], NOT_FOUND to
// [lobby.ErrReplyTargetNotFound], and PERMISSION_DENIED to
// [lobby.ErrForbidden] (RFC-0003).
func (c LobbyClient) CreateChatMessage(ctx context.Context, in lobby.ChatMessageInput) (lobby.ChatMessage, error) {
	resp, err := c.stub.CreateChatMessage(ctx, &lobbypb.CreateChatMessageRequest{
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

func chatMessageFromProto(in *lobbypb.ChatMessage, wantReply bool) (lobby.ChatMessage, error) {
	switch {
	case in.GetName() == "":
		return lobby.ChatMessage{}, errors.New("chat message has empty name")
	case in.GetMessageId() == "":
		return lobby.ChatMessage{}, errors.New("chat message has empty message_id")
	case in.GetSenderNickname() == "":
		return lobby.ChatMessage{}, errors.New("chat message has empty sender_nickname")
	case in.GetSenderAvatarId() <= 0:
		return lobby.ChatMessage{}, fmt.Errorf("chat message has invalid sender_avatar_id %d", in.GetSenderAvatarId())
	case in.GetText() == "":
		return lobby.ChatMessage{}, errors.New("chat message has empty text")
	}
	if err := in.GetCreateTime().CheckValid(); err != nil {
		return lobby.ChatMessage{}, fmt.Errorf("invalid create_time: %w", err)
	}
	out := lobby.ChatMessage{
		MessageID:      in.GetMessageId(),
		SenderNickname: in.GetSenderNickname(),
		SenderAvatar:   strconv.Itoa(int(in.GetSenderAvatarId())),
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
