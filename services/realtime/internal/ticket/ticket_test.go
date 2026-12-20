package ticket

import (
	"context"
	"crypto/rand"
	"crypto/rsa"
	"encoding/base64"
	"encoding/json/v2"
	"errors"
	"io"
	"math/big"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"testing/synctest"
	"time"

	"github.com/golang-jwt/jwt/v5"
)

const (
	testJWKSURL  = "http://core.test/.well-known/jwks.json"
	testIssuer   = "http://core.test"
	testAudience = "ws://realtime.test"
)

var testKeys = sync.OnceValue(func() map[string]*rsa.PrivateKey {
	keys := make(map[string]*rsa.PrivateKey)
	for _, kid := range []string{"k1", "k2"} {
		k, err := rsa.GenerateKey(rand.Reader, 2048)
		if err != nil {
			panic(err)
		}
		keys[kid] = k
	}
	return keys
})

// fakeJWKS serves a JWKS through http.Client.Transport, because a synctest
// bubble cannot use a loopback network connection.
type fakeJWKS struct {
	mu      sync.Mutex
	kids    []string
	status  int
	body    string
	err     error
	fetches int
}

func newFakeJWKS(kids ...string) *fakeJWKS {
	return &fakeJWKS{kids: kids, status: http.StatusOK}
}

func (f *fakeJWKS) RoundTrip(*http.Request) (*http.Response, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.fetches++
	if f.err != nil {
		return nil, f.err
	}
	body := f.body
	if body == "" {
		type jwk struct {
			Kty string `json:"kty"`
			Kid string `json:"kid"`
			N   string `json:"n"`
			E   string `json:"e"`
		}
		var set struct {
			Keys []jwk `json:"keys"`
		}
		for _, kid := range f.kids {
			pub := testKeys()[kid].PublicKey
			set.Keys = append(set.Keys, jwk{
				Kty: "RSA",
				Kid: kid,
				N:   base64.RawURLEncoding.EncodeToString(pub.N.Bytes()),
				E:   base64.RawURLEncoding.EncodeToString(big.NewInt(int64(pub.E)).Bytes()),
			})
		}
		b, err := json.Marshal(set)
		if err != nil {
			return nil, err
		}
		body = string(b)
	}
	return &http.Response{
		StatusCode: f.status,
		Status:     http.StatusText(f.status),
		Body:       io.NopCloser(strings.NewReader(body)),
	}, nil
}

func (f *fakeJWKS) set(update func(f *fakeJWKS)) {
	f.mu.Lock()
	defer f.mu.Unlock()
	update(f)
}

func (f *fakeJWKS) fetchCount() int {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.fetches
}

func newTestVerifier(ctx context.Context, t *testing.T, jwks *fakeJWKS) *Verifier {
	t.Helper()
	v, err := NewVerifier(ctx, Options{
		JWKSURL:    testJWKSURL,
		Issuer:     testIssuer,
		Audience:   testAudience,
		HTTPClient: &http.Client{Transport: jwks},
	})
	if err != nil {
		t.Fatalf("NewVerifier() error = %v", err)
	}
	t.Cleanup(v.Close)
	return v
}

func validClaims() jwt.MapClaims {
	now := time.Now()
	return jwt.MapClaims{
		"iss": testIssuer,
		"aud": []string{testAudience},
		"sub": "m1",
		"jti": "j1",
		"iat": now.Unix(),
		"exp": now.Add(30 * time.Second).Unix(),
	}
}

func sign(t *testing.T, kid string, claims jwt.MapClaims) string {
	t.Helper()
	token := jwt.NewWithClaims(jwt.SigningMethodRS256, claims)
	token.Header["typ"] = ticketType
	token.Header["kid"] = kid
	s, err := token.SignedString(testKeys()[kid])
	if err != nil {
		t.Fatalf("SignedString() error = %v", err)
	}
	return s
}

func TestVerifyAcceptsTicketOnce(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		v := newTestVerifier(t.Context(), t, newFakeJWKS("k1"))
		ticket := sign(t, "k1", validClaims())

		memberID, err := v.Verify(t.Context(), ticket)
		if err != nil {
			t.Fatalf("Verify() error = %v", err)
		}
		if memberID != "m1" {
			t.Errorf("Verify() = %q, want %q", memberID, "m1")
		}
		if _, err := v.Verify(t.Context(), ticket); err == nil {
			t.Error("Verify() of a reused ticket succeeded, want error")
		}
	})
}

