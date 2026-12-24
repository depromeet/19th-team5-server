// Package core calls the REST API of the core server on behalf of a signed-in
// operator.
package core

import (
	"bytes"
	"context"
	"encoding/json/v2"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"sync"
	"time"
)

const (
	callTimeout       = 10 * time.Second
	refreshCookieName = "refresh_token"
)

var (
	// ErrSignedOut reports that core no longer accepts the operator's tokens.
	ErrSignedOut = errors.New("core: signed out")

	// ErrNotAdmin reports that the member is not an operator, or no longer one.
	ErrNotAdmin = errors.New("core: member is not an operator")
)

// Error is an error response from core.
type Error struct {
	Status int
	Code   string `json:"code"`
	// Detail is a Korean message that can be shown to the operator.
	Detail string `json:"detail"`
}

func (e *Error) Error() string {
	return fmt.Sprintf("core: %d %q", e.Status, e.Code)
}

// Client calls core without a signed-in operator.
type Client struct {
	baseURL string
	http    *http.Client
}

// NewClient returns a client for the core server at baseURL, such as
// "http://core:8080".
func NewClient(baseURL string) *Client {
	return &Client{baseURL: baseURL + "/api/v1", http: &http.Client{Timeout: callTimeout}}
}

// tokens are what core issues on sign-in and on every reissue.
type tokens struct {
	access  string
	refresh *http.Cookie
}

// Login signs in and checks that the member is an operator. It returns
// [ErrNotAdmin] if not, and an [*Error] if core rejects the credentials.
func (c *Client) Login(ctx context.Context, email, password string) (*Operator, error) {
	body := struct {
		Email    string `json:"email"`
		Password string `json:"password"`
	}{email, password}
	t, err := c.issueTokens(ctx, "/auth/login", body, nil)
	if err != nil {
		return nil, err
	}
	o := &Operator{
		client:  c,
		expires: time.Now().Add(time.Duration(t.refresh.MaxAge) * time.Second),
		tokens:  t,
	}
	var me struct {
		Nickname string `json:"nickname"`
		Role     Role   `json:"role"`
	}
	err = o.get(ctx, "/members/me", nil, &me)
	if err == nil && me.Role != RoleAdmin { // if NO error
		err = ErrNotAdmin
	}
	if err != nil {
		return nil, errors.Join(err, o.Logout(ctx))
	}
	o.name = me.Nickname
	return o, nil
}

// issueTokens posts to an endpoint that answers with a new pair of tokens.
func (c *Client) issueTokens(ctx context.Context, path string, body any, refresh *http.Cookie) (tokens, error) {
	req, err := c.newRequest(ctx, http.MethodPost, path, body)
	if err != nil {
		return tokens{}, err
	}
	if refresh != nil {
		req.AddCookie(refresh)
	}
	var out struct {
		AccessToken string `json:"accessToken"`
	}
	cookies, err := c.send(req, &out)
	if err != nil {
		return tokens{}, err
	}
	for _, cookie := range cookies {
		if cookie.Name == refreshCookieName {
			return tokens{access: out.AccessToken, refresh: cookie}, nil
		}
	}
	return tokens{}, fmt.Errorf("core: no %s cookie in the response to %s", refreshCookieName, path)
}

func (c *Client) newRequest(ctx context.Context, method, path string, body any) (*http.Request, error) {
	var r io.Reader
	if body != nil {
		b, err := json.Marshal(body)
		if err != nil {
			return nil, err
		}
		r = bytes.NewReader(b)
	}
	req, err := http.NewRequestWithContext(ctx, method, c.baseURL+path, r)
	if err != nil {
		return nil, err
	}
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	return req, nil
}

// send sends req and decodes the response body into out unless out is nil. It
// returns an [*Error] if core answers with an error status.
func (c *Client) send(req *http.Request, out any) ([]*http.Cookie, error) {
	resp, err := c.http.Do(req)
	if err != nil {
		return nil, err
	}
	// What is needed of the answer is already read, so a failed close loses
	// nothing.
	defer func() { _ = resp.Body.Close() }()
	if resp.StatusCode >= http.StatusBadRequest {
		e := &Error{}
		// A body that is not Problem JSON leaves only the status to report.
		_ = json.UnmarshalRead(resp.Body, e)
		e.Status = resp.StatusCode
		return nil, e
	}
	if out != nil {
		if err := json.UnmarshalRead(resp.Body, out); err != nil {
			return nil, fmt.Errorf("core: decode response: %w", err)
		}
	}
	return resp.Cookies(), nil
}

