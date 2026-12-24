package core

import (
	"context"
	"encoding/json/v2"
	"errors"
	"fmt"
	"io"
	"maps"
	"net/http"
	"net/http/httptest"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/google/go-cmp/cmp"
)

// fakeAuth issues numbered tokens, as core does: access tokens "a1", "a2", …
// and refresh tokens "r1", "r2", …. Only the latest pair is valid.
type fakeAuth struct {
	*http.ServeMux
	issued   atomic.Int32
	loggedIn atomic.Bool
	role     Role
}

func newFakeAuth(t *testing.T) (*fakeAuth, *Client) {
	t.Helper()
	f := &fakeAuth{ServeMux: http.NewServeMux(), role: RoleAdmin}
	f.HandleFunc("POST /api/v1/auth/login", func(w http.ResponseWriter, r *http.Request) {
		var got map[string]string
		if err := json.UnmarshalRead(r.Body, &got); err != nil {
			t.Errorf("malformed sign-in body: %v", err)
		}
		if !maps.Equal(got, map[string]string{"email": "admin@example.com", "password": "pw"}) {
			writeProblem(w, http.StatusUnauthorized, "INVALID_CREDENTIALS")
			return
		}
		f.loggedIn.Store(true)
		f.issue(w)
	})
	f.HandleFunc("POST /api/v1/auth/logout", func(w http.ResponseWriter, r *http.Request) {
		if f.hasRefresh(r) {
			f.loggedIn.Store(false)
		}
		w.WriteHeader(http.StatusNoContent)
	})
	f.HandleFunc("GET /api/v1/members/me", func(w http.ResponseWriter, _ *http.Request) {
		write(w, fmt.Sprintf(`{"nickname":"운영1","role":%q}`, f.role))
	})
	srv := httptest.NewServer(f)
	t.Cleanup(srv.Close)
	return f, NewClient(srv.URL)
}

func (f *fakeAuth) issue(w http.ResponseWriter) {
	n := f.issued.Add(1)
	http.SetCookie(w, &http.Cookie{Name: refreshCookieName, Value: fmt.Sprint("r", n), Path: "/api/v1/auth", MaxAge: 3600, Secure: true, HttpOnly: true, SameSite: http.SameSiteStrictMode})
	write(w, fmt.Sprintf(`{"accessToken":"a%d","tokenType":"Bearer","expiresIn":1800}`, n))
}

func (f *fakeAuth) hasRefresh(r *http.Request) bool {
	c, err := r.Cookie(refreshCookieName)
	return err == nil && c.Value == fmt.Sprint("r", f.issued.Load())
}

// expireFirst answers GET /notices with 401 until the tokens are reissued.
func (f *fakeAuth) expireFirst() {
	f.HandleFunc("GET /api/v1/notices", func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != fmt.Sprint("Bearer a", f.issued.Load()) || f.issued.Load() == 1 {
			writeProblem(w, http.StatusUnauthorized, "TOKEN_EXPIRED")
			return
		}
		write(w, `{"items":[]}`)
	})
}

func write(w http.ResponseWriter, body string) {
	// The client notices a response that is cut off.
	_, _ = io.WriteString(w, body)
}

func writeProblem(w http.ResponseWriter, status int, code string) {
	w.WriteHeader(status)
	write(w, fmt.Sprintf(`{"status":%d,"code":%q,"detail":"이유"}`, status, code))
}

func mustLogin(t *testing.T, c *Client) *Operator {
	t.Helper()
	o, err := c.Login(t.Context(), "admin@example.com", "pw")
	if err != nil {
		t.Fatalf("Login() failed: %v", err)
	}
	return o
}

func TestLogin(t *testing.T) {
	_, c := newFakeAuth(t)
	start := time.Now()
	o := mustLogin(t, c)
	if o.Name() != "운영1" {
		t.Errorf("Name() = %q, want %q", o.Name(), "운영1")
	}
	if got := o.Expires().Sub(start).Round(time.Minute); got != time.Hour {
		t.Errorf("Expires() is %v after sign-in, want 1h", got)
	}
}

func TestLoginRejected(t *testing.T) {
	_, c := newFakeAuth(t)
	_, err := c.Login(t.Context(), "admin@example.com", "wrong")
	got, _ := errors.AsType[*Error](err)
	want := &Error{Status: http.StatusUnauthorized, Code: "INVALID_CREDENTIALS", Detail: "이유"}
	if diff := cmp.Diff(want, got); diff != "" {
		t.Fatalf("Login() error mismatch (-want +got):\n%s", diff)
	}
	if got, want := got.Error(), `core: 401 "INVALID_CREDENTIALS"`; got != want {
		t.Errorf("Error() = %q, want %q", got, want)
	}
}

