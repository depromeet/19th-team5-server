package interview

import (
	"context"
	"encoding/json/v2"
	"errors"
	"fmt"
	"slices"
	"sync"
	"testing"
	"testing/synctest"
	"time"

	"github.com/google/go-cmp/cmp"
)

type sentMessage struct {
	participantID string
	raw           string
}

type fakeSender struct {
	mu   sync.Mutex
	sent []sentMessage
}

func (f *fakeSender) send(_ context.Context, participantID string, msg []byte) {
	f.mu.Lock()
	f.sent = append(f.sent, sentMessage{participantID: participantID, raw: string(msg)})
	f.mu.Unlock()
}

func (f *fakeSender) take() []sentMessage {
	f.mu.Lock()
	out := f.sent
	f.sent = nil
	f.mu.Unlock()
	return out
}

// newTestRoom creates a Room whose SEATING starts startIn after now. Call it
// inside a synctest bubble, where now is 2000-01-01T00:00:00Z.
func newTestRoom(startIn time.Duration) (*Room, *fakeSender) {
	f := &fakeSender{}
	r := NewRoom(f.send, Options{Schedule: Schedule{
		WaitingRoomOpenTime: time.Now(),
		StartTime:           time.Now().Add(startIn),
		Duration:            360 * time.Second,
	}, ExpectedInterviewees: 2})
	return r, f
}

// at returns the wire form of 2000-01-01 at clock (hh:mm:ss) in UTC.
func at(clock string) string {
	return "2000-01-01T" + clock + ".000Z"
}

func mustMarshal(t *testing.T, typ string, payload any) string {
	t.Helper()
	data, err := json.Marshal(serverEnvelope{Type: typ, Payload: payload}, json.Deterministic(true))
	if err != nil {
		t.Fatalf("json.Marshal(%q) failed: %v", typ, err)
	}
	return string(data)
}

func wantState(t *testing.T, p statePayload) string {
	t.Helper()
	return mustMarshal(t, typeState, p)
}

func wantError(t *testing.T, reason, cause, field string) string {
	t.Helper()
	return mustMarshal(t, typeError, (&messageError{reason: reason, cause: cause, field: field}).payload())
}

func to(raw string, pids ...string) []sentMessage {
	out := make([]sentMessage, 0, len(pids))
	for _, pid := range pids {
		out = append(out, sentMessage{participantID: pid, raw: raw})
	}
	return out
}

var sentCmp = cmp.AllowUnexported(sentMessage{})

func TestReceiveErrors(t *testing.T) {
	tests := []struct {
		name   string
		from   string
		msg    string
		reason string
		cause  string
		field  string
	}{
		{
			name:   "server_only_type",
			from:   "p1",
			msg:    `{"type":"interview.state"}`,
			reason: reasonInvalidMessage,
			cause:  causeUnknownType,
			field:  "/type",
		},
		{
			name:   "interviewer_sits",
			from:   "p1",
			msg:    `{"type":"interview.sit"}`,
			reason: reasonPermissionDenied,
			cause:  causeRoleNotAllowed,
			field:  "",
		},
		{
			name:   "interviewee_advances_with_bad_payload",
			from:   "p2",
			msg:    `{"type":"interview.advanceStage","payload":{"expectedStage":1}}`,
			reason: reasonPermissionDenied,
			cause:  causeRoleNotAllowed,
			field:  "",
		},
		{
			name:   "wrong_field_type",
			from:   "p1",
			msg:    `{"type":"interview.advanceStage","payload":{"expectedStage":1}}`,
			reason: reasonInvalidMessage,
			cause:  causeWrongFieldType,
			field:  "/payload/expectedStage",
		},
		{
			name:   "case_sensitive_field",
			from:   "p1",
			msg:    `{"type":"interview.advanceStage","payload":{"ExpectedStage":"WAITING"}}`,
			reason: reasonInvalidMessage,
			cause:  causeMissingField,
			field:  "/payload/expectedStage",
		},
		{
			name:   "unknown_stage_value",
			from:   "p1",
			msg:    `{"type":"interview.advanceStage","payload":{"expectedStage":"STARTED"}}`,
			reason: reasonInvalidMessage,
			cause:  causeInvalidFieldValue,
			field:  "/payload/expectedStage",
		},
		{
			name:   "stale_expected_stage",
			from:   "p1",
			msg:    `{"type":"interview.advanceStage","payload":{"expectedStage":"INTERVIEWING"}}`,
			reason: reasonFailedPrecondition,
			cause:  causeStageMismatch,
			field:  "",
		},
		{
			name:   "advance_in_waiting",
			from:   "p1",
			msg:    `{"type":"interview.advanceStage","payload":{"expectedStage":"WAITING"}}`,
			reason: reasonFailedPrecondition,
			cause:  causeInvalidStage,
			field:  "",
		},
		{
			name:   "interviewee_asks",
			from:   "p2",
			msg:    `{"type":"interview.askQuestion","payload":{"targetParticipantId":"p2","text":"q"}}`,
			reason: reasonPermissionDenied,
			cause:  causeRoleNotAllowed,
			field:  "",
		},
		{
			name:   "ask_payload_omitted",
			from:   "p1",
			msg:    `{"type":"interview.askQuestion"}`,
			reason: reasonInvalidMessage,
			cause:  causeMissingField,
			field:  "/payload/targetParticipantId",
		},
		{
			name:   "ask_text_missing",
			from:   "p1",
			msg:    `{"type":"interview.askQuestion","payload":{"targetParticipantId":"p2"}}`,
			reason: reasonInvalidMessage,
			cause:  causeMissingField,
			field:  "/payload/text",
		},
		{
			name:   "ask_wrong_field_type",
			from:   "p1",
			msg:    `{"type":"interview.askQuestion","payload":{"targetParticipantId":"p2","text":1}}`,
			reason: reasonInvalidMessage,
			cause:  causeWrongFieldType,
			field:  "/payload/text",
		},
		{
			name:   "ask_in_waiting",
			from:   "p1",
			msg:    `{"type":"interview.askQuestion","payload":{"targetParticipantId":"p2","text":"q"}}`,
			reason: reasonFailedPrecondition,
			cause:  causeInvalidStage,
			field:  "",
		},
		{
			name:   "ask_blank_text",
			from:   "p1",
			msg:    `{"type":"interview.askQuestion","payload":{"targetParticipantId":"p2","text":" \n "}}`,
			reason: reasonInvalidMessage,
			cause:  causeInvalidFieldValue,
			field:  "/payload/text",
		},
		{
			name:   "sit_in_waiting",
			from:   "p2",
			msg:    `{"type":"interview.sit"}`,
			reason: reasonFailedPrecondition,
			cause:  causeInvalidStage,
			field:  "",
		},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				ctx := t.Context()
				r, f := newTestRoom(time.Minute)
				r.Join(ctx, "p1", "m1", roleInterviewer)
				r.Join(ctx, "p2", "m2", roleInterviewee)
				synctest.Wait()
				f.take()

				r.Receive(ctx, tt.from, []byte(tt.msg))
				synctest.Wait()
				if diff := cmp.Diff(to(wantError(t, tt.reason, tt.cause, tt.field), tt.from), f.take(), sentCmp); diff != "" {
					t.Errorf("Receive(%s) sent messages diff (-want +got):\n%s", tt.msg, diff)
				}
			})
		})
	}
}

