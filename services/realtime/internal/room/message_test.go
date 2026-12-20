package room

import (
	"log/slog"
	"testing"

	"github.com/google/go-cmp/cmp"
)

func TestParseContractsAndErrors(t *testing.T) {
	tests := []struct {
		name  string
		input string
		cause string
		field string
	}{
		{
			name:  "invalid_utf8",
			input: "{\"type\":\"room.join\",\"payload\":{\"interviewId\":\"\xff\"}}",
			cause: causeInvalidJSON,
		},
		{
			name:  "duplicate_field",
			input: `{"type":"room.join","type":"room.leave"}`,
			cause: causeDuplicateField,
		},
		{
			name:  "payload_not_object",
			input: `{"type":"room.join","payload":[]}`,
			cause: causePayloadNotObject,
			field: "/payload",
		},
		{
			name:  "unknown_type",
			input: `{"type":"room.unknown"}`,
			cause: causeUnknownType,
			field: "/type",
		},
		{
			name:  "wrong_field_type",
			input: `{"type":"room.join","payload":{"interviewId":123}}`,
			cause: causeWrongFieldType,
			field: "/payload/interviewId",
		},
		{
			name:  "case_sensitive_field",
			input: `{"type":"room.join","payload":{"InterviewId":"i1"}}`,
			cause: causeMissingField,
			field: "/payload/interviewId",
		},
		{
			name:  "null_payload_on_join",
			input: `{"type":"room.join","payload":null}`,
			cause: causeMissingField,
			field: "/payload/interviewId",
		},
		{
			name:  "leave_before_join",
			input: `{"type":"room.leave"}`,
			cause: causeNotJoined,
		},
	}

	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			h := newHub(&fakeStore{members: defaultMembers(), schedule: defaultSchedule()}, slog.New(slog.DiscardHandler))
			c := &fakeConn{}
			s := h.newSession("m1", c)
			s.handleMessage(t.Context(), []byte(tc.input))

			want := []string{wantError(tc.cause, tc.field)}
			if diff := cmp.Diff(want, c.messages()); diff != "" {
				t.Errorf("handleMessage(%s) diff (-want +got):\n%s", tc.input, diff)
			}
		})
	}
}
