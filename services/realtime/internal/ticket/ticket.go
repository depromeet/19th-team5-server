// Package ticket verifies the one-time WebSocket tickets that core issues,
// using the public keys core publishes as a JWKS.
package ticket

import (
	"context"
	"crypto/rsa"
	"encoding/base64"
	"encoding/json/v2"
	"errors"
	"fmt"
	"log/slog"
	"math/big"
	"net/http"
	"sync"
	"time"

	"github.com/golang-jwt/jwt/v5"
	"golang.org/x/time/rate"
)

const (
	ticketType = "ws-ticket+jwt"
	// leeway is the allowed clock skew for exp, and how long past exp a jti
	// stays remembered.
	leeway = 60 * time.Second
	// refreshInterval drops keys that core removed from its JWKS.
	refreshInterval = 5 * time.Minute
	// unknownKIDInterval limits refetches caused by an unknown kid.
	unknownKIDInterval = time.Minute
	// fetchTimeout bounds one JWKS request, because the context of Verify
	// has no deadline.
	fetchTimeout = 5 * time.Second
)

// Options configures a [Verifier].
type Options struct {
	// JWKSURL is core's JWKS endpoint. Required.
	JWKSURL string
	// Issuer is the required iss claim. Required.
	Issuer string
	// Audience must be one of the aud claim values. Required.
	Audience string
	// HTTPClient fetches the JWKS. Defaults to http.DefaultClient.
	HTTPClient *http.Client
	// Logger reports failed periodic JWKS refreshes. Defaults to
	// slog.Default().
	Logger *slog.Logger
}

// Verifier verifies WebSocket tickets. It refreshes core's JWKS in the
// background until [Verifier.Close] is called. It is safe for simultaneous
// use by multiple goroutines.
type Verifier struct {
	jwksURL   string
	client    *http.Client
	logger    *slog.Logger
	parser    *jwt.Parser
	startTime time.Time
	limiter   *rate.Limiter

	mu   sync.Mutex
	keys map[string]*rsa.PublicKey
	// used maps each accepted jti to when it can be forgotten.
	used map[string]time.Time

	cancel context.CancelFunc
	done   chan struct{}
}

// NewVerifier fetches core's JWKS once with ctx and returns a [Verifier]
// that rejects tickets issued before it was created. The background refresh
// keeps ctx's values but not its cancellation. Call Close to stop it.
func NewVerifier(ctx context.Context, opts Options) (*Verifier, error) {
	client := opts.HTTPClient
	if client == nil {
		client = http.DefaultClient
	}
	logger := opts.Logger
	if logger == nil {
		logger = slog.Default()
	}
	v := &Verifier{
		jwksURL: opts.JWKSURL,
		client:  client,
		logger:  logger,
		parser: jwt.NewParser(
			jwt.WithValidMethods([]string{"RS256"}),
			jwt.WithIssuer(opts.Issuer),
			jwt.WithAudience(opts.Audience),
			jwt.WithExpirationRequired(),
			jwt.WithLeeway(leeway),
		),
		// Core truncates iat to seconds, so a ticket issued in the same
		// second as startup must still pass.
		startTime: time.Now().Truncate(time.Second),
		limiter:   rate.NewLimiter(rate.Every(unknownKIDInterval), 1),
		used:      make(map[string]time.Time),
		done:      make(chan struct{}),
	}
	if err := v.refresh(ctx); err != nil {
		return nil, err
	}
	refreshCtx, cancel := context.WithCancel(context.WithoutCancel(ctx))
	v.cancel = cancel
	go v.refreshLoop(refreshCtx)
	return v, nil
}

