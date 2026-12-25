package core

import (
	"context"
	"fmt"
	"net/http"
	"net/url"
	"time"
)

// Role is a member's account role.
type Role string

// RoleAdmin is the role of operators.
const RoleAdmin Role = "ADMIN"

// Status is the status of a room, a reservation, or a member.
type Status string

// Statuses that decide what an operator can do.
const (
	RoomOpen         Status = "OPEN"
	RoomCanceled     Status = "CANCELED"
	RoomLocked       Status = "LOCKED"
	ReservationMade  Status = "RESERVED"
	Attended         Status = "ATTENDED"
	NoShow           Status = "NO_SHOW"
	MemberRestricted Status = "RESTRICTED"
)

// InterviewRole is a participant's role in an interview.
type InterviewRole string

// Interviewee is the role that spends an interview ticket.
const Interviewee InterviewRole = "INTERVIEWEE"

// OnDemand is the schedule type of a demo room that an operator starts.
const OnDemand = "ON_DEMAND"

// CompensationAvailable is the compensation status of a room whose participants
// can be compensated.
const CompensationAvailable = "AVAILABLE"

// Page is one page of a list, newest first.
type Page[T any] struct {
	Items []T `json:"items"`
	// NextPageToken is empty on the last page.
	NextPageToken string `json:"nextPageToken"`
}

// MemberRef names a member. Nickname is empty before onboarding.
type MemberRef struct {
	MemberID int64  `json:"memberId"`
	Nickname string `json:"nickname"`
}

// Seats counts the seats of one interview role.
type Seats struct {
	Total    int `json:"total"`
	Reserved int `json:"reserved"`
}

// Room is an interview room in a list.
type Room struct {
	ID    int64  `json:"id"`
	Title string `json:"title"`
	// StartsAt is zero for an on-demand room.
	StartsAt           time.Time        `json:"startsAt"`
	OpensAt            time.Time        `json:"opensAt"`
	Status             Status           `json:"status"`
	CancelReason       string           `json:"cancelReason"`
	Seats              map[string]Seats `json:"seats"`
	NoShowCount        int              `json:"noShowCount"`
	CompensationStatus string           `json:"compensationStatus"`
}

// RoomDetail is an interview room with its participants.
type RoomDetail struct {
	Room
	CanceledAt   time.Time      `json:"canceledAt"`
	Compensation *Compensation  `json:"compensation"`
	Participants []*Participant `json:"participants"`
}

// Compensation tells when and by whom a room was compensated.
type Compensation struct {
	At    time.Time `json:"at"`
	Admin MemberRef `json:"admin"`
}

// Participant is one reservation of a room.
type Participant struct {
	Member       MemberRef     `json:"member"`
	Email        string        `json:"email"`
	Role         InterviewRole `json:"role"`
	Status       Status        `json:"status"`
	CancelReason string        `json:"cancelReason"`
	AttendedAt   time.Time     `json:"attendedAt"`
	// Evaluation is nil for participants who cannot submit evaluations.
	Evaluation *Evaluation `json:"evaluation"`
}

// Evaluation counts the evaluations an interviewer submitted.
type Evaluation struct {
	Submitted int `json:"submitted"`
	Total     int `json:"total"`
}

// Member is a member in a list. Nickname is empty before onboarding.
type Member struct {
	MemberID  int64     `json:"memberId"`
	Nickname  string    `json:"nickname"`
	Email     string    `json:"email"`
	Role      Role      `json:"role"`
	Status    Status    `json:"status"`
	CreatedAt time.Time `json:"createdAt"`
}

// MemberDetail is a member with the values an operator can change.
type MemberDetail struct {
	Member
	WarningCount int `json:"warningCount"`
	// RestrictedUntil is zero unless the member is restricted now.
	RestrictedUntil time.Time `json:"restrictedUntil"`
	TicketBalance   int       `json:"ticketBalance"`
	AuditLogCount   int       `json:"auditLogCount"`
}