func TestTimersAdvanceEveryStage(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		r, f := newTestRoom(time.Minute)

		r.Join(ctx, "p1", "m1", roleInterviewer)
		r.Join(ctx, "p2", "m2", roleInterviewee)
		synctest.Wait()
		waiting := wantState(t, statePayload{
			Stage:          stageWaiting,
			ServerTime:     at("00:00:00"),
			StageStartTime: at("00:00:00"),
			StageEndTime:   at("00:01:00"),
		})
		if diff := cmp.Diff(append(to(waiting, "p1"), to(waiting, "p2")...), f.take(), sentCmp); diff != "" {
			t.Errorf("Join(p1), Join(p2) in WAITING: sent messages diff (-want +got):\n%s", diff)
		}

		steps := []struct {
			name  string
			sleep time.Duration
			want  statePayload
		}{
			{
				name:  "start time reached",
				sleep: time.Minute,
				want: statePayload{
					Stage:                stageSeating,
					ServerTime:           at("00:01:00"),
					StageStartTime:       at("00:01:00"),
					StageEndTime:         at("00:02:00"),
					SeatedParticipantIDs: []string{"p1"},
				},
			},
			{
				name:  "seating expired",
				sleep: time.Minute,
				want: statePayload{
					Stage:                stageInterviewing,
					ServerTime:           at("00:02:00"),
					StageStartTime:       at("00:02:00"),
					StageEndTime:         at("00:07:00"),
					SeatedParticipantIDs: []string{"p1"},
					AutoSeated:           true,
				},
			},
			{
				name:  "interviewing expired",
				sleep: 5 * time.Minute,
				want: statePayload{
					Stage:                stageFinished,
					ServerTime:           at("00:07:00"),
					StageStartTime:       at("00:07:00"),
					SeatedParticipantIDs: []string{"p1"},
					AutoSeated:           true,
				},
			},
		}
		for _, s := range steps {
			time.Sleep(s.sleep)
			synctest.Wait()
			if diff := cmp.Diff(to(wantState(t, s.want), "p1", "p2"), f.take(), sentCmp); diff != "" {
				t.Errorf("time.Sleep(%v) for %s: sent messages diff (-want +got):\n%s", s.sleep, s.name, diff)
			}
		}

	})
}

func TestOnStageChange(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		f := &fakeSender{}
		var got []string
		r := NewRoom(f.send, Options{
			Schedule: Schedule{
				WaitingRoomOpenTime: time.Now(),
				StartTime:           time.Now().Add(time.Minute),
				Duration:            360 * time.Second,
			},
			ExpectedInterviewees: 1,
			OnStageChange: func(_ context.Context, stage string) {
				got = append(got, stage)
			},
		})

		r.Join(ctx, "p1", "m1", roleInterviewer)
		r.Join(ctx, "p2", "m2", roleInterviewee)
		time.Sleep(time.Minute)
		time.Sleep(time.Minute)
		time.Sleep(5 * time.Minute)
		synctest.Wait()

		want := []string{stageWaiting, stageSeating, stageInterviewing, stageFinished}
		if diff := cmp.Diff(want, got); diff != "" {
			t.Errorf("OnStageChange stages diff (-want +got):\n%s", diff)
		}
	})
}