func TestLoginRevokesTokensOfNonAdmin(t *testing.T) {
	f, c := newFakeAuth(t)
	f.role = "MEMBER"
	if _, err := c.Login(t.Context(), "admin@example.com", "pw"); !errors.Is(err, ErrNotAdmin) {
		t.Errorf("Login() = %v, want ErrNotAdmin", err)
	}
	if f.loggedIn.Load() {
		t.Error("the refresh token is still valid after Login() refused a member")
	}
}

func TestLoginWithoutRefreshCookie(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		write(w, `{"accessToken":"a"}`)
	}))
	t.Cleanup(srv.Close)
	if _, err := NewClient(srv.URL).Login(t.Context(), "admin@example.com", "pw"); err == nil {
		t.Error("Login() succeeded without a refresh token")
	}
}

func TestReissueOnceForConcurrentCalls(t *testing.T) {
	f, c := newFakeAuth(t)
	f.expireFirst()
	f.HandleFunc("POST /api/v1/auth/reissue", func(w http.ResponseWriter, r *http.Request) {
		if !f.hasRefresh(r) {
			writeProblem(w, http.StatusUnauthorized, "REFRESH_TOKEN_INVALID")
			return
		}
		f.issue(w)
	})
	o := mustLogin(t, c)

	var wg sync.WaitGroup
	for range 8 {
		wg.Go(func() {
			if _, err := o.Notices(t.Context()); err != nil {
				t.Errorf("Notices() failed: %v", err)
			}
		})
	}
	wg.Wait()
	if got := f.issued.Load(); got != 2 {
		t.Errorf("core issued tokens %d times, want 2 (sign-in and one reissue)", got)
	}
}

func TestReissueSurvivesCanceledRequest(t *testing.T) {
	f, c := newFakeAuth(t)
	f.expireFirst()
	ctx, cancel := context.WithCancel(t.Context())
	f.HandleFunc("POST /api/v1/auth/reissue", func(w http.ResponseWriter, _ *http.Request) {
		cancel()
		f.issue(w)
	})
	o := mustLogin(t, c)

	if _, err := o.Notices(ctx); !errors.Is(err, context.Canceled) {
		t.Errorf("Notices(canceled) = %v, want context.Canceled", err)
	}
	if _, err := o.Notices(t.Context()); err != nil {
		t.Errorf("Notices() after a canceled reissue failed: %v", err)
	}
}

func TestReissueFails(t *testing.T) {
	tests := []struct {
		name       string
		status     int
		wantSigned bool // whether the operator can still try again
	}{
		{name: "refused", status: http.StatusUnauthorized},
		{name: "new_token_lost", status: http.StatusConflict},
		{name: "core_down", status: http.StatusServiceUnavailable, wantSigned: true},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			f, c := newFakeAuth(t)
			f.expireFirst()
			f.HandleFunc("POST /api/v1/auth/reissue", func(w http.ResponseWriter, _ *http.Request) {
				writeProblem(w, tt.status, "X")
			})
			_, err := mustLogin(t, c).Notices(t.Context())
			if err == nil || errors.Is(err, ErrSignedOut) == tt.wantSigned {
				t.Errorf("Notices() = %v, want ErrSignedOut: %t", err, !tt.wantSigned)
			}
		})
	}
}

func TestReissuedTokenRefused(t *testing.T) {
	f, c := newFakeAuth(t)
	f.HandleFunc("GET /api/v1/notices", func(w http.ResponseWriter, _ *http.Request) {
		writeProblem(w, http.StatusUnauthorized, "INVALID_TOKEN")
	})
	f.HandleFunc("POST /api/v1/auth/reissue", func(w http.ResponseWriter, _ *http.Request) { f.issue(w) })
	if _, err := mustLogin(t, c).Notices(t.Context()); !errors.Is(err, ErrSignedOut) {
		t.Errorf("Notices() = %v, want ErrSignedOut", err)
	}
}

func TestForbidden(t *testing.T) {
	f, c := newFakeAuth(t)
	f.HandleFunc("GET /api/v1/notices", func(w http.ResponseWriter, _ *http.Request) {
		writeProblem(w, http.StatusForbidden, "FORBIDDEN")
	})
	if _, err := mustLogin(t, c).Notices(t.Context()); !errors.Is(err, ErrNotAdmin) {
		t.Errorf("Notices() = %v, want ErrNotAdmin", err)
	}
}

func TestUnreadableResponse(t *testing.T) {
	f, c := newFakeAuth(t)
	f.HandleFunc("GET /api/v1/notices", func(w http.ResponseWriter, _ *http.Request) {
		write(w, `<html>`)
	})
	if _, err := mustLogin(t, c).Notices(t.Context()); err == nil {
		t.Error("Notices() succeeded with a response that is not JSON")
	}
}
