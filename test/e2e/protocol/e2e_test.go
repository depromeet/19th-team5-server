//go:build e2e

// Package protocol_test runs black-box end-to-end tests against a running
// postgres + core + realtime stack, the local compose.yaml or the shared dev
// server, with a Go client that speaks HTTP, WebSocket and WebRTC directly.
// TestInterviewLifecycle is the exception: it runs only on the local compose
// stack and reads and writes its database.
package protocol_test

import (
	"context"
	"encoding/json/v2"
	"fmt"
	"io"
	"net/http"
	"os"
	"strings"
	"testing"
	"time"
)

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

// requireSignup skips a test that signs members up when E2E_SKIP_SIGNUP=1.
// Set it against a server that sends real verification mail: the code is not
// fixed there, so the test cannot read it (ADR-0062).
func requireSignup(t *testing.T) {
	t.Helper()
	if os.Getenv("E2E_SKIP_SIGNUP") == "1" {
		t.Skip("E2E_SKIP_SIGNUP=1: the server sends real verification codes")
	}
}

// requireImmediateFinish skips a test that ends an interview right after it
// starts. Set E2E_IMMEDIATE_FINISH=1 for a stack whose realtime runs with
// REALTIME_EARLY_FINISH_AFTER=0.
func requireImmediateFinish(t *testing.T) {
	t.Helper()
	if os.Getenv("E2E_IMMEDIATE_FINISH") != "1" {
		t.Skip("E2E_IMMEDIATE_FINISH is not 1: realtime refuses to end an interview this early")
	}
}

// signupMember signs up a member with email and returns its access token.
func signupMember(ctx context.Context, t *testing.T, coreURL, email string) string {
	t.Helper()
	var tokens struct {
		AccessToken string `json:"accessToken"`
	}
	doJSON(ctx, t, http.MethodPost, coreURL+"/api/v1/auth/signup", "", map[string]any{
		"email":             email,
		"password":          "e2e-test-1234",
		"verificationToken": verifiedEmailToken(ctx, t, coreURL, email),
		"privacyConsent":    map[string]any{"agreed": true, "version": currentPrivacyVersion(ctx, t, coreURL)},
	}, &tokens)
	if tokens.AccessToken == "" {
		t.Fatalf("signup(%s) returned empty accessToken", email)
	}
	return tokens.AccessToken
}

// currentPrivacyVersion returns the privacy policy version core enforces now.
// Signup must send this version, so the tests keep working when core raises
// terms.privacy.current.
func currentPrivacyVersion(ctx context.Context, t *testing.T, coreURL string) string {
	t.Helper()
	var privacy struct {
		Version string `json:"version"`
	}
	doJSON(ctx, t, http.MethodGet, coreURL+"/api/v1/terms/privacy", "", nil, &privacy)
	if privacy.Version == "" {
		t.Fatal("GET /api/v1/terms/privacy returned empty version")
	}
	return privacy.Version
}

// verifiedEmailToken verifies email the way signup requires and returns the
// verification token. Core's local and dev profiles fix the code to 111111.
func verifiedEmailToken(ctx context.Context, t *testing.T, coreURL, email string) string {
	t.Helper()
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
	return confirmed.VerificationToken
}

// doJSON sends body as JSON to targetURL with an optional bearer token and,
// when out is not nil, decodes the JSON response into out.
func doJSON(ctx context.Context, t *testing.T, method, targetURL, token string, body, out any) {
	t.Helper()
	var reqBody io.Reader
	if body != nil {
		data, err := json.Marshal(body)
		if err != nil {
			t.Fatalf("json.Marshal() error = %v", err)
		}
		reqBody = strings.NewReader(string(data))
	}
	req, err := http.NewRequestWithContext(ctx, method, targetURL, reqBody)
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
		t.Fatalf("%s %s error = %v", method, targetURL, err)
	}
	defer func() {
		// The body is read below or not needed; Close only releases it.
		_ = resp.Body.Close()
	}()
	if resp.StatusCode/100 != 2 {
		// Best-effort read for diagnostics before failing the test.
		problem, _ := io.ReadAll(resp.Body)
		t.Fatalf("%s %s status = %d, want 2xx; body: %s", method, targetURL, resp.StatusCode, problem)
	}
	if out == nil {
		return
	}
	if err := json.UnmarshalRead(resp.Body, out); err != nil {
		t.Fatalf("%s %s response decode error = %v", method, targetURL, err)
	}
}

func envOrDefault(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}
