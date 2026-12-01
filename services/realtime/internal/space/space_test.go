package space

import (
	"context"
	"encoding/json/v2"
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

func TestParseErrorsAndContracts(t *testing.T) {
	tests := []struct {
		name  string
		input string
		cause string
		field string
	}{
		{
			name:  "invalid_json",
			input: `{`,
			cause: causeInvalidJSON,
		},
		{
			name:  "invalid_utf8",
			input: "{\"type\":\"space.move\",\"payload\":{\"x\":0,\"z\":0,\"yawRad\":0,\"pose\":\"\xff\"}}",
			cause: causeInvalidJSON,
		},
		{
			name:  "duplicate_field",
			input: `{"type":"space.move","type":"space.move"}`,
			cause: causeDuplicateField,
		},
		{
			name:  "payload_not_object",
			input: `{"type":"space.move","payload":[]}`,
			cause: causePayloadNotObject,
			field: "/payload",
		},
		{
			name:  "unknown_type",
			input: `{"type":"space.moved","payload":{}}`,
			cause: causeUnknownType,
			field: "/type",
		},
		{
			name:  "wrong_field_type",
			input: `{"type":"space.move","payload":{"x":"bad","z":0,"yawRad":0,"pose":"STAND"}}`,
			cause: causeWrongFieldType,
			field: "/payload/x",
		},
		{
			name:  "null_payload_missing_x",
			input: `{"type":"space.move","payload":null}`,
			cause: causeMissingField,
			field: "/payload/x",
		},
		{
			name:  "case_sensitive_missing_z",
			input: `{"type":"space.move","payload":{"x":0,"Z":0,"yawRad":0,"pose":"STAND"}}`,
			cause: causeMissingField,
			field: "/payload/z",
		},
		{
			name:  "missing_yaw_rad",
			input: `{"type":"space.move","payload":{"x":0,"z":0,"pose":"STAND"}}`,
			cause: causeMissingField,
			field: "/payload/yawRad",
		},
		{
			name:  "empty_pose",
			input: `{"type":"space.move","payload":{"x":0,"z":0,"yawRad":0,"pose":""}}`,
			cause: causeMissingField,
			field: "/payload/pose",
		},
		{
			name:  "x_out_of_range",
			input: `{"type":"space.move","payload":{"x":100.1,"z":0,"yawRad":0,"pose":"STAND"}}`,
			cause: causeInvalidFieldValue,
			field: "/payload/x",
		},
		{
			name:  "z_out_of_range",
			input: `{"type":"space.move","payload":{"x":0,"z":-100.1,"yawRad":0,"pose":"STAND"}}`,
			cause: causeInvalidFieldValue,
			field: "/payload/z",
		},
		{
			name:  "yaw_rad_out_of_range",
			input: `{"type":"space.move","payload":{"x":0,"z":0,"yawRad":6.5,"pose":"STAND"}}`,
			cause: causeInvalidFieldValue,
			field: "/payload/yawRad",
		},
		{
			name:  "invalid_pose",
			input: `{"type":"space.move","payload":{"x":0,"z":0,"yawRad":0,"pose":"CROUCH"}}`,
			cause: causeInvalidFieldValue,
			field: "/payload/pose",
		},
	}

	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			ctx := t.Context()
			sender := &fakeSender{}
			r := NewRoom(sender.send, nil)
			r.Join(ctx, "p1")
			sender.take()

			r.Receive(ctx, "p1", []byte(tc.input))

			got := sender.take()
			if len(got) != 1 {
				t.Fatalf("r.Receive(%q) sent %d messages, want 1", tc.input, len(got))
			}
			if got[0].participantID != "p1" {
				t.Errorf("r.Receive(%q) recipient = %q, want %q", tc.input, got[0].participantID, "p1")
			}
			var env struct {
				Type    string       `json:"type"`
				Payload errorPayload `json:"payload"`
			}
			if err := json.Unmarshal([]byte(got[0].raw), &env); err != nil {
				t.Fatalf("json.Unmarshal(r.Receive(%q)) failed: %v", tc.input, err)
			}
			want := errorPayload{
				Reason:   errorReasonInvalidMessage,
				Message:  errorProblems[tc.cause] + "; fix the message and send it again",
				Metadata: map[string]string{"cause": tc.cause, "field": tc.field},
			}
			if env.Type != typeError {
				t.Errorf("r.Receive(%q) message type = %q, want %q", tc.input, env.Type, typeError)
			}
			if diff := cmp.Diff(want, env.Payload); diff != "" {
				t.Errorf("r.Receive(%q) space.error payload mismatch (-want +got):\n%s", tc.input, diff)
			}
		})
	}
}