func TestVerifyForgetsExpiredJTI(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		v := newTestVerifier(t.Context(), t, newFakeJWKS("k1"))
		if _, err := v.Verify(t.Context(), sign(t, "k1", validClaims())); err != nil {
			t.Fatalf("Verify() error = %v", err)
		}

		time.Sleep(30*time.Second + leeway + time.Second)
		claims := validClaims()
		claims["jti"] = "j2"
		if _, err := v.Verify(t.Context(), sign(t, "k1", claims)); err != nil {
			t.Fatalf("Verify() error = %v", err)
		}
		if _, ok := v.used["j1"]; ok {
			t.Error("Verify() still remembers jti j1 after exp + leeway")
		}
	})
}

func TestVerifyRejects(t *testing.T) {
	tests := []struct {
		name string
		// ticket builds the ticket inside the bubble, where time.Now is fake.
		ticket func(t *testing.T) string
	}{
		{
			// A wrong typ must not refetch the JWKS even with an unknown kid.
			name: "access_token_typ_with_unknown_kid",
			ticket: func(t *testing.T) string {
				token := jwt.NewWithClaims(jwt.SigningMethodRS256, validClaims())
				token.Header["typ"] = "at+jwt"
				token.Header["kid"] = "unknown"
				s, err := token.SignedString(testKeys()["k1"])
				if err != nil {
					t.Fatalf("SignedString() error = %v", err)
				}
				return s
			},
		},
		{
			name: "wrong_issuer",
			ticket: func(t *testing.T) string {
				c := validClaims()
				c["iss"] = "http://other.test"
				return sign(t, "k1", c)
			},
		},
		{
			name: "audience_without_own_value",
			ticket: func(t *testing.T) string {
				c := validClaims()
				c["aud"] = []string{"ws://other.test"}
				return sign(t, "k1", c)
			},
		},
		{
			// The RS256-only rule depends on WithValidMethods.
			name: "hs256",
			ticket: func(t *testing.T) string {
				token := jwt.NewWithClaims(jwt.SigningMethodHS256, validClaims())
				token.Header["typ"] = ticketType
				token.Header["kid"] = "k1"
				s, err := token.SignedString([]byte("secret"))
				if err != nil {
					t.Fatalf("SignedString() error = %v", err)
				}
				return s
			},
		},
		{
			// The 60-second skew depends on WithLeeway.
			name: "expired_past_leeway",
			ticket: func(t *testing.T) string {
				c := validClaims()
				c["exp"] = time.Now().Add(-leeway - time.Second).Unix()
				return sign(t, "k1", c)
			},
		},
		{
			// exp is optional in golang-jwt unless WithExpirationRequired.
			name: "missing_exp",
			ticket: func(t *testing.T) string {
				c := validClaims()
				delete(c, "exp")
				return sign(t, "k1", c)
			},
		},
		{
			name: "missing_sub",
			ticket: func(t *testing.T) string {
				c := validClaims()
				delete(c, "sub")
				return sign(t, "k1", c)
			},
		},
		{
			name: "missing_jti",
			ticket: func(t *testing.T) string {
				c := validClaims()
				delete(c, "jti")
				return sign(t, "k1", c)
			},
		},
		{
			name: "missing_iat",
			ticket: func(t *testing.T) string {
				c := validClaims()
				delete(c, "iat")
				return sign(t, "k1", c)
			},
		},
		{
			name: "issued_before_start",
			ticket: func(t *testing.T) string {
				c := validClaims()
				c["iat"] = time.Now().Add(-time.Second).Unix()
				return sign(t, "k1", c)
			},
		},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				jwks := newFakeJWKS("k1")
				v := newTestVerifier(t.Context(), t, jwks)

				if _, err := v.Verify(t.Context(), tt.ticket(t)); err == nil {
					t.Errorf("Verify(%s) succeeded, want error", tt.name)
				}
				if got := jwks.fetchCount(); got != 1 {
					t.Errorf("Verify(): JWKS fetches = %d, want 1", got)
				}
			})
		})
	}
}

func TestVerifyRefetchesUnknownKIDOncePerMinute(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		jwks := newFakeJWKS("k1")
		v := newTestVerifier(t.Context(), t, jwks)
		jwks.set(func(f *fakeJWKS) { f.kids = []string{"k1", "k2"} })

		if _, err := v.Verify(t.Context(), sign(t, "k2", validClaims())); err != nil {
			t.Fatalf("Verify() with a new kid error = %v", err)
		}
		claims := validClaims()
		claims["jti"] = "j2"
		ticket := jwt.NewWithClaims(jwt.SigningMethodRS256, claims)
		ticket.Header["typ"] = ticketType
		ticket.Header["kid"] = "k3"
		s, err := ticket.SignedString(testKeys()["k1"])
		if err != nil {
			t.Fatalf("SignedString() error = %v", err)
		}
		if _, err := v.Verify(t.Context(), s); err == nil {
			t.Error("Verify() with a second unknown kid within a minute succeeded, want error")
		}
		if got := jwks.fetchCount(); got != 2 {
			t.Errorf("Verify(second unknown kid): JWKS fetches = %d, want 2", got)
		}
	})
}