func TestSeatingAndAdvanceStage(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		r, f := newTestRoom(0)
		seating := func(seated ...string) string {
			return wantState(t, statePayload{
				Stage:                stageSeating,
				ServerTime:           at("00:00:00"),
				StageStartTime:       at("00:00:00"),
				StageEndTime:         at("00:01:00"),
				SeatedParticipantIDs: seated,
			})
		}

		r.Join(ctx, "p1", "m1", roleInterviewer)
		synctest.Wait()
		if diff := cmp.Diff(to(seating("p1"), "p1"), f.take(), sentCmp); diff != "" {
			t.Errorf("Join(p1, INTERVIEWER) opening SEATING: sent messages diff (-want +got):\n%s", diff)
		}

		r.Join(ctx, "p2", "m2", roleInterviewee)
		synctest.Wait()
		if diff := cmp.Diff(to(seating("p1"), "p2"), f.take(), sentCmp); diff != "" {
			t.Errorf("Join(p2, INTERVIEWEE): sent messages diff (-want +got):\n%s", diff)
		}

		r.Join(ctx, "p3", "m3", roleInterviewer)
		synctest.Wait()
		if diff := cmp.Diff(to(seating("p1", "p3"), "p1", "p2", "p3"), f.take(), sentCmp); diff != "" {
			t.Errorf("Join(p3, INTERVIEWER) during SEATING: sent messages diff (-want +got):\n%s", diff)
		}

		r.Join(ctx, "p3", "m3", roleInterviewer)
		synctest.Wait()
		if diff := cmp.Diff(to(seating("p1", "p3"), "p3"), f.take(), sentCmp); diff != "" {
			t.Errorf("Join(p3, INTERVIEWER) again: sent messages diff (-want +got):\n%s", diff)
		}

		r.Leave(ctx, "p3")
		synctest.Wait()
		if diff := cmp.Diff(to(seating("p1"), "p1", "p2"), f.take(), sentCmp); diff != "" {
			t.Errorf("Leave(p3): sent messages diff (-want +got):\n%s", diff)
		}

		r.Join(ctx, "p4", "m4", roleInterviewee)
		r.Leave(ctx, "p4")
		synctest.Wait()
		if diff := cmp.Diff(to(seating("p1"), "p4"), f.take(), sentCmp); diff != "" {
			t.Errorf("Join(p4), Leave(p4): sent messages diff (-want +got):\n%s", diff)
		}

		sit := []byte(`{"type":"interview.sit"}`)
		r.Receive(ctx, "p2", sit)
		synctest.Wait()
		if diff := cmp.Diff(to(seating("p1", "p2"), "p1", "p2"), f.take(), sentCmp); diff != "" {
			t.Errorf("Receive(p2, interview.sit): sent messages diff (-want +got):\n%s", diff)
		}

		r.Receive(ctx, "p2", sit)
		synctest.Wait()
		if diff := cmp.Diff([]sentMessage(nil), f.take(), sentCmp); diff != "" {
			t.Errorf("Receive(p2, interview.sit) again: sent messages diff (-want +got):\n%s", diff)
		}

		r.Join(ctx, "p4", "m4", roleInterviewee)
		r.Receive(ctx, "p4", sit)
		synctest.Wait()
		interviewing := wantState(t, statePayload{
			Stage:                stageInterviewing,
			ServerTime:           at("00:00:00"),
			StageStartTime:       at("00:00:00"),
			StageEndTime:         at("00:06:00"),
			SeatedParticipantIDs: []string{"p1", "p2", "p4"},
		})
		if diff := cmp.Diff(append(to(seating("p1", "p2"), "p4"), to(interviewing, "p1", "p2", "p4")...), f.take(), sentCmp); diff != "" {
			t.Errorf("Receive(p4, interview.sit): sent messages diff (-want +got):\n%s", diff)
		}

		r.Leave(ctx, "p4")
		synctest.Wait()
		if diff := cmp.Diff([]sentMessage(nil), f.take(), sentCmp); diff != "" {
			t.Errorf("Leave(p4) after SEATING: sent messages diff (-want +got):\n%s", diff)
		}

		// An INTERVIEWING timer that fires while advanceStage waits in the
		// queue must not advance the stage again.
		release := make(chan struct{})
		r.post(func() { <-release })
		r.Receive(ctx, "p1", []byte(`{"type":"interview.advanceStage","payload":{"expectedStage":"INTERVIEWING","note":1}}`))
		time.Sleep(6 * time.Minute)
		close(release)
		synctest.Wait()
		finished := wantState(t, statePayload{
			Stage:                stageFinished,
			ServerTime:           at("00:06:00"),
			StageStartTime:       at("00:06:00"),
			SeatedParticipantIDs: []string{"p1", "p2", "p4"},
		})
		if diff := cmp.Diff(to(finished, "p1", "p2"), f.take(), sentCmp); diff != "" {
			t.Errorf("Receive(p1, interview.advanceStage INTERVIEWING): sent messages diff (-want +got):\n%s", diff)
		}

		time.Sleep(time.Hour)
		synctest.Wait()
		if diff := cmp.Diff([]sentMessage(nil), f.take(), sentCmp); diff != "" {
			t.Errorf("time.Sleep(1h) after FINISHED: sent messages diff (-want +got):\n%s", diff)
		}
	})
}

func TestAskQuestion(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		r, f := newTestRoom(0)
		r.Join(ctx, "p1", "m1", roleInterviewer)
		r.Join(ctx, "p2", "m2", roleInterviewee)
		r.Join(ctx, "p3", "m3", roleInterviewee)
		r.Receive(ctx, "p2", []byte(`{"type":"interview.sit"}`))
		r.Receive(ctx, "p3", []byte(`{"type":"interview.sit"}`))
		time.Sleep(time.Second)
		synctest.Wait()
		f.take()

		r.Receive(ctx, "p1", []byte(`{"type":"interview.askQuestion","payload":{"targetParticipantId":"p1","text":"q"}}`))
		synctest.Wait()
		if diff := cmp.Diff(to(wantError(t, reasonFailedPrecondition, causeInvalidTarget, ""), "p1"), f.take(), sentCmp); diff != "" {
			t.Errorf("Receive(p1, interview.askQuestion to p1): sent messages diff (-want +got):\n%s", diff)
		}

		r.Receive(ctx, "p1", []byte(`{"type":"interview.askQuestion","payload":{"targetParticipantId":"p2","text":"자기소개를 해 주세요"}}`))
		synctest.Wait()
		asked := wantState(t, statePayload{
			Stage:                stageInterviewing,
			ServerTime:           at("00:00:01"),
			StageStartTime:       at("00:00:00"),
			StageEndTime:         at("00:06:00"),
			SeatedParticipantIDs: []string{"p1", "p2", "p3"},
			CurrentQuestion: questionPayload{
				TargetParticipantID:      "p2",
				InterviewerParticipantID: "p1",
				Text:                     "자기소개를 해 주세요",
				AskTime:                  at("00:00:01"),
			},
		})
		if diff := cmp.Diff(to(asked, "p1", "p2", "p3"), f.take(), sentCmp); diff != "" {
			t.Errorf("Receive(p1, interview.askQuestion to p2): sent messages diff (-want +got):\n%s", diff)
		}

		r.Receive(ctx, "p1", []byte(`{"type":"interview.advanceStage","payload":{"expectedStage":"INTERVIEWING"}}`))
		synctest.Wait()
		finished := wantState(t, statePayload{
			Stage:                stageFinished,
			ServerTime:           at("00:00:01"),
			StageStartTime:       at("00:00:01"),
			SeatedParticipantIDs: []string{"p1", "p2", "p3"},
		})
		if diff := cmp.Diff(to(finished, "p1", "p2", "p3"), f.take(), sentCmp); diff != "" {
			t.Errorf("Receive(p1, interview.advanceStage INTERVIEWING) with a question: sent messages diff (-want +got):\n%s", diff)
		}
	})
}