// Reservation is a reservation in a member's history.
type Reservation struct {
	RoomID    int64  `json:"roomId"`
	RoomTitle string `json:"roomTitle"`
	// StartsAt is zero for an on-demand room.
	StartsAt     time.Time     `json:"startsAt"`
	Role         InterviewRole `json:"role"`
	Status       Status        `json:"status"`
	CancelReason string        `json:"cancelReason"`
}

// RoomRef names a room.
type RoomRef struct {
	ID    int64  `json:"id"`
	Title string `json:"title"`
	// StartsAt is zero for an on-demand room.
	StartsAt time.Time `json:"startsAt"`
}

// TicketTransaction is one change of a member's ticket balance.
type TicketTransaction struct {
	CreatedAt time.Time `json:"createdAt"`
	Type      string    `json:"type"`
	Amount    int       `json:"amount"`
	Balance   int       `json:"balance"`
	Room      *RoomRef  `json:"room"`
}

// Notice is a notice in the lobby.
type Notice struct {
	ID        int64     `json:"id"`
	Title     string    `json:"title"`
	Content   string    `json:"content"`
	Pinned    bool      `json:"pinned"`
	CreatedAt time.Time `json:"createdAt"`
}

// NoticeInput holds the values an operator writes in a notice.
type NoticeInput struct {
	Title   string `json:"title"`
	Content string `json:"content"`
	Pinned  bool   `json:"pinned"`
}

// ChatMessage is a message of the world chat.
type ChatMessage struct {
	MessageID int64     `json:"messageId"`
	SentAt    time.Time `json:"sentAt"`
	Sender    MemberRef `json:"sender"`
	// SenderEmail is empty if the sender has withdrawn.
	SenderEmail string       `json:"senderEmail"`
	Text        string       `json:"text"`
	Deleted     bool         `json:"deleted"`
	ReplyTarget *ReplyTarget `json:"replyTarget"`
}

// ReplyTarget is the message that a chat message replies to.
type ReplyTarget struct {
	Sender  MemberRef `json:"sender"`
	Text    string    `json:"text"`
	Deleted bool      `json:"deleted"`
}

// ChatQuery selects chat messages. Zero fields other than From and To are not
// applied.
type ChatQuery struct {
	From      string `json:"from"`
	To        string `json:"to"`
	Author    string `json:"author,omitzero"`
	Text      string `json:"text,omitzero"`
	Deleted   *bool  `json:"deleted,omitzero"`
	PageToken string `json:"pageToken,omitzero"`
}

// MemberQuery selects members. Zero fields are not applied.
type MemberQuery struct {
	Query     string `json:"query,omitzero"`
	Status    string `json:"status,omitzero"`
	PageToken string `json:"pageToken,omitzero"`
}

// Audit actions that compensate a member.
const (
	ActionCompensate    = "OUTAGE_COMPENSATE"
	ActionGrantTickets  = "TICKET_GRANT"
	ActionCancelWarning = "WARNING_CANCEL"
)

// AuditLog is one recorded change by an operator.
type AuditLog struct {
	CreatedAt   time.Time       `json:"createdAt"`
	Admin       MemberRef       `json:"admin"`
	Action      string          `json:"action"`
	Member      *MemberRef      `json:"member"`
	Room        *RoomRef        `json:"room"`
	Notice      *NoticeRef      `json:"notice"`
	ChatMessage *ChatMessageRef `json:"chatMessage"`
	Reason      string          `json:"reason"`
	Changes     []Change        `json:"changes"`
}

// NoticeRef names a notice by its title at the time of the change.
type NoticeRef struct {
	Title string `json:"title"`
}

// ChatMessageRef names a chat message.
type ChatMessageRef struct {
	SentAt time.Time `json:"sentAt"`
}