// Operator is a signed-in operator. It reissues expired tokens by itself. Its
// methods return [ErrSignedOut] once core refuses to reissue them,
// [ErrNotAdmin] if the member is no longer an operator, and an [*Error] if core
// answers with any other error. On a 5xx [*Error], or if no answer arrives, a
// change may or may not have been made. Whatever the error, a page or a detail
// that a method returns is never nil, only incomplete.
//
// Operator is safe for simultaneous use by multiple goroutines.
type Operator struct {
	client  *Client
	name    string
	expires time.Time

	mu     sync.Mutex
	tokens tokens
}

// Name returns the operator's nickname.
func (o *Operator) Name() string { return o.name }

// Expires returns when the sign-in ends. Reissuing tokens does not extend it.
func (o *Operator) Expires() time.Time { return o.expires }

// Logout revokes the operator's refresh token, even if ctx is canceled: nobody
// is left to revoke it later.
func (o *Operator) Logout(ctx context.Context) error {
	o.mu.Lock()
	defer o.mu.Unlock()
	req, err := o.client.newRequest(context.WithoutCancel(ctx), http.MethodPost, "/auth/logout", nil)
	if err != nil {
		return err
	}
	req.AddCookie(o.tokens.refresh)
	_, err = o.client.send(req, nil)
	return err
}

func (o *Operator) get(ctx context.Context, path string, query url.Values, out any) error {
	if len(query) > 0 {
		path += "?" + query.Encode()
	}
	return o.call(ctx, http.MethodGet, path, nil, out)
}

func (o *Operator) post(ctx context.Context, path string, body, out any) error {
	return o.call(ctx, http.MethodPost, path, body, out)
}

// call sends a request with the access token. On a 401 it reissues the tokens
// and tries once more, which is safe for changes too: core refused the first
// request before processing it.
func (o *Operator) call(ctx context.Context, method, path string, body, out any) error {
	o.mu.Lock()
	access := o.tokens.access
	o.mu.Unlock()

	err := o.callWith(ctx, access, method, path, body, out)
	if !hasStatus(err, http.StatusUnauthorized) {
		return err
	}
	if access, err = o.reissue(ctx, access); err != nil {
		return err
	}
	err = o.callWith(ctx, access, method, path, body, out)
	if hasStatus(err, http.StatusUnauthorized) {
		return ErrSignedOut
	}
	return err
}

func (o *Operator) callWith(ctx context.Context, access, method, path string, body, out any) error {
	req, err := o.client.newRequest(ctx, method, path, body)
	if err != nil {
		return err
	}
	req.Header.Set("Authorization", "Bearer "+access)
	_, err = o.client.send(req, out)
	if hasStatus(err, http.StatusForbidden) {
		return ErrNotAdmin
	}
	return err
}

// reissue replaces the tokens unless another request has already replaced the
// rejected one, and returns the current access token.
//
// Core revokes the old refresh token as soon as it issues a new one. The call
// therefore ignores the cancellation of ctx: giving up halfway would lose the
// new token and sign the operator out.
func (o *Operator) reissue(ctx context.Context, rejected string) (string, error) {
	o.mu.Lock()
	defer o.mu.Unlock()
	if o.tokens.access != rejected {
		return o.tokens.access, nil
	}
	t, err := o.client.issueTokens(context.WithoutCancel(ctx), "/auth/reissue", nil, o.tokens.refresh)
	if hasStatus(err, http.StatusUnauthorized) || hasStatus(err, http.StatusConflict) {
		return "", ErrSignedOut
	}
	if err != nil {
		return "", err
	}
	o.tokens = t
	return t.access, nil
}

func hasStatus(err error, status int) bool {
	e, ok := errors.AsType[*Error](err)
	return ok && e.Status == status
}
