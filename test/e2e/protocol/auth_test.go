//go:build e2e

package protocol_test

import (
	"fmt"
	"net/http"
	"net/url"
	"strings"
	"testing"
	"time"

	"github.com/coder/websocket"
)

func TestAuthAndTicketToRealtime(t *testing.T) {
	requireSignup(t)
	ctx := t.Context()
	coreURL := strings.TrimRight(envOrDefault("E2E_CORE_URL", "http://localhost:8080"), "/")
	realtimeURL := strings.TrimRight(envOrDefault("E2E_REALTIME_URL", "ws://localhost:8081"), "/")

	// Wait until realtime finishes loading core's JWKS and serves /ws, so the
	// ticket issued below does not predate realtime's verifier start time.
	waitRealtimeReady(ctx, t, realtimeURL)

	accessToken := signupMember(ctx, t, coreURL, fmt.Sprintf("e2e-%d@example.com", time.Now().UnixNano()))

	var issued struct {
		Ticket string `json:"ticket"`
	}
	doJSON(ctx, t, http.MethodPost, coreURL+"/api/v1/auth/ws-ticket", accessToken, nil, &issued)
	if issued.Ticket == "" {
		t.Fatal("ws-ticket returned empty ticket")
	}

	ticketURL := realtimeURL + "/ws?ticket=" + url.QueryEscape(issued.Ticket)
	//nolint:bodyclose // coder/websocket: "You never need to close resp.Body yourself."
	ws, _, err := websocket.Dial(ctx, ticketURL, nil)
	if err != nil {
		t.Fatalf("websocket.Dial(valid ticket) error = %v", err)
	}
	// CloseNow fails only if the connection is already closed.
	_ = ws.CloseNow()

	rejectCases := []struct {
		name string
		url  string
	}{
		{name: "reused_ticket", url: ticketURL},
		{name: "access_token_as_ticket", url: realtimeURL + "/ws?ticket=" + url.QueryEscape(accessToken)},
	}
	for _, tc := range rejectCases {
		t.Run(tc.name, func(t *testing.T) {
			//nolint:bodyclose // coder/websocket: "You never need to close resp.Body yourself."
			ws, resp, err := websocket.Dial(ctx, tc.url, nil)
			if err == nil {
				// CloseNow fails only if the connection is already closed.
				_ = ws.CloseNow()
				t.Fatalf("websocket.Dial(%s) succeeded, want %d", tc.name, http.StatusUnauthorized)
			}
			if resp == nil || resp.StatusCode != http.StatusUnauthorized {
				var status int
				if resp != nil {
					status = resp.StatusCode
				}
				t.Errorf("websocket.Dial(%s) status = %d (err=%v), want %d", tc.name, status, err, http.StatusUnauthorized)
			}
		})
	}
}