func TestSaveQuestion(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		type result struct {
			id  string
			err error
		}
		results := make(chan result)
		var saved []Question
		f := &fakeSender{}
		r := NewRoom(f.send, Options{
			Schedule:             Schedule{StartTime: time.Now(), Duration: 360 * time.Second},
			ExpectedInterviewees: 1,
			SaveQuestion: func(_ context.Context, q Question) (string, error) {
				saved = append(saved, q)
				res := <-results
				return res.id, res.err
			},
		})
		defer r.Close()
		r.Join(ctx, "p1", "m1", roleInterviewer)
		r.Join(ctx, "p2", "m2", roleInterviewee)
		r.Receive(ctx, "p2", []byte(`{"type":"interview.sit"}`))
		synctest.Wait()
		f.take()

		ask := []byte(`{"type":"interview.askQuestion","payload":{"targetParticipantId":"p2","text":"q"}}`)
		start := func() {
			r.Receive(ctx, "p1", ask)
			synctest.Wait()
		}
		// finish returns every message sent since the last take, so a message
		// sent before SaveQuestion returned shows up too.
		finish := func(res result) []sentMessage {
			results <- res
			synctest.Wait()
			return f.take()
		}

		start()
		r.Receive(ctx, "p1", ask)
		synctest.Wait()
		if diff := cmp.Diff(to(wantError(t, reasonFailedPrecondition, causeQuestionPending, ""), "p1"), f.take(), sentCmp); diff != "" {
			t.Errorf("askQuestion while saving: sent messages diff (-want +got):\n%s", diff)
		}
		if diff := cmp.Diff(to(wantError(t, reasonInvalidMessage, causeInvalidFieldValue, "/payload/text"), "p1"), finish(result{err: fmt.Errorf("rejected: %w", ErrInvalidQuestion)}), sentCmp); diff != "" {
			t.Errorf("SaveQuestion returning ErrInvalidQuestion: sent messages diff (-want +got):\n%s", diff)
		}

		start()
		if diff := cmp.Diff(to(wantError(t, reasonUnavailable, causeCoreUnavailable, ""), "p1"), finish(result{err: errors.New("core down")}), sentCmp); diff != "" {
			t.Errorf("SaveQuestion returning another error: sent messages diff (-want +got):\n%s", diff)
		}

		start()
		asked := wantState(t, statePayload{
			Stage:                stageInterviewing,
			ServerTime:           at("00:00:00"),
			StageStartTime:       at("00:00:00"),
			StageEndTime:         at("00:06:00"),
			SeatedParticipantIDs: []string{"p1", "p2"},
			CurrentQuestion: questionPayload{
				QuestionID:               "q1",
				TargetParticipantID:      "p2",
				InterviewerParticipantID: "p1",
				Text:                     "q",
				AskTime:                  at("00:00:00"),
			},
		})
		if diff := cmp.Diff(to(asked, "p1", "p2"), finish(result{id: "q1"}), sentCmp); diff != "" {
			t.Errorf("SaveQuestion returning an ID: sent messages diff (-want +got):\n%s", diff)
		}
		want := Question{InterviewerMemberID: "m1", TargetMemberID: "m2", Text: "q", AskTime: time.Now()}
		if diff := cmp.Diff(want, saved[len(saved)-1]); diff != "" {
			t.Errorf("SaveQuestion argument diff (-want +got):\n%s", diff)
		}

		start()
		r.Receive(ctx, "p1", []byte(`{"type":"interview.advanceStage","payload":{"expectedStage":"INTERVIEWING"}}`))
		synctest.Wait()
		f.take()
		if diff := cmp.Diff(to(wantError(t, reasonFailedPrecondition, causeInvalidStage, ""), "p1"), finish(result{id: "q2"}), sentCmp); diff != "" {
			t.Errorf("SaveQuestion returning after FINISHED: sent messages diff (-want +got):\n%s", diff)
		}
	})
}

func TestCloseStopsTimer(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		r, f := newTestRoom(time.Minute)
		r.Join(ctx, "p1", "m1", roleInterviewer)
		synctest.Wait()
		f.take()

		r.Close()
		time.Sleep(time.Hour)
		synctest.Wait()
		if diff := cmp.Diff([]sentMessage(nil), f.take(), sentCmp); diff != "" {
			t.Errorf("Close() then time.Sleep(1h): sent messages diff (-want +got):\n%s", diff)
		}
	})
}

