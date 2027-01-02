//go:build e2e

package protocol_test

import (
	"context"
	"fmt"
	"net/http"
	"strconv"
	"strings"
	"testing"
	"time"
)

// adminEmail is the seed operator of core's local profile
// (docs/design/dev-seed.md).
const adminEmail = "admin1@moing.test"

// TestOnDemandInterview runs an on-demand room from its creation to the result:
// an operator creates it, two members reserve and attend it, the operator starts
// it, and the interviewee reads the evaluation after it finishes.
func TestOnDemandInterview(t *testing.T) {
	requireImmediateFinish(t)
	ctx := t.Context()
	coreURL := strings.TrimRight(envOrDefault("E2E_CORE_URL", "http://localhost:8080"), "/")
	realtimeURL := strings.TrimRight(envOrDefault("E2E_REALTIME_URL", "ws://localhost:8081"), "/")
	password := envOrDefault("E2E_SEED_PASSWORD", "1234")
	waitRealtimeReady(ctx, t, realtimeURL)

	admin := login(ctx, t, coreURL, adminEmail, password)
	var room struct {
		ID int64 `json:"id"`
	}
	doJSON(ctx, t, http.MethodPost, coreURL+"/api/v1/admin/interview-rooms", admin, map[string]any{
		"title": "E2E 자유방", "roomType": "PERSONALITY", "scheduleType": "ON_DEMAND", "intervieweeSeats": 1, "interviewerSeats": 1,
	}, &room)
	roomURL := fmt.Sprintf("%s/api/v1/admin/interview-rooms/%d", coreURL, room.ID)
	started := false
	// A room left open would keep both members from reserving in the next run.
	t.Cleanup(func() {
		if !started {
			doJSON(context.WithoutCancel(ctx), t, http.MethodPost, roomURL+"/cancel", admin, map[string]string{"reason": "E2E 정리"}, nil)
		}
	})

	interviewerToken := login(ctx, t, coreURL, interviewerEmail, password)
	intervieweeToken := login(ctx, t, coreURL, intervieweeEmail, password)
	interviewID := strconv.FormatInt(room.ID, 10)

	createReservation(ctx, t, coreURL, interviewerToken, room.ID, "INTERVIEWER")
	interviewer := joinRoom(ctx, t, coreURL, realtimeURL, interviewID, interviewerEmail, interviewerToken)
	// realtime loaded the members before this reservation.
	intervieweeID := createReservation(ctx, t, coreURL, intervieweeToken, room.ID, "INTERVIEWEE")
	interviewee := joinRoom(ctx, t, coreURL, realtimeURL, interviewID, intervieweeEmail, intervieweeToken)
	clients := []*stackClient{interviewer, interviewee}
	for _, c := range clients {
		if err := c.waitStage(ctx, "WAITING"); err != nil {
			t.Fatalf("%s waitStage(WAITING): %v", c.name, err)
		}
		c.completeMicCheck(ctx)
	}
	if err := waitAttended(ctx, t, roomURL, admin, len(clients)); err != nil {
		t.Fatal(err)
	}

	doJSON(ctx, t, http.MethodPost, roomURL+"/start", admin, nil, nil)
	started = true
	for _, c := range clients {
		if err := c.waitStage(ctx, "SEATING"); err != nil {
			t.Fatalf("%s waitStage(SEATING): %v", c.name, err)
		}
	}
	if err := interviewee.write(ctx, "interview.sit", nil); err != nil {
		t.Fatalf("%s write(interview.sit): %v", interviewee.name, err)
	}
	if err := interviewer.waitStage(ctx, "INTERVIEWING"); err != nil {
		t.Fatalf("%s waitStage(INTERVIEWING): %v", interviewer.name, err)
	}
	if err := interviewer.write(ctx, "interview.advanceStage", map[string]string{"expectedStage": "INTERVIEWING"}); err != nil {
		t.Fatalf("%s write(interview.advanceStage): %v", interviewer.name, err)
	}
	if err := interviewee.waitStage(ctx, "FINISHED"); err != nil {
		t.Fatalf("%s waitStage(FINISHED): %v", interviewee.name, err)
	}

	// realtime reports the finish after it tells the participants.
	time.Sleep(time.Second)
	doJSON(ctx, t, http.MethodPost, fmt.Sprintf("%s/api/v1/interview-rooms/%d/evaluations", coreURL, room.ID), interviewerToken, map[string]any{
		"intervieweeId": intervieweeID, "goodKeywords": []string{"SPECIFIC_EXAMPLE"}, "improvementKeywords": []string{"NONE"},
	}, nil)
	var result struct {
		Interviewers []struct{} `json:"interviewers"`
	}
	doJSON(ctx, t, http.MethodGet, fmt.Sprintf("%s/api/v1/reservations/%d/result", coreURL, intervieweeID), intervieweeToken, nil, &result)
	if got := len(result.Interviewers); got != 1 {
		t.Errorf("result has %d interviewers, want 1", got)
	}
}

// waitAttended waits until n participants of the room at roomURL attended.
func waitAttended(ctx context.Context, t *testing.T, roomURL, adminToken string, n int) error {
	t.Helper()
	deadline := time.Now().Add(10 * time.Second)
	for {
		var room struct {
			Participants []struct {
				Status string `json:"status"`
			} `json:"participants"`
		}
		doJSON(ctx, t, http.MethodGet, roomURL, adminToken, nil, &room)
		attended := 0
		for _, p := range room.Participants {
			if p.Status == "ATTENDED" {
				attended++
			}
		}
		if attended == n {
			return nil
		}
		if time.Now().After(deadline) {
			return fmt.Errorf("%s has %d attended participants after 10s, want %d", roomURL, attended, n)
		}
		time.Sleep(200 * time.Millisecond)
	}
}