func decodeStateMessage(t *testing.T, msg sentMessage) (string, statePayload) {
	t.Helper()
	var env struct {
		Type    string       `json:"type"`
		Payload statePayload `json:"payload"`
	}
	if err := json.Unmarshal([]byte(msg.raw), &env); err != nil {
		t.Fatalf("json.Unmarshal(%q) failed: %v", msg.raw, err)
	}
	return env.Type, env.Payload
}

func decodeMovedMessage(t *testing.T, msg sentMessage) (string, avatarState) {
	t.Helper()
	var env struct {
		Type    string      `json:"type"`
		Payload avatarState `json:"payload"`
	}
	if err := json.Unmarshal([]byte(msg.raw), &env); err != nil {
		t.Fatalf("json.Unmarshal(%q) failed: %v", msg.raw, err)
	}
	return env.Type, env.Payload
}

func TestMoveBroadcastSnapshotAndLeave(t *testing.T) {
	ctx := t.Context()
	sender := &fakeSender{}
	r := NewRoom(sender.send, nil)

	// Unjoined participant message is ignored.
	r.Receive(ctx, "p1", []byte(`{"type":"space.move","payload":{"x":1,"z":2,"yawRad":0.5,"pose":"STAND"}}`))
	if got := sender.take(); len(got) != 0 {
		t.Fatalf("unjoined r.Receive() sent %d messages, want 0", len(got))
	}

	// Empty room join receives empty avatars snapshot.
	r.Join(ctx, "p2")
	got := sender.take()
	if len(got) != 1 || got[0].participantID != "p2" {
		t.Fatalf("r.Join(p2) sent %+v, want 1 message to p2", got)
	}
	gotType, gotState := decodeStateMessage(t, got[0])
	if gotType != typeState {
		t.Errorf("r.Join(p2) type = %q, want %q", gotType, typeState)
	}
	if diff := cmp.Diff(statePayload{Avatars: []avatarState{}}, gotState); diff != "" {
		t.Fatalf("r.Join(p2) empty snapshot mismatch (-want +got):\n%s", diff)
	}

	// Move while alone stores state without broadcasting; unknown fields are ignored.
	r.Receive(ctx, "p2", []byte(`{"type":"space.move","payload":{"x":0,"z":0,"yawRad":0,"pose":"STAND","extra":true}}`))
	if got := sender.take(); len(got) != 0 {
		t.Fatalf("solo r.Receive(p2) sent %d messages, want 0", len(got))
	}

	// Second participant joins and receives p2's snapshot.
	r.Join(ctx, "p1")
	got = sender.take()
	if len(got) != 1 || got[0].participantID != "p1" {
		t.Fatalf("r.Join(p1) sent %+v, want 1 message to p1", got)
	}
	gotType, gotState = decodeStateMessage(t, got[0])
	if gotType != typeState {
		t.Errorf("r.Join(p1) type = %q, want %q", gotType, typeState)
	}
	wantP2 := avatarState{ParticipantID: "p2", X: 0, Z: 0, YawRad: 0, Pose: poseStand}
	if diff := cmp.Diff(statePayload{Avatars: []avatarState{wantP2}}, gotState); diff != "" {
		t.Fatalf("r.Join(p1) snapshot mismatch (-want +got):\n%s", diff)
	}

	// p1 moves (SIT) -> broadcast only to p2.
	r.Receive(ctx, "p1", []byte(`{"type":"space.move","payload":{"x":1.5,"z":-2.5,"yawRad":3.14,"pose":"SIT"}}`))
	got = sender.take()
	if len(got) != 1 || got[0].participantID != "p2" {
		t.Fatalf("r.Receive(p1) sent %+v, want 1 message to p2", got)
	}
	gotType, gotMoved := decodeMovedMessage(t, got[0])
	if gotType != typeMoved {
		t.Errorf("r.Receive(p1) type = %q, want %q", gotType, typeMoved)
	}
	wantP1 := avatarState{ParticipantID: "p1", X: 1.5, Z: -2.5, YawRad: 3.14, Pose: poseSit}
	if diff := cmp.Diff(wantP1, gotMoved); diff != "" {
		t.Fatalf("r.Receive(p1) space.moved mismatch (-want +got):\n%s", diff)
	}

	// Reconnect (Join called again for p2) receives sorted snapshot including self.
	r.Join(ctx, "p2")
	got = sender.take()
	if len(got) != 1 || got[0].participantID != "p2" {
		t.Fatalf("reconnect r.Join(p2) sent %+v, want 1 message to p2", got)
	}
	gotType, gotState = decodeStateMessage(t, got[0])
	if gotType != typeState {
		t.Errorf("reconnect r.Join(p2) type = %q, want %q", gotType, typeState)
	}
	if diff := cmp.Diff(statePayload{Avatars: []avatarState{wantP1, wantP2}}, gotState); diff != "" {
		t.Fatalf("reconnect r.Join(p2) snapshot mismatch (-want +got):\n%s", diff)
	}

	// Leave removes p1 from snapshot for subsequent joins.
	r.Leave(ctx, "p1")
	r.Join(ctx, "p3")
	got = sender.take()
	if len(got) != 1 || got[0].participantID != "p3" {
		t.Fatalf("post-Leave r.Join(p3) sent %+v, want 1 message to p3", got)
	}
	gotType, gotState = decodeStateMessage(t, got[0])
	if gotType != typeState {
		t.Errorf("post-Leave r.Join(p3) type = %q, want %q", gotType, typeState)
	}
	if diff := cmp.Diff(statePayload{Avatars: []avatarState{wantP2}}, gotState); diff != "" {
		t.Errorf("post-Leave r.Join(p3) snapshot mismatch (-want +got):\n%s", diff)
	}
}