func TestManualStart(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		f := &fakeSender{}
		// The start time has passed, as when a demo room is used again.
		r := NewRoom(f.send, Options{
			Schedule: Schedule{
				StartTime: time.Now().Add(-time.Hour),
				Duration:  360 * time.Second,
			},
			ExpectedInterviewees: 2,
			ManualStart:          true,
		})

		r.Join(ctx, "p1", "m1", roleInterviewer)
		r.Join(ctx, "p2", "m2", roleInterviewee)
		synctest.Wait()
		waiting := wantState(t, statePayload{
			Stage:          stageWaiting,
			ServerTime:     at("00:00:00"),
			StageStartTime: at("00:00:00"),
		})
		if diff := cmp.Diff(append(to(waiting, "p1"), to(waiting, "p2")...), f.take(), sentCmp); diff != "" {
			t.Errorf("Join(p1), Join(p2): sent messages diff (-want +got):\n%s", diff)
		}

		time.Sleep(time.Hour)
		synctest.Wait()
		if diff := cmp.Diff([]sentMessage(nil), f.take(), sentCmp); diff != "" {
			t.Errorf("time.Sleep(1h) in WAITING: sent messages diff (-want +got):\n%s", diff)
		}

		r.Receive(ctx, "p1", []byte(`{"type":"interview.advanceStage","payload":{"expectedStage":"WAITING"}}`))
		synctest.Wait()
		seating := wantState(t, statePayload{
			Stage:                stageSeating,
			ServerTime:           at("01:00:00"),
			StageStartTime:       at("01:00:00"),
			StageEndTime:         at("01:01:00"),
			SeatedParticipantIDs: []string{"p1"},
		})
		if diff := cmp.Diff(to(seating, "p1", "p2"), f.take(), sentCmp); diff != "" {
			t.Errorf("advanceStage(WAITING): sent messages diff (-want +got):\n%s", diff)
		}

		// Only WAITING gains the manual start; SEATING still ends by itself.
		r.Receive(ctx, "p1", []byte(`{"type":"interview.advanceStage","payload":{"expectedStage":"SEATING"}}`))
		synctest.Wait()
		if diff := cmp.Diff(to(wantError(t, reasonFailedPrecondition, causeInvalidStage, ""), "p1"), f.take(), sentCmp); diff != "" {
			t.Errorf("advanceStage(SEATING): sent messages diff (-want +got):\n%s", diff)
		}

		// INTERVIEWING ends Duration after SEATING began.
		time.Sleep(time.Minute)
		synctest.Wait()
		interviewing := wantState(t, statePayload{
			Stage:                stageInterviewing,
			ServerTime:           at("01:01:00"),
			StageStartTime:       at("01:01:00"),
			StageEndTime:         at("01:06:00"),
			SeatedParticipantIDs: []string{"p1"},
			AutoSeated:           true,
		})
		if diff := cmp.Diff(to(interviewing, "p1", "p2"), f.take(), sentCmp); diff != "" {
			t.Errorf("time.Sleep(1m) in SEATING: sent messages diff (-want +got):\n%s", diff)
		}
	})
}

func TestOnDemandStart(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		f := &fakeSender{}
		r := NewRoom(f.send, Options{
			Schedule: Schedule{WaitingRoomOpenTime: time.Now(), Duration: 30 * time.Minute},
			// The room counts who is there instead.
			ExpectedInterviewees: 5,
			OnDemand:             true,
		})

		r.Join(ctx, "p1", "m1", roleInterviewer)
		r.Join(ctx, "p2", "m2", roleInterviewee)
		synctest.Wait()
		waiting := wantState(t, statePayload{
			Stage:          stageWaiting,
			ServerTime:     at("00:00:00"),
			StageStartTime: at("00:00:00"),
		})
		if diff := cmp.Diff(append(to(waiting, "p1"), to(waiting, "p2")...), f.take(), sentCmp); diff != "" {
			t.Errorf("Join(p1), Join(p2): sent messages diff (-want +got):\n%s", diff)
		}

		// Neither the no-show deadline nor an interviewer ends WAITING.
		time.Sleep(time.Hour)
		r.Receive(ctx, "p1", []byte(`{"type":"interview.advanceStage","payload":{"expectedStage":"WAITING"}}`))
		synctest.Wait()
		if diff := cmp.Diff(to(wantError(t, reasonFailedPrecondition, causeInvalidStage, ""), "p1"), f.take(), sentCmp); diff != "" {
			t.Errorf("advanceStage(WAITING): sent messages diff (-want +got):\n%s", diff)
		}

		// The room learns of the start two seconds late.
		r.Start(ctx, time.Now().Add(-2*time.Second))
		synctest.Wait()
		seating := wantState(t, statePayload{
			Stage:                stageSeating,
			ServerTime:           at("01:00:00"),
			StageStartTime:       at("01:00:00"),
			StageEndTime:         at("01:01:00"),
			SeatedParticipantIDs: []string{"p1"},
		})
		if diff := cmp.Diff(to(seating, "p1", "p2"), f.take(), sentCmp); diff != "" {
			t.Errorf("Start(): sent messages diff (-want +got):\n%s", diff)
		}

		// p2 is the only interviewee there, so its sitting ends SEATING.
		r.Receive(ctx, "p2", []byte(`{"type":"interview.sit"}`))
		synctest.Wait()
		interviewing := wantState(t, statePayload{
			Stage:                stageInterviewing,
			ServerTime:           at("01:00:00"),
			StageStartTime:       at("01:00:00"),
			StageEndTime:         at("01:29:58"),
			SeatedParticipantIDs: []string{"p1", "p2"},
		})
		if diff := cmp.Diff(to(interviewing, "p1", "p2"), f.take(), sentCmp); diff != "" {
			t.Errorf("sit(p2): sent messages diff (-want +got):\n%s", diff)
		}
		r.Close()
	})
}

func TestOnDemandJoinAfterStart(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		f := &fakeSender{}
		// Core's clock is a second ahead.
		r := NewRoom(f.send, Options{
			Schedule: Schedule{StartTime: time.Now().Add(time.Second), Duration: 30 * time.Minute},
			OnDemand: true,
		})
		r.Join(ctx, "p1", "m1", roleInterviewer)
		synctest.Wait()
		seating := wantState(t, statePayload{
			Stage:                stageSeating,
			ServerTime:           at("00:00:00"),
			StageStartTime:       at("00:00:00"),
			StageEndTime:         at("00:01:00"),
			SeatedParticipantIDs: []string{"p1"},
		})
		if diff := cmp.Diff(to(seating, "p1"), f.take(), sentCmp); diff != "" {
			t.Errorf("Join(p1): sent messages diff (-want +got):\n%s", diff)
		}
		r.Close()
	})
}