func TestVerifyUnknownKIDRefetchFailure(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		jwks := newFakeJWKS("k1")
		v := newTestVerifier(t.Context(), t, jwks)
		jwks.set(func(f *fakeJWKS) { f.status = http.StatusInternalServerError })

		if _, err := v.Verify(t.Context(), sign(t, "k2", validClaims())); err == nil {
			t.Error("Verify() succeeded while the JWKS refetch failed, want error")
		}
	})
}

func TestPeriodicRefreshDropsRemovedKey(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		jwks := newFakeJWKS("k1", "k2")
		v := newTestVerifier(t.Context(), t, jwks)
		jwks.set(func(f *fakeJWKS) { f.kids = []string{"k2"} })
		time.Sleep(refreshInterval)
		synctest.Wait()

		// The refetch for the now unknown k1 finds it missing too.
		if _, err := v.Verify(t.Context(), sign(t, "k1", validClaims())); err == nil {
			t.Error("Verify() with a removed key succeeded, want error")
		}
		if got := jwks.fetchCount(); got != 3 {
			t.Errorf("Verify(unknown kid) after the refresh interval: JWKS fetches = %d, want 3", got)
		}
	})
}

func TestPeriodicRefreshFailureKeepsKeys(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		jwks := newFakeJWKS("k1")
		v := newTestVerifier(t.Context(), t, jwks)
		jwks.set(func(f *fakeJWKS) { f.status = http.StatusInternalServerError })
		time.Sleep(refreshInterval)
		synctest.Wait()

		claims := validClaims()
		if _, err := v.Verify(t.Context(), sign(t, "k1", claims)); err != nil {
			t.Errorf("Verify() after a failed refresh error = %v", err)
		}
	})
}

func TestNewVerifierFetchErrors(t *testing.T) {
	tests := []struct {
		name   string
		url    string
		update func(f *fakeJWKS)
	}{
		{
			name:   "invalid_url",
			url:    "://",
			update: func(*fakeJWKS) {},
		},
		{
			name:   "transport_error",
			url:    testJWKSURL,
			update: func(f *fakeJWKS) { f.err = errors.New("connection refused") },
		},
		{
			name:   "status_not_ok",
			url:    testJWKSURL,
			update: func(f *fakeJWKS) { f.status = http.StatusNotFound },
		},
		{
			name:   "invalid_json",
			url:    testJWKSURL,
			update: func(f *fakeJWKS) { f.body = `{` },
		},
		{
			name:   "invalid_key_encoding",
			url:    testJWKSURL,
			update: func(f *fakeJWKS) { f.body = `{"keys":[{"kid":"k1","n":"!","e":"AQAB"}]}` },
		},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			jwks := newFakeJWKS("k1")
			jwks.set(tt.update)
			v, err := NewVerifier(t.Context(), Options{
				JWKSURL:    tt.url,
				Issuer:     testIssuer,
				Audience:   testAudience,
				HTTPClient: &http.Client{Transport: jwks},
			})
			if err == nil {
				v.Close()
				t.Fatalf("NewVerifier(%s) succeeded, want error", tt.name)
			}
		})
	}
}

func TestNewVerifierDefaultHTTPClient(t *testing.T) {
	jwks := newFakeJWKS("k1")
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		resp, err := jwks.RoundTrip(r)
		if err != nil {
			t.Errorf("fakeJWKS.RoundTrip() error = %v", err)
			return
		}
		defer func() {
			// The body is an in-memory reader.
			_ = resp.Body.Close()
		}()
		// Best-effort copy to the test client.
		_, _ = io.Copy(w, resp.Body)
	}))
	defer srv.Close()

	v, err := NewVerifier(t.Context(), Options{
		JWKSURL:  srv.URL,
		Issuer:   testIssuer,
		Audience: testAudience,
	})
	if err != nil {
		t.Fatalf("NewVerifier() error = %v", err)
	}
	defer v.Close()
	if _, err := v.Verify(t.Context(), sign(t, "k1", validClaims())); err != nil {
		t.Errorf("Verify() error = %v", err)
	}
}