// Change is the value of one field before and after a change. A value is a
// string, a float64, a bool, or nil.
type Change struct {
	Field  string `json:"field"`
	Before any    `json:"before"`
	After  any    `json:"after"`
}

// AuditQuery selects audit logs. Zero fields are not applied.
type AuditQuery struct {
	From, To, AdminID, Action, MemberID, PageToken string
}

// TicketAdjustment grants or revokes tickets. Sending the same RequestID again
// has no further effect.
type TicketAdjustment struct {
	RequestID string `json:"requestId"`
	Type      string `json:"type"`
	Count     int    `json:"count"`
	Reason    string `json:"reason"`
}

// Rooms returns the rooms of a day in Korea, given as YYYY-MM-DD.
func (o *Operator) Rooms(ctx context.Context, date string) ([]*Room, error) {
	var out struct {
		Items []*Room `json:"items"`
	}
	err := o.get(ctx, "/admin/interview-rooms", query(map[string]string{"date": date}), &out)
	return out.Items, err
}

// Room returns a room with its participants.
func (o *Operator) Room(ctx context.Context, id int64) (*RoomDetail, error) {
	var out RoomDetail
	err := o.get(ctx, fmt.Sprintf("/admin/interview-rooms/%d", id), nil, &out)
	return &out, err
}

// RoomInput holds the values an operator chooses for a new room.
type RoomInput struct {
	Title string `json:"title"`
	Type  string `json:"roomType"`
	// ScheduleType is [OnDemand], or empty for a room that starts at StartsAt.
	ScheduleType string    `json:"scheduleType,omitzero"`
	StartsAt     time.Time `json:"startsAt,omitzero"`
	// OpensAt is when members can see the room. Core opens it at midnight of
	// the day it starts if this is zero.
	OpensAt          time.Time `json:"opensAt,omitzero"`
	IntervieweeSeats int       `json:"intervieweeSeats"`
	InterviewerSeats int       `json:"interviewerSeats"`
}

// CreateRoom creates a room and returns its ID.
func (o *Operator) CreateRoom(ctx context.Context, in RoomInput) (int64, error) {
	var out struct {
		ID int64 `json:"id"`
	}
	err := o.post(ctx, "/admin/interview-rooms", in, &out)
	return out.ID, err
}

// StartRoom starts an on-demand room.
func (o *Operator) StartRoom(ctx context.Context, id int64) error {
	return o.post(ctx, fmt.Sprintf("/admin/interview-rooms/%d/start", id), nil, nil)
}

// CancelRoom cancels a room that has not started.
func (o *Operator) CancelRoom(ctx context.Context, id int64, reason string) error {
	return o.post(ctx, fmt.Sprintf("/admin/interview-rooms/%d/cancel", id), reasonBody{reason}, nil)
}

// CompensateRoom compensates every participant of a room for an outage.
func (o *Operator) CompensateRoom(ctx context.Context, id int64, reason string) error {
	return o.post(ctx, fmt.Sprintf("/admin/interview-rooms/%d/compensate", id), reasonBody{reason}, nil)
}

// SearchMembers returns the members that match q.
func (o *Operator) SearchMembers(ctx context.Context, q MemberQuery) (*Page[*Member], error) {
	var out Page[*Member]
	err := o.post(ctx, "/admin/members/search", q, &out)
	return &out, err
}

// Member returns a member who has not withdrawn.
func (o *Operator) Member(ctx context.Context, id int64) (*MemberDetail, error) {
	var out MemberDetail
	err := o.get(ctx, fmt.Sprintf("/admin/members/%d", id), nil, &out)
	return &out, err
}

// Reservations returns a member's reservations.
func (o *Operator) Reservations(ctx context.Context, memberID int64, pageToken string) (*Page[*Reservation], error) {
	var out Page[*Reservation]
	err := o.get(ctx, fmt.Sprintf("/admin/members/%d/reservations", memberID), query(map[string]string{"pageToken": pageToken}), &out)
	return &out, err
}