func TestNoShowCancelInsufficientParticipants(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		f := &fakeSender{}
		type cancelCall struct {
			Reason CancelReason
			At     time.Time
		}
		var (
			stages      []string
			cancelCalls []cancelCall
		)
		open := time.Now()
		r := NewRoom(f.send, Options{
			Schedule: Schedule{
				WaitingRoomOpenTime: open,
				StartTime:           open.Add(20 * time.Minute),
				Duration:            30 * time.Minute,
			},
			ExpectedInterviewees: 2,
			OnStageChange: func(_ context.Context, stage string) {
				stages = append(stages, stage)
			},
			OnCancel: func(_ context.Context, reason CancelReason, cancelTime time.Time) {
				cancelCalls = append(cancelCalls, cancelCall{Reason: reason, At: cancelTime})
			},
		})
		defer r.Close()

		// Only who attended counts: 1:1 is below the minimum of 3 participants,
		// although p3 is in the room.
		r.Join(ctx, "p1", "m1", roleInterviewer)
		r.Attend("p1", roleInterviewer)
		r.Join(ctx, "p2", "m2", roleInterviewee)
		r.Attend("p2", roleInterviewee)
		r.Join(ctx, "p3", "m3", roleInterviewer)
		synctest.Wait()
		f.take()

		time.Sleep(noShowDeadline)
		synctest.Wait()

		canceled := wantState(t, statePayload{
			Stage:          stageCanceled,
			ServerTime:     at("00:10:00"),
			StageStartTime: at("00:10:00"),
			CancelReason:   CancelReasonInsufficientParticipants,
		})
		if diff := cmp.Diff(to(canceled, "p1", "p2", "p3"), f.take(), sentCmp); diff != "" {
			t.Errorf("no-show deadline with 1:1: sent messages diff (-want +got):\n%s", diff)
		}
		if diff := cmp.Diff([]string{stageWaiting, stageCanceled}, stages); diff != "" {
			t.Errorf("OnStageChange stages diff (-want +got):\n%s", diff)
		}
		wantCancels := []cancelCall{{Reason: CancelReasonInsufficientParticipants, At: open.Add(noShowDeadline)}}
		if diff := cmp.Diff(wantCancels, cancelCalls); diff != "" {
			t.Errorf("OnCancel calls diff (-want +got):\n%s", diff)
		}

		// Client actions in CANCELED return invalid-stage.
		r.Receive(ctx, "p2", []byte(`{"type":"interview.sit"}`))
		r.Receive(ctx, "p1", []byte(`{"type":"interview.advanceStage","payload":{"expectedStage":"CANCELED"}}`))
		r.Receive(ctx, "p1", []byte(`{"type":"interview.askQuestion","payload":{"targetParticipantId":"p2","text":"q"}}`))
		synctest.Wait()
		invStage := wantError(t, reasonFailedPrecondition, causeInvalidStage, "")
		wantErrs := []sentMessage{
			{participantID: "p2", raw: invStage},
			{participantID: "p1", raw: invStage},
			{participantID: "p1", raw: invStage},
		}
		if diff := cmp.Diff(wantErrs, f.take(), sentCmp); diff != "" {
			t.Errorf("actions in CANCELED: sent messages diff (-want +got):\n%s", diff)
		}

		// Original StartTime timer was canceled; no further transitions occur.
		time.Sleep(20 * time.Minute)
		synctest.Wait()
		if diff := cmp.Diff([]sentMessage(nil), f.take(), sentCmp); diff != "" {
			t.Errorf("time.Sleep(20m) after CANCELED: sent messages diff (-want +got):\n%s", diff)
		}
	})
}

func TestNoShowCheckWaitsForAttendance(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		f := &fakeSender{}
		var canceled bool
		open := time.Now()
		r := NewRoom(f.send, Options{
			Schedule: Schedule{
				WaitingRoomOpenTime: open,
				StartTime:           open.Add(20 * time.Minute),
				Duration:            30 * time.Minute,
			},
			ExpectedInterviewees: 1,
			OnCancel: func(context.Context, CancelReason, time.Time) {
				canceled = true
			},
		})
		defer r.Close()

		r.Join(ctx, "p1", "m1", roleInterviewer)
		r.Attend("p1", roleInterviewer)
		r.Join(ctx, "p2", "m2", roleInterviewee)
		r.Attend("p2", roleInterviewee)
		r.HoldNoShowCheck()
		r.HoldNoShowCheck()
		time.Sleep(noShowDeadline)
		synctest.Wait()
		if canceled {
			t.Fatal("OnCancel called while an attendance is being recorded")
		}

		r.ReleaseNoShowCheck(ctx)
		synctest.Wait()
		if canceled {
			t.Fatal("OnCancel called while one attendance is still being recorded")
		}

		r.Join(ctx, "p3", "m3", roleInterviewer)
		r.Attend("p3", roleInterviewer)
		r.ReleaseNoShowCheck(ctx)
		synctest.Wait()
		if canceled {
			t.Error("OnCancel called with 2:1 attended participants, want no cancel")
		}
	})
}

func TestNoShowSufficientParticipantsAndAttendedSeating(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		f := &fakeSender{}
		var canceled bool
		open := time.Now()
		r := NewRoom(f.send, Options{
			Schedule: Schedule{
				WaitingRoomOpenTime: open,
				StartTime:           open.Add(20 * time.Minute),
				Duration:            30 * time.Minute,
			},
			ExpectedInterviewees: 2,
			OnCancel: func(_ context.Context, _ CancelReason, _ time.Time) {
				canceled = true
			},
		})
		defer r.Close()

		// 2 interviewers + 1 interviewee attend; one interviewer leaves during WAITING
		// but still counts as attended (INT-01).
		r.Join(ctx, "p1", "m1", roleInterviewer)
		r.Attend("p1", roleInterviewer)
		r.Join(ctx, "p2", "m2", roleInterviewer)
		r.Attend("p2", roleInterviewer)
		r.Join(ctx, "p3", "m3", roleInterviewee)
		r.Attend("p3", roleInterviewee)
		r.Leave(ctx, "p2")
		synctest.Wait()
		f.take()

		// At no-show deadline (00:10:00), 2:1 passes and expected interviewees updates to 1.
		time.Sleep(noShowDeadline)
		synctest.Wait()
		if canceled {
			t.Fatal("OnCancel called with 2:1 attended participants, want no cancel")
		}
		if diff := cmp.Diff([]sentMessage(nil), f.take(), sentCmp); diff != "" {
			t.Errorf("no-show deadline with 2:1: sent messages diff (-want +got):\n%s", diff)
		}

		// Reach SEATING at 00:20:00.
		time.Sleep(10 * time.Minute)
		synctest.Wait()
		f.take()

		// Only the 1 attended interviewee sits -> immediately enters INTERVIEWING.
		r.Receive(ctx, "p3", []byte(`{"type":"interview.sit"}`))
		synctest.Wait()
		interviewing := wantState(t, statePayload{
			Stage:                stageInterviewing,
			ServerTime:           at("00:20:00"),
			StageStartTime:       at("00:20:00"),
			StageEndTime:         at("00:50:00"),
			SeatedParticipantIDs: []string{"p1", "p3"},
			AutoSeated:           false,
		})
		if diff := cmp.Diff(to(interviewing, "p1", "p3"), f.take(), sentCmp); diff != "" {
			t.Errorf("sit by sole attended interviewee: sent messages diff (-want +got):\n%s", diff)
		}
	})
}

