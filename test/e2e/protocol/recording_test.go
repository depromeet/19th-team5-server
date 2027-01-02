//go:build e2e

package protocol_test

import (
	"bytes"
	"context"
	"encoding/json/v2"
	"fmt"
	"io"
	"net/http"
	"os/exec"
	"strings"
	"testing"
	"time"
)

// TestAnswerRecordingUpload asks a question in a free room, then uploads the
// answer as the frontend does: start, PUT to the presigned URL and complete.
// Withdrawing removes the row and the object. It reads postgres and the local
// S3 with docker compose exec, so it needs the local compose stack.
func TestAnswerRecordingUpload(t *testing.T) {
	requireSignup(t)
	requireImmediateFinish(t)
	ctx := t.Context()
	s := &stack{
		coreURL:     strings.TrimRight(envOrDefault("E2E_CORE_URL", "http://localhost:8080"), "/"),
		realtimeURL: strings.TrimRight(envOrDefault("E2E_REALTIME_URL", "ws://localhost:8081"), "/"),
	}
	waitRealtimeReady(ctx, t, s.realtimeURL)

	admin := login(ctx, t, s.coreURL, adminEmail, envOrDefault("E2E_SEED_PASSWORD", "1234"))
	var room struct {
		ID int64 `json:"id"`
	}
	doJSON(ctx, t, http.MethodPost, s.coreURL+"/api/v1/admin/interview-rooms", admin, map[string]any{
		"title": "E2E 녹음", "roomType": "PERSONALITY", "scheduleType": "ON_DEMAND", "intervieweeSeats": 1, "interviewerSeats": 1,
	}, &room)
	roomURL := fmt.Sprintf("%s/api/v1/admin/interview-rooms/%d", s.coreURL, room.ID)

	interviewer := s.reserveNewMember(ctx, t, room.ID, "INTERVIEWER")
	interviewee := s.reserveNewMember(ctx, t, room.ID, "INTERVIEWEE")
	interviewerClient := s.join(ctx, t, room.ID, interviewer)
	intervieweeClient := s.join(ctx, t, room.ID, interviewee)
	for _, c := range []*stackClient{interviewerClient, intervieweeClient} {
		if err := c.waitStage(ctx, "WAITING"); err != nil {
			t.Fatalf("%s waitStage(WAITING): %v", c.name, err)
		}
		c.completeMicCheck(ctx)
	}
	if err := waitAttended(ctx, t, roomURL, admin, 2); err != nil {
		t.Fatal(err)
	}
	doJSON(ctx, t, http.MethodPost, roomURL+"/start", admin, nil, nil)
	if err := intervieweeClient.waitStage(ctx, "SEATING"); err != nil {
		t.Fatalf("waitStage(SEATING): %v", err)
	}
	if err := intervieweeClient.write(ctx, "interview.sit", nil); err != nil {
		t.Fatalf("write(interview.sit): %v", err)
	}
	if err := interviewerClient.waitStage(ctx, "INTERVIEWING"); err != nil {
		t.Fatalf("waitStage(INTERVIEWING): %v", err)
	}
	const asked = "녹음 E2E 질문입니다."
	if err := interviewerClient.write(ctx, "interview.askQuestion", map[string]string{
		"targetParticipantId": intervieweeClient.pid, "text": asked,
	}); err != nil {
		t.Fatalf("write(interview.askQuestion): %v", err)
	}
	questionID, err := intervieweeClient.waitQuestionID(ctx, asked)
	if err != nil || questionID == "" {
		t.Fatalf("waitQuestionID = %q, %v", questionID, err)
	}

	reservationID := s.psql(ctx, t, fmt.Sprintf(
		"SELECT id FROM reservation WHERE room_id = %d AND member_id = %d", room.ID, interviewee.id))
	recordingURL := fmt.Sprintf("%s/api/v1/reservations/%s/questions/%s/recording", s.coreURL, reservationID, questionID)
	// A WebM file starts with the EBML magic; core reads no further.
	audio := append([]byte{0x1A, 0x45, 0xDF, 0xA3}, bytes.Repeat([]byte{7}, 64*1024)...)
	startBody := map[string]any{"contentType": "audio/webm;codecs=opus", "sizeBytes": len(audio), "durationSeconds": 12}

	// Someone else's question is a plain 404.
	expectError(ctx, t, recordingURL, interviewer.token, startBody, http.StatusNotFound, "NOT_FOUND")

	var started struct {
		QuestionID string `json:"questionId"`
		Upload     struct {
			URL     string            `json:"url"`
			Method  string            `json:"method"`
			Headers map[string]string `json:"headers"`
		} `json:"upload"`
	}
	doJSON(ctx, t, http.MethodPost, recordingURL, interviewee.token, startBody, &started)
	if started.QuestionID != questionID {
		t.Fatalf("start questionId = %q, want %q", started.QuestionID, questionID)
	}
	expectError(ctx, t, recordingURL+"/complete", interviewee.token, nil, http.StatusConflict, "RECORDING_UPLOAD_INCOMPLETE")

	// The browser asks first whether its origin may PUT there.
	preflight := send(ctx, t, http.MethodOptions, started.Upload.URL, map[string]string{
		"Origin":                         envOrDefault("E2E_APP_ORIGIN", "http://localhost:3000"),
		"Access-Control-Request-Method":  http.MethodPut,
		"Access-Control-Request-Headers": "content-type",
	}, nil)
	if preflight.status/100 != 2 || preflight.header.Get("Access-Control-Allow-Origin") == "" {
		t.Fatalf("preflight = %d, allow-origin %q", preflight.status, preflight.header.Get("Access-Control-Allow-Origin"))
	}
	// The signature covers the declared size.
	if got := send(ctx, t, started.Upload.Method, started.Upload.URL, started.Upload.Headers, audio[:100]); got.status != http.StatusForbidden {
		t.Errorf("PUT with another size = %d, want 403", got.status)
	}
	if got := send(ctx, t, started.Upload.Method, started.Upload.URL, started.Upload.Headers, audio); got.status != http.StatusOK {
		t.Fatalf("PUT = %d, want 200; body: %s", got.status, got.body)
	}

	var completed, again struct {
		QuestionID      string `json:"questionId"`
		DurationSeconds int    `json:"durationSeconds"`
		UploadedAt      string `json:"uploadedAt"`
	}
	doJSON(ctx, t, http.MethodPost, recordingURL+"/complete", interviewee.token, nil, &completed)
	doJSON(ctx, t, http.MethodPost, recordingURL+"/complete", interviewee.token, nil, &again)
	if completed.QuestionID != questionID || completed.DurationSeconds != 12 || completed.UploadedAt == "" || again != completed {
		t.Errorf("complete = %+v, again = %+v", completed, again)
	}
	expectError(ctx, t, recordingURL, interviewee.token, startBody, http.StatusConflict, "RECORDING_ALREADY_UPLOADED")

	row := fmt.Sprintf("SELECT status || ' ' || object_key FROM answer_recording WHERE asked_question_id = %s", questionID)
	status, key, _ := strings.Cut(s.psql(ctx, t, row), " ")
	if status != "COMPLETE" {
		t.Fatalf("recording status = %q", status)
	}
	name := key[strings.LastIndex(key, "/")+1:]
	if !strings.Contains(listObjects(ctx, t, "recordings"), name) {
		t.Errorf("object %s is not in the bucket", key)
	}
	if strings.Contains(listObjects(ctx, t, "recording-uploads"), name) {
		t.Errorf("upload copy of %s was not deleted", key)
	}

	if err := interviewerClient.write(ctx, "interview.advanceStage", map[string]string{"expectedStage": "INTERVIEWING"}); err != nil {
		t.Fatalf("write(interview.advanceStage): %v", err)
	}
	if err := intervieweeClient.waitStage(ctx, "FINISHED"); err != nil {
		t.Fatalf("waitStage(FINISHED): %v", err)
	}
	// realtime reports the finish after it tells the participants.
	finished := fmt.Sprintf("SELECT finished_at IS NOT NULL FROM interview_room WHERE id = %d", room.ID)
	if err := s.waitValue(ctx, t, 10*time.Second, finished, "t"); err != nil {
		t.Fatal(err)
	}

	doJSON(ctx, t, http.MethodDelete, s.coreURL+"/api/v1/members/me", interviewee.token, nil, nil)
	count := "SELECT count(*) FROM answer_recording WHERE asked_question_id = " + questionID
	if got := s.psql(ctx, t, count); got != "0" {
		t.Errorf("recording rows after withdrawal = %s", got)
	}
	if strings.Contains(listObjects(ctx, t, "recordings"), name) {
		t.Errorf("object %s remains after withdrawal", key)
	}
}

