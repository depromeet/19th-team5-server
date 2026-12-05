//go:build e2e

// Package stack_test runs black-box end-to-end tests against a running
// postgres + core + realtime stack started with the root compose.yaml.
package stack_test

import (
	"context"
	"encoding/json/v2"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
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
	postJSON(ctx, t, coreURL+"/api/v1/auth/signup", "", map[string]string{
		"email":    email,
		"password": "e2e-test-1234",
	}, &tokens)
	if tokens.AccessToken == "" {
		t.Fatal("signup returned empty accessToken")
	}

	var issued struct {
		Ticket string `json:"ticket"`
	}
	postJSON(ctx, t, coreURL+"/api/v1/auth/ws-ticket", tokens.AccessToken, nil, &issued)
	if issued.Ticket == "" {
		t.Fatal("ws-ticket returned empty ticket")
	}

	ticketURL := realtimeURL + "/ws?ticket=" + url.QueryEscape(issued.Ticket)
	ws, resp, err := websocket.Dial(ctx, ticketURL, nil)
	if resp != nil && resp.Body != nil {
		// The handshake response body is unused; Close only releases it.
		_ = resp.Body.Close()
	}
	if err != nil {
		t.Fatalf("websocket.Dial(valid ticket) error = %v", err)
	}
	if resp == nil || resp.StatusCode != http.StatusSwitchingProtocols {
		status := 0
		if resp != nil {
			status = resp.StatusCode
		}
		t.Errorf("websocket.Dial(valid ticket) status = %d, want %d", status, http.StatusSwitchingProtocols)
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
			ws, resp, err := websocket.Dial(ctx, tc.url, nil)
			if resp != nil && resp.Body != nil {
				// The rejected upgrade response body is unused; Close only releases it.
				_ = resp.Body.Close()
			}
			if err == nil {
				// CloseNow fails only if the connection is already closed.
				_ = ws.CloseNow()
				t.Fatalf("websocket.Dial(%s) succeeded, want %d", tc.name, http.StatusUnauthorized)
			}
			if resp == nil || resp.StatusCode != http.StatusUnauthorized {
				status := 0
				if resp != nil {
					status = resp.StatusCode
				}
				t.Errorf("websocket.Dial(%s) status = %d (err=%v), want %d", tc.name, status, err, http.StatusUnauthorized)
			}
		})
	}
}

// waitRealtimeReady polls GET /ws without a ticket until realtime responds
// with 401, which confirms its JWKS load completed and HTTP serving started.
func waitRealtimeReady(ctx context.Context, t *testing.T, wsBaseURL string) {
	t.Helper()
	readyURL := httpBaseURL(wsBaseURL) + "/ws"
	client := &http.Client{Timeout: time.Second}
	deadline := time.Now().Add(15 * time.Second)
	var lastErr error
	for {
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, readyURL, nil)
		if err != nil {
			t.Fatalf("http.NewRequest(%s) error = %v", readyURL, err)
		}
		resp, err := client.Do(req)
		if err != nil {
			lastErr = err
		} else {
			// The readiness probe body is unused; Close only releases it.
			_ = resp.Body.Close()
			if resp.StatusCode == http.StatusUnauthorized {
				return
			}
			lastErr = fmt.Errorf("status %d", resp.StatusCode)
		}
		if time.Now().After(deadline) {
			t.Fatalf("realtime not ready at %s within 15s: %v", readyURL, lastErr)
		}
		time.Sleep(100 * time.Millisecond)
	}
}

// httpBaseURL converts a ws:// or wss:// base URL to http:// or https://.
func httpBaseURL(wsURL string) string {
	switch {
	case strings.HasPrefix(wsURL, "wss://"):
		return "https://" + strings.TrimPrefix(wsURL, "wss://")
	case strings.HasPrefix(wsURL, "ws://"):
		return "http://" + strings.TrimPrefix(wsURL, "ws://")
	default:
		return wsURL
	}
}

// postJSON posts body to targetURL with an optional bearer token and decodes
// the JSON response into out.
func postJSON(ctx context.Context, t *testing.T, targetURL, token string, body, out any) {
	t.Helper()
	var reqBody io.Reader
	if body != nil {
		data, err := json.Marshal(body)
		if err != nil {
			t.Fatalf("json.Marshal() error = %v", err)
		}
		reqBody = strings.NewReader(string(data))
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, targetURL, reqBody)
	if err != nil {
		t.Fatalf("http.NewRequest(%s) error = %v", targetURL, err)
	}
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("POST %s error = %v", targetURL, err)
	}
	defer func() {
		// The response body is fully read below.
		_ = resp.Body.Close()
	}()
	if resp.StatusCode/100 != 2 {
		// Best-effort read for diagnostics before failing the test.
		problem, _ := io.ReadAll(resp.Body)
		t.Fatalf("POST %s status = %d, want 2xx; body: %s", targetURL, resp.StatusCode, problem)
	}
	if err := json.UnmarshalRead(resp.Body, out); err != nil {
		t.Fatalf("POST %s response decode error = %v", targetURL, err)
	}
}

func envOrDefault(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}
