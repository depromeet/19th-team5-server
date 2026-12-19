//go:build e2e

package protocol_test

import (
	"context"
	"fmt"
	"net/http"
	"os"
	"os/exec"
	"strconv"
	"strings"
	"testing"
	"time"
)

// TestInterviewLifecycle runs rooms that follow the real timeline and checks
// what core keeps: attendance, a no-show and the cancellation of an
// understaffed room, then a dropout, the finish and an evaluation right after
// it. It moves the rooms' start times with psql, so it needs the local compose
// stack. The no-show deadline and the dropout grace period are not
// configurable, so it takes about 17 minutes:
//
//	E2E_LIFECYCLE=1 go test -tags=e2e -run TestInterviewLifecycle -timeout 30m ./test/e2e/protocol
func TestInterviewLifecycle(t *testing.T) {
	if os.Getenv("E2E_LIFECYCLE") == "" {
		t.Skip("E2E_LIFECYCLE is not set")
	}
	s := &stack{
		coreURL:     strings.TrimRight(envOrDefault("E2E_CORE_URL", "http://localhost:8080"), "/"),
		realtimeURL: strings.TrimRight(envOrDefault("E2E_REALTIME_URL", "ws://localhost:8081"), "/"),
	}
	waitRealtimeReady(t.Context(), t, s.realtimeURL)

	// Subtests run in parallel so that their waits overlap.
	t.Run("understaffed_room_is_canceled", func(t *testing.T) {
		t.Parallel()
		ctx := t.Context()
		roomID := s.newRoom(ctx, t)
		interviewee := s.reserveNewMember(ctx, t, roomID, "INTERVIEWEE")
		interviewer := s.reserveNewMember(ctx, t, roomID, "INTERVIEWER")
		absent := s.reserveNewMember(ctx, t, roomID, "INTERVIEWER")
		s.openSoonBeforeNoShow(ctx, t, roomID)

		client := s.join(ctx, t, roomID, interviewee)
		s.join(ctx, t, roomID, interviewer)
		if err := s.waitValue(ctx, t, 10*time.Second, interviewee.status(roomID), "ATTENDED"); err != nil {
			t.Fatal(err)
		}

		time.Sleep(30 * time.Second)
		if err := client.waitStage(ctx, "CANCELED"); err != nil {
			t.Fatalf("%s waitStage(CANCELED): %v", client.name, err)
		}
		if err := s.waitValue(ctx, t, 10*time.Second, interviewee.status(roomID), "CANCELED"); err != nil {
			t.Fatal(err)
		}
		if err := s.waitValue(ctx, t, 10*time.Second, interviewer.status(roomID), "CANCELED"); err != nil {
			t.Fatal(err)
		}
		// core confirms the no-show a minute after realtime's deadline.
		if err := s.waitValue(ctx, t, 3*time.Minute, absent.status(roomID), "NO_SHOW"); err != nil {
			t.Fatal(err)
		}
		if got := s.warningCount(ctx, t, absent); got != 1 {
			t.Errorf("absent warningCount = %d, want 1", got)
		}
		if got := s.warningCount(ctx, t, interviewee); got != 0 {
			t.Errorf("interviewee warningCount = %d, want 0", got)
		}
	})

	t.Run("dropout_and_finish", func(t *testing.T) {
		t.Parallel()
		ctx := t.Context()
		roomID := s.newRoom(ctx, t)
		members := []*member{
			s.reserveNewMember(ctx, t, roomID, "INTERVIEWEE"),
			s.reserveNewMember(ctx, t, roomID, "INTERVIEWEE"),
			s.reserveNewMember(ctx, t, roomID, "INTERVIEWER"),
			s.reserveNewMember(ctx, t, roomID, "INTERVIEWER"),
		}
		interviewee, dropout, interviewer1, interviewer2 := members[0], members[1], members[2], members[3]
		opensAt := s.openSoonBeforeNoShow(ctx, t, roomID)

		clients := make([]*stackClient, len(members))
		for i, m := range members {
			clients[i] = s.join(ctx, t, roomID, m)
		}
		for _, m := range members {
			if err := s.waitValue(ctx, t, 10*time.Second, m.status(roomID), "ATTENDED"); err != nil {
				t.Fatal(err)
			}
		}

		// SEATING starts 20 minutes after the waiting room opens.
		time.Sleep(time.Until(opensAt.Add(20 * time.Minute)))
		for _, c := range clients {
			if err := c.waitStage(ctx, "SEATING"); err != nil {
				t.Fatalf("%s waitStage(SEATING): %v", c.name, err)
			}
		}
		for _, c := range clients[:2] {
			if err := c.write(ctx, "interview.sit", nil); err != nil {
				t.Fatalf("%s write(interview.sit): %v", c.name, err)
			}
		}
		if err := clients[2].waitStage(ctx, "INTERVIEWING"); err != nil {
			t.Fatalf("%s waitStage(INTERVIEWING): %v", clients[2].name, err)
		}
		const askedText = "가장 어려웠던 장애 대응 경험을 설명해 주세요."
		if err := clients[2].write(ctx, "interview.askQuestion", map[string]string{
			"targetParticipantId": clients[0].pid,
			"text":                askedText,
		}); err != nil {
			t.Fatalf("%s write(interview.askQuestion): %v", clients[2].name, err)
		}
		questionID, err := clients[0].waitQuestionID(ctx, askedText)
		if err != nil {
			t.Fatalf("%s waitQuestionID: %v", clients[0].name, err)
		}
		if questionID == "" {
			t.Fatalf("non-demo interview.askQuestion returned empty questionId")
		}
		if err := clients[1].write(ctx, "room.leave", nil); err != nil {
			t.Fatalf("%s write(room.leave): %v", clients[1].name, err)
		}
		if err := s.waitValue(ctx, t, 6*time.Minute, dropout.status(roomID), "NO_SHOW"); err != nil {
			t.Fatal(err)
		}
		if got := s.warningCount(ctx, t, dropout); got != 1 {
			t.Errorf("dropout warningCount = %d, want 1", got)
		}

		if err := clients[2].write(ctx, "interview.advanceStage", map[string]string{"expectedStage": "INTERVIEWING"}); err != nil {
			t.Fatalf("%s write(interview.advanceStage): %v", clients[2].name, err)
		}
		finished := fmt.Sprintf("SELECT finished_at IS NOT NULL FROM interview_room WHERE id = %d", roomID)
		if err := s.waitValue(ctx, t, 10*time.Second, finished, "t"); err != nil {
			t.Fatal(err)
		}

		// The evaluation opens at the finish, well before the scheduled end.
		evaluations := fmt.Sprintf("%s/api/v1/interview-rooms/%d/evaluations", s.coreURL, roomID)
		var status struct {
			Interviewees []struct {
				IntervieweeID int64 `json:"intervieweeId"`
			} `json:"interviewees"`
		}
		doJSON(ctx, t, http.MethodGet, evaluations, interviewer1.token, nil, &status)
		if len(status.Interviewees) != 1 {
			t.Fatalf("GET evaluations interviewees = %v, want only the one who stayed", status.Interviewees)
		}
		intervieweeReservationID := status.Interviewees[0].IntervieweeID
		for _, iv := range []*member{interviewer1, interviewer2} {
			doJSON(ctx, t, http.MethodPost, evaluations, iv.token, map[string]any{
				"intervieweeId":       intervieweeReservationID,
				"goodKeywords":        []string{"SPECIFIC_EXAMPLE"},
				"improvementKeywords": []string{"LACKS_EVIDENCE"},
			}, nil)
		}
		if err := s.waitValue(ctx, t, time.Second, interviewee.status(roomID), "ATTENDED"); err != nil {
			t.Fatal(err)
		}
		// Both interviewers submitted, so the result envelope opens immediately (EVL-03).
		var result struct {
			Questions []struct {
				QuestionID string `json:"questionId"`
				Text       string `json:"text"`
				AskedAt    string `json:"askedAt"`
			} `json:"questions"`
		}
		resultURL := fmt.Sprintf("%s/api/v1/reservations/%d/result", s.coreURL, intervieweeReservationID)
		doJSON(ctx, t, http.MethodGet, resultURL, interviewee.token, nil, &result)
		if len(result.Questions) != 1 {
			t.Fatalf("GET %s questions = %+v (len %d), want 1 question", resultURL, result.Questions, len(result.Questions))
		}
		got := result.Questions[0]
		if got.QuestionID != questionID {
			t.Errorf("GET %s questions[0].questionId = %q, want %q", resultURL, got.QuestionID, questionID)
		}
		if got.Text != askedText {
			t.Errorf("GET %s questions[0].text = %q, want %q", resultURL, got.Text, askedText)
		}
		if got.AskedAt == "" {
			t.Errorf("GET %s questions[0].askedAt = %q, want non-empty timestamp", resultURL, got.AskedAt)
		}
	})
}