// expectError posts body and wants status with the error code.
func expectError(ctx context.Context, t *testing.T, targetURL, token string, body any, status int, code string) {
	t.Helper()
	var data []byte
	headers := map[string]string{"Authorization": "Bearer " + token}
	if body != nil {
		var err error
		if data, err = json.Marshal(body); err != nil {
			t.Fatalf("json.Marshal() error = %v", err)
		}
		headers["Content-Type"] = "application/json"
	}
	got := send(ctx, t, http.MethodPost, targetURL, headers, data)
	if got.status != status || !strings.Contains(got.body, `"`+code+`"`) {
		t.Errorf("POST %s = %d %s, want %d %s", targetURL, got.status, got.body, status, code)
	}
}

type response struct {
	status int
	header http.Header
	body   string
}

// send makes a request and returns the response whatever its status is.
func send(ctx context.Context, t *testing.T, method, targetURL string, headers map[string]string, body []byte) response {
	t.Helper()
	req, err := http.NewRequestWithContext(ctx, method, targetURL, bytes.NewReader(body))
	if err != nil {
		t.Fatalf("http.NewRequest(%s) error = %v", method, err)
	}
	for k, v := range headers {
		req.Header.Set(k, v)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("%s error = %v", method, err)
	}
	defer func() {
		_ = resp.Body.Close()
	}()
	data, err := io.ReadAll(resp.Body)
	if err != nil {
		t.Fatalf("%s read body: %v", method, err)
	}
	return response{status: resp.StatusCode, header: resp.Header, body: string(data)}
}

// listObjects lists the files under prefix in the recording bucket of the
// local S3.
func listObjects(ctx context.Context, t *testing.T, prefix string) string {
	t.Helper()
	// prefix is one of the test's own constants.
	//nolint:gosec // G204
	cmd := exec.CommandContext(ctx, "docker", "compose", "exec", "-T", "seaweedfs", "weed", "shell")
	cmd.Dir = "../../.."
	cmd.Stdin = strings.NewReader("fs.ls /buckets/recording/" + prefix + "\n")
	out, err := cmd.CombinedOutput()
	if err != nil {
		t.Fatalf("weed shell: %v: %s", err, out)
	}
	return string(out)
}