// Verify checks ticket and returns its sub claim. A ticket is accepted at
// most once.
func (v *Verifier) Verify(ctx context.Context, ticket string) (string, error) {
	var claims jwt.RegisteredClaims
	if _, err := v.parser.ParseWithClaims(ticket, &claims, func(t *jwt.Token) (any, error) {
		return v.key(ctx, t)
	}); err != nil {
		return "", err
	}
	switch {
	case claims.Subject == "":
		return "", errors.New("ticket has no sub claim")
	case claims.ID == "":
		return "", errors.New("ticket has no jti claim")
	case claims.IssuedAt == nil:
		return "", errors.New("ticket has no iat claim")
	case claims.IssuedAt.Before(v.startTime):
		return "", errors.New("ticket was issued before the server started")
	}

	now := time.Now()
	v.mu.Lock()
	defer v.mu.Unlock()
	for jti, forgetAt := range v.used {
		if now.After(forgetAt) {
			delete(v.used, jti)
		}
	}
	if _, ok := v.used[claims.ID]; ok {
		return "", errors.New("ticket was already used")
	}
	v.used[claims.ID] = claims.ExpiresAt.Add(leeway)
	return claims.Subject, nil
}

// Close stops the background JWKS refresh and waits for it to exit.
func (v *Verifier) Close() {
	v.cancel()
	<-v.done
}

// key returns the public key for t. It checks typ first so that a token of
// another type cannot trigger a JWKS refetch.
func (v *Verifier) key(ctx context.Context, t *jwt.Token) (any, error) {
	if typ, _ := t.Header["typ"].(string); typ != ticketType {
		return nil, fmt.Errorf("token typ %q is not %q", typ, ticketType)
	}
	kid, _ := t.Header["kid"].(string)
	if k, ok := v.lookup(kid); ok {
		return k, nil
	}
	if !v.limiter.Allow() {
		return nil, fmt.Errorf("unknown kid %q", kid)
	}
	if err := v.refresh(ctx); err != nil {
		return nil, err
	}
	if k, ok := v.lookup(kid); ok {
		return k, nil
	}
	return nil, fmt.Errorf("unknown kid %q", kid)
}

func (v *Verifier) lookup(kid string) (*rsa.PublicKey, bool) {
	v.mu.Lock()
	defer v.mu.Unlock()
	k, ok := v.keys[kid]
	return k, ok
}

func (v *Verifier) refreshLoop(ctx context.Context) {
	defer close(v.done)
	ticker := time.NewTicker(refreshInterval)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			if err := v.refresh(ctx); err != nil {
				v.logger.WarnContext(ctx, "refresh JWKS failed", "err", err)
			}
		}
	}
}

// refresh replaces the key set with a fresh copy of core's JWKS. The request
// runs without holding v.mu so that tickets with known keys are not blocked.
func (v *Verifier) refresh(ctx context.Context) error {
	ctx, cancel := context.WithTimeout(ctx, fetchTimeout)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, v.jwksURL, nil)
	if err != nil {
		return err
	}
	resp, err := v.client.Do(req)
	if err != nil {
		return err
	}
	defer func() {
		// The body is read to the end or abandoned on error; closing only
		// releases the connection.
		_ = resp.Body.Close()
	}()
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("fetch JWKS: status %s", resp.Status)
	}
	var set struct {
		Keys []struct {
			Kid string `json:"kid"`
			N   string `json:"n"`
			E   string `json:"e"`
		} `json:"keys"`
	}
	if err := json.UnmarshalRead(resp.Body, &set); err != nil {
		return fmt.Errorf("decode JWKS: %w", err)
	}
	keys := make(map[string]*rsa.PublicKey, len(set.Keys))
	for _, k := range set.Keys {
		n, errN := base64.RawURLEncoding.DecodeString(k.N)
		e, errE := base64.RawURLEncoding.DecodeString(k.E)
		if err := errors.Join(errN, errE); err != nil {
			return fmt.Errorf("decode JWKS key %q: %w", k.Kid, err)
		}
		keys[k.Kid] = &rsa.PublicKey{
			N: new(big.Int).SetBytes(n),
			E: int(new(big.Int).SetBytes(e).Int64()),
		}
	}
	v.mu.Lock()
	v.keys = keys
	v.mu.Unlock()
	return nil
}