func TestRateLimitTokenBucket(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		sender := &fakeSender{}
		r := NewRoom(sender.send, nil)
		r.Join(ctx, "p1")
		r.Join(ctx, "p2")
		sender.take()

		standMsg := []byte(`{"type":"space.move","payload":{"x":1,"z":1,"yawRad":0,"pose":"STAND"}}`)
		sitMsg := []byte(`{"type":"space.move","payload":{"x":2,"z":2,"yawRad":1,"pose":"SIT"}}`)

		// Initial burst of 5 passes immediately.
		for range moveRateBurst {
			r.Receive(ctx, "p1", standMsg)
		}
		if got := sender.take(); len(got) != moveRateBurst {
			t.Fatalf("burst r.Receive() delivered %d messages, want %d", len(got), moveRateBurst)
		}

		// Exhausted bucket drops subsequent move even when pose changes.
		r.Receive(ctx, "p1", sitMsg)
		if got := sender.take(); len(got) != 0 {
			t.Fatalf("rate-limited r.Receive() delivered %d messages, want 0", len(got))
		}

		// After 50ms (1/20s), one token refills and the move passes.
		time.Sleep(50 * time.Millisecond)
		r.Receive(ctx, "p1", sitMsg)
		got := sender.take()
		if len(got) != 1 || got[0].participantID != "p2" {
			t.Fatalf("post-refill r.Receive(p1) sent %+v, want 1 message to p2", got)
		}
		gotType, gotMoved := decodeMovedMessage(t, got[0])
		if gotType != typeMoved {
			t.Errorf("post-refill r.Receive(p1) type = %q, want %q", gotType, typeMoved)
		}
		want := avatarState{ParticipantID: "p1", X: 2, Z: 2, YawRad: 1, Pose: poseSit}
		if diff := cmp.Diff(want, gotMoved); diff != "" {
			t.Errorf("post-refill r.Receive(p1) space.moved mismatch (-want +got):\n%s", diff)
		}
	})
}