func TestNoShowSkippedWhenShortWaiting(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		f := &fakeSender{}
		var canceled bool
		open := time.Now()
		r := NewRoom(f.send, Options{
			Schedule: Schedule{
				WaitingRoomOpenTime: open,
				StartTime:           open.Add(30 * time.Second),
				Duration:            16 * time.Minute,
			},
			ExpectedInterviewees: 2,
			OnCancel: func(_ context.Context, _ CancelReason, _ time.Time) {
				canceled = true
			},
		})
		defer r.Close()

		r.Join(ctx, "p1", "m1", roleInterviewer)
		synctest.Wait()
		f.take()

		time.Sleep(30 * time.Second)
		synctest.Wait()
		if canceled {
			t.Fatal("OnCancel called for short waiting window, want skipped")
		}
		seating := wantState(t, statePayload{
			Stage:                stageSeating,
			ServerTime:           at("00:00:30"),
			StageStartTime:       at("00:00:30"),
			StageEndTime:         at("00:01:30"),
			SeatedParticipantIDs: []string{"p1"},
		})
		if diff := cmp.Diff(to(seating, "p1"), f.take(), sentCmp); diff != "" {
			t.Errorf("short waiting transition to SEATING: sent messages diff (-want +got):\n%s", diff)
		}
	})
}

func TestOnFinish(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		f := &fakeSender{}
		var got []time.Time
		start := time.Now()
		r := NewRoom(f.send, Options{
			Schedule: Schedule{
				StartTime: start,
				Duration:  360 * time.Second,
			},
			ExpectedInterviewees: 1,
			OnFinish: func(_ context.Context, finishTime time.Time) {
				got = append(got, finishTime)
			},
		})
		defer r.Close()

		r.Join(ctx, "p1", "m1", roleInterviewer)
		r.Join(ctx, "p2", "m2", roleInterviewee)
		r.Receive(ctx, "p2", []byte(`{"type":"interview.sit"}`))
		time.Sleep(30 * time.Second)
		r.Receive(ctx, "p1", []byte(`{"type":"interview.advanceStage","payload":{"expectedStage":"INTERVIEWING"}}`))
		synctest.Wait()

		want := []time.Time{start.Add(30 * time.Second)}
		if diff := cmp.Diff(want, got); diff != "" {
			t.Errorf("OnFinish calls diff (-want +got):\n%s", diff)
		}
	})
}

func TestDropout(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		f := &fakeSender{}
		type cancelCall struct {
			Reason CancelReason
			At     time.Time
		}
		var (
			stages      []string
			cancelCalls []cancelCall
		)
		start := time.Now()
		r := NewRoom(f.send, Options{
			Schedule: Schedule{
				StartTime: start,
				Duration:  10 * time.Minute,
			},
			ExpectedInterviewees: 2,
			OnStageChange: func(_ context.Context, stage string) {
				stages = append(stages, stage)
			},
			OnCancel: func(_ context.Context, reason CancelReason, cancelTime time.Time) {
				cancelCalls = append(cancelCalls, cancelCall{Reason: reason, At: cancelTime})
			},
		})
		defer r.Close()

		// 2 interviewers + 2 interviewees in SEATING.
		r.Join(ctx, "p1", "m1", roleInterviewer)
		r.Attend("p1", roleInterviewer)
		r.Join(ctx, "p2", "m2", roleInterviewer)
		r.Attend("p2", roleInterviewer)
		r.Join(ctx, "p3", "m3", roleInterviewee)
		r.Attend("p3", roleInterviewee)
		r.Join(ctx, "p4", "m4", roleInterviewee)
		r.Attend("p4", roleInterviewee)
		synctest.Wait()
		f.take()

		// Dropping one seated interviewer during SEATING updates seatedParticipantIds
		// without canceling because p2 remains.
		r.Dropout(ctx, "p1")
		synctest.Wait()
		seating := wantState(t, statePayload{
			Stage:                stageSeating,
			ServerTime:           at("00:00:00"),
			StageStartTime:       at("00:00:00"),
			StageEndTime:         at("00:01:00"),
			SeatedParticipantIDs: []string{"p2"},
		})
		if diff := cmp.Diff(to(seating, "p2", "p3", "p4"), f.take(), sentCmp); diff != "" {
			t.Errorf("Dropout(p1) in SEATING: sent messages diff (-want +got):\n%s", diff)
		}

		// Both interviewees sit -> enter INTERVIEWING.
		r.Receive(ctx, "p3", []byte(`{"type":"interview.sit"}`))
		r.Receive(ctx, "p4", []byte(`{"type":"interview.sit"}`))
		synctest.Wait()
		f.take()

		// One interviewee drops out during INTERVIEWING: 1:1 remains -> no cancel,
		// and seatedParticipantIds is immutable after SEATING (no broadcast).
		time.Sleep(time.Minute)
		r.Dropout(ctx, "p3")
		synctest.Wait()
		if diff := cmp.Diff([]sentMessage(nil), f.take(), sentCmp); diff != "" {
			t.Errorf("Dropout(p3) with p4 remaining: sent messages diff (-want +got):\n%s", diff)
		}

		// Last interviewee drops out -> interviewee count is 0 -> CANCELED (ROLE_EMPTY).
		time.Sleep(time.Minute)
		r.Dropout(ctx, "p4")
		synctest.Wait()
		canceled := wantState(t, statePayload{
			Stage:                stageCanceled,
			ServerTime:           at("00:02:00"),
			StageStartTime:       at("00:02:00"),
			SeatedParticipantIDs: []string{"p2", "p3", "p4"},
			CancelReason:         CancelReasonRoleEmpty,
		})
		if diff := cmp.Diff(to(canceled, "p2"), f.take(), sentCmp); diff != "" {
			t.Errorf("Dropout(p4) emptying interviewees: sent messages diff (-want +got):\n%s", diff)
		}
		if diff := cmp.Diff([]string{stageSeating, stageInterviewing, stageCanceled}, stages); diff != "" {
			t.Errorf("OnStageChange stages diff (-want +got):\n%s", diff)
		}
		wantCancels := []cancelCall{{Reason: CancelReasonRoleEmpty, At: start.Add(2 * time.Minute)}}
		if diff := cmp.Diff(wantCancels, cancelCalls); diff != "" {
			t.Errorf("OnCancel calls diff (-want +got):\n%s", diff)
		}
	})
}