// stack is the running compose stack under test.
type stack struct {
	coreURL, realtimeURL string
}

// member is an account that signed up for one test run.
type member struct {
	email, token string
	id           int64
}

// status is the query for the status of m's reservation in roomID.
func (m *member) status(roomID int64) string {
	return fmt.Sprintf("SELECT status FROM reservation WHERE room_id = %d AND member_id = %d", roomID, m.id)
}

// psql runs query in the compose stack's database and returns its output.
func (s *stack) psql(ctx context.Context, t *testing.T, query string) string {
	t.Helper()
	// The queries are built from the test's own numbers and addresses.
	//nolint:gosec // G204
	cmd := exec.CommandContext(ctx, "docker", "compose", "exec", "-T", "postgres",
		"psql", "-U", "core", "-d", "core", "-qtAc", query)
	cmd.Dir = "../../../../.."
	out, err := cmd.CombinedOutput()
	if err != nil {
		t.Fatalf("psql %q: %v: %s", query, err, out)
	}
	return strings.TrimSpace(string(out))
}

// waitValue runs query until it returns want.
func (s *stack) waitValue(ctx context.Context, t *testing.T, within time.Duration, query, want string) error {
	t.Helper()
	deadline := time.Now().Add(within)
	for {
		got := s.psql(ctx, t, query)
		if got == want {
			return nil
		}
		if time.Now().After(deadline) {
			return fmt.Errorf("%q = %q after %v, want %q", query, got, within, want)
		}
		time.Sleep(time.Second)
	}
}