// TicketTransactions returns the changes of a member's ticket balance.
func (o *Operator) TicketTransactions(ctx context.Context, memberID int64, pageToken string) (*Page[*TicketTransaction], error) {
	var out Page[*TicketTransaction]
	err := o.get(ctx, fmt.Sprintf("/admin/members/%d/ticket-transactions", memberID), query(map[string]string{"pageToken": pageToken}), &out)
	return &out, err
}

// AdjustTickets grants tickets to a member or revokes them.
func (o *Operator) AdjustTickets(ctx context.Context, memberID int64, a TicketAdjustment) error {
	return o.post(ctx, fmt.Sprintf("/admin/members/%d/adjust-tickets", memberID), a, nil)
}

// CancelWarning takes back one no-show warning. Sending the same requestID
// again has no further effect.
func (o *Operator) CancelWarning(ctx context.Context, memberID int64, requestID, reason string) error {
	body := struct {
		RequestID string `json:"requestId"`
		Reason    string `json:"reason"`
	}{requestID, reason}
	return o.post(ctx, fmt.Sprintf("/admin/members/%d/cancel-warning", memberID), body, nil)
}

// LiftRestriction ends a member's restriction and clears the warnings.
func (o *Operator) LiftRestriction(ctx context.Context, memberID int64, reason string) error {
	return o.post(ctx, fmt.Sprintf("/admin/members/%d/lift-restriction", memberID), reasonBody{reason}, nil)
}

// Notices returns every notice, newest first.
func (o *Operator) Notices(ctx context.Context) ([]*Notice, error) {
	var out struct {
		Items []*Notice `json:"items"`
	}
	err := o.get(ctx, "/notices", nil, &out)
	return out.Items, err
}

// CreateNotice publishes a notice.
func (o *Operator) CreateNotice(ctx context.Context, in NoticeInput) error {
	return o.post(ctx, "/admin/notices", in, nil)
}

// UpdateNotice replaces the values of a notice.
func (o *Operator) UpdateNotice(ctx context.Context, id int64, in NoticeInput) error {
	return o.call(ctx, http.MethodPatch, fmt.Sprintf("/admin/notices/%d", id), in, nil)
}

// DeleteNotice deletes a notice.
func (o *Operator) DeleteNotice(ctx context.Context, id int64, reason string) error {
	return o.post(ctx, fmt.Sprintf("/admin/notices/%d/delete", id), reasonBody{reason}, nil)
}

// SearchChat returns the chat messages that match q.
func (o *Operator) SearchChat(ctx context.Context, q ChatQuery) (*Page[*ChatMessage], error) {
	var out Page[*ChatMessage]
	err := o.post(ctx, "/admin/chat-messages/search", q, &out)
	return &out, err
}

// DeleteChat hides a chat message from members. The reason is empty if the
// sender has withdrawn.
func (o *Operator) DeleteChat(ctx context.Context, id int64, reason string) error {
	return o.post(ctx, fmt.Sprintf("/admin/chat-messages/%d/delete", id), reasonBody{reason}, nil)
}

// AuditLogs returns the audit logs that match q.
func (o *Operator) AuditLogs(ctx context.Context, q AuditQuery) (*Page[*AuditLog], error) {
	var out Page[*AuditLog]
	err := o.get(ctx, "/admin/audit-logs", query(map[string]string{
		"from": q.From, "to": q.To, "adminId": q.AdminID,
		"action": q.Action, "memberId": q.MemberID, "pageToken": q.PageToken,
	}), &out)
	return &out, err
}

type reasonBody struct {
	Reason string `json:"reason,omitzero"`
}

// query encodes parameters, leaving out empty ones.
func query(params map[string]string) url.Values {
	q := url.Values{}
	for name, value := range params {
		if value != "" {
			q.Set(name, value)
		}
	}
	return q
}