func TestDropoutManualStartDoesNotCancel(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		f := &fakeSender{}
		var canceled bool
		r := NewRoom(f.send, Options{
			Schedule: Schedule{
				StartTime: time.Now(),
				Duration:  10 * time.Minute,
			},
			ExpectedInterviewees: 1,
			ManualStart:          true,
			OnCancel: func(_ context.Context, _ CancelReason, _ time.Time) {
				canceled = true
			},
		})
		defer r.Close()

		r.Join(ctx, "p1", "m1", roleInterviewer)
		r.Join(ctx, "p2", "m2", roleInterviewee)
		r.Receive(ctx, "p1", []byte(`{"type":"interview.advanceStage","payload":{"expectedStage":"WAITING"}}`))
		r.Receive(ctx, "p2", []byte(`{"type":"interview.sit"}`))
		synctest.Wait()
		f.take()

		r.Dropout(ctx, "p2")
		synctest.Wait()
		if canceled {
			t.Fatal("OnCancel called in ManualStart room, want no cancel")
		}
		if diff := cmp.Diff([]sentMessage(nil), f.take(), sentCmp); diff != "" {
			t.Errorf("Dropout(p2) in ManualStart room: sent messages diff (-want +got):\n%s", diff)
		}
	})
}

func TestEarlyFinishAfter(t *testing.T) {
	finish := []byte(`{"type":"interview.advanceStage","payload":{"expectedStage":"INTERVIEWING"}}`)
	for _, onDemand := range []bool{false, true} {
		t.Run(fmt.Sprintf("onDemand=%t", onDemand), func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				ctx := t.Context()
				f := &fakeSender{}
				schedule := Schedule{Duration: 30 * time.Minute}
				if !onDemand {
					schedule.StartTime = time.Now()
				}
				r := NewRoom(f.send, Options{
					Schedule:             schedule,
					ExpectedInterviewees: 1,
					OnDemand:             onDemand,
					EarlyFinishAfter:     15 * time.Minute,
				})
				defer r.Close()
				r.Join(ctx, "p1", "m1", roleInterviewer)
				r.Join(ctx, "p2", "m2", roleInterviewer)
				r.Join(ctx, "p3", "m3", roleInterviewee)
				if onDemand {
					r.Start(ctx, time.Now())
				}
				// The limit counts from the start of SEATING, not of INTERVIEWING.
				time.Sleep(30 * time.Second)
				r.Receive(ctx, "p3", []byte(`{"type":"interview.sit"}`))
				synctest.Wait()
				f.take()

				tooEarly := to(wantError(t, reasonFailedPrecondition, causeTooEarlyToFinish, ""), "p1")
				notAllowed := to(wantError(t, reasonPermissionDenied, causeRoleNotAllowed, ""), "p3")
				// 12:00, then 14:59 after the start.
				for _, sleep := range []time.Duration{11*time.Minute + 30*time.Second, 2*time.Minute + 59*time.Second} {
					time.Sleep(sleep)
					r.Receive(ctx, "p1", finish)
					r.Receive(ctx, "p3", finish)
					synctest.Wait()
					if diff := cmp.Diff(append(slices.Clone(tooEarly), notAllowed...), f.take(), sentCmp); diff != "" {
						t.Errorf("advanceStage(INTERVIEWING) before 15m: sent messages diff (-want +got):\n%s", diff)
					}
				}

				time.Sleep(time.Second)
				r.Receive(ctx, "p3", finish)
				synctest.Wait()
				if diff := cmp.Diff(notAllowed, f.take(), sentCmp); diff != "" {
					t.Errorf("interviewee advanceStage(INTERVIEWING) at 15m: sent messages diff (-want +got):\n%s", diff)
				}

				r.Receive(ctx, "p1", finish)
				r.Receive(ctx, "p2", finish)
				synctest.Wait()
				finished := wantState(t, statePayload{
					Stage:                stageFinished,
					ServerTime:           at("00:15:00"),
					StageStartTime:       at("00:15:00"),
					SeatedParticipantIDs: []string{"p1", "p2", "p3"},
				})
				want := append(to(finished, "p1", "p2", "p3"), to(wantError(t, reasonFailedPrecondition, causeStageMismatch, ""), "p2")...)
				if diff := cmp.Diff(want, f.take(), sentCmp); diff != "" {
					t.Errorf("two advanceStage(INTERVIEWING) at 15m: sent messages diff (-want +got):\n%s", diff)
				}
			})
		})
	}
}
