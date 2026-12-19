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
	ctx := t.Context()
	coreURL := strings.TrimRight(envOrDefault("E2E_CORE_URL", "http://localhost:8080"), "/")
	realtimeURL := strings.TrimRight(envOrDefault("E2E_REALTIME_URL", "ws://localhost:8081"), "/")

	// Wait until realtime finishes loading core's JWKS and serves /ws, so the
	// ticket issued below does not predate realtime's verifier start time.
	waitRealtimeReady(ctx, t, realtimeURL)

	var tokens struct {
		AccessToken string `json:"accessToken"`
	}
	email := fmt.Sprintf("e2e-%d@example.com", time.Now().UnixNano())
	// Signup needs a verification token. Core's local and dev profiles fix the code to 111111.
	doJSON(ctx, t, http.MethodPost, coreURL+"/api/v1/auth/email-verifications", "", map[string]string{
		"email":   email,
		"purpose": "SIGNUP",
	}, nil)
	var confirmed struct {
		VerificationToken string `json:"verificationToken"`
	}
	doJSON(ctx, t, http.MethodPost, coreURL+"/api/v1/auth/email-verifications/confirm", "", map[string]string{
		"email":   email,
		"purpose": "SIGNUP",
		"code":    "111111",
	}, &confirmed)
	if confirmed.VerificationToken == "" {
		t.Fatal("email verification returned empty verificationToken")
	}
	doJSON(ctx, t, http.MethodPost, coreURL+"/api/v1/auth/signup", "", map[string]string{
		"email":             email,
		"password":          "e2e-test-1234",
		"verificationToken": confirmed.VerificationToken,
	}, &tokens)
	if tokens.AccessToken == "" {
		t.Fatal("signup returned empty accessToken")
	}

	var issued struct {
		Ticket string `json:"ticket"`
	}
	doJSON(ctx, t, http.MethodPost, coreURL+"/api/v1/auth/ws-ticket", tokens.AccessToken, nil, &issued)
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
		{name: "access_token_as_ticket", url: realtimeURL + "/ws?ticket=" + url.QueryEscape(tokens.AccessToken)},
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