func (s *stack) warningCount(ctx context.Context, t *testing.T, m *member) int {
	t.Helper()
	var me struct {
		WarningCount int `json:"warningCount"`
	}
	doJSON(ctx, t, http.MethodGet, s.coreURL+"/api/v1/members/me", m.token, nil, &me)
	return me.WarningCount
}

// newRoom inserts a room that can still be reserved, 3 hours from now.
func (s *stack) newRoom(ctx context.Context, t *testing.T) int64 {
	t.Helper()
	out := s.psql(ctx, t, "INSERT INTO interview_room (title, room_type, starts_at, opens_at, interviewee_seats, interviewer_seats, created_at, updated_at) VALUES ('[E2E]', 'PERSONALITY', now() + interval '3 hours', now() - interval '1 hour', 2, 2, now(), now()) RETURNING id")
	id, err := strconv.ParseInt(out, 10, 64)
	if err != nil {
		t.Fatalf("new room id %q: %v", out, err)
	}
	return id
}

// openSoonBeforeNoShow moves roomID so that its waiting room has been open
// long enough to leave 30 seconds until the no-show deadline, and returns when
// it opened. realtime reads the time at the first join, so call it before.
func (s *stack) openSoonBeforeNoShow(ctx context.Context, t *testing.T, roomID int64) time.Time {
	t.Helper()
	opensAt := time.Now().Add(-9*time.Minute - 30*time.Second)
	s.psql(ctx, t, fmt.Sprintf("UPDATE interview_room SET starts_at = '%s', capacity_checked_at = now() WHERE id = %d",
		opensAt.UTC().Format(time.RFC3339Nano), roomID))
	return opensAt
}

// reserveNewMember signs up a member with what a reservation of role needs and
// reserves it in roomID.
func (s *stack) reserveNewMember(ctx context.Context, t *testing.T, roomID int64, role string) *member {
	t.Helper()
	m := &member{email: fmt.Sprintf("e2e-%d@example.com", time.Now().UnixNano())}
	var tokens struct {
		AccessToken string `json:"accessToken"`
	}
	doJSON(ctx, t, http.MethodPost, s.coreURL+"/api/v1/auth/signup", "",
		map[string]any{
			"email": m.email, "password": "e2e-test-1234", "verificationToken": verifiedEmailToken(ctx, t, s.coreURL, m.email),
			"privacyConsent": map[string]any{"agreed": true, "version": currentPrivacyVersion(ctx, t, s.coreURL)},
		}, &tokens)
	m.token = tokens.AccessToken
	doJSON(ctx, t, http.MethodPost, s.coreURL+"/api/v1/members/me/onboarding", m.token,
		map[string]any{"nickname": "이투이", "avatarId": 1}, nil)
	if role == "INTERVIEWEE" {
		doJSON(ctx, t, http.MethodPost, s.coreURL+"/api/v1/members/me/experiences", m.token, map[string]string{
			"title": "E2E", "role": "개발", "description": "E2E 시험 서류", "startMonth": "2024-01",
		}, nil)
	}
	doJSON(ctx, t, http.MethodPost, s.coreURL+"/api/v1/reservations", m.token,
		map[string]any{"roomId": roomID, "role": role}, nil)
	id, err := strconv.ParseInt(s.psql(ctx, t, fmt.Sprintf("SELECT id FROM member WHERE email = '%s'", m.email)), 10, 64)
	if err != nil {
		t.Fatalf("member id of %s: %v", m.email, err)
	}
	m.id = id
	return m
}

func (s *stack) join(ctx context.Context, t *testing.T, roomID int64, m *member) *stackClient {
	t.Helper()
	return joinRoom(ctx, t, s.coreURL, s.realtimeURL, strconv.FormatInt(roomID, 10), m.email, m.token)
}
