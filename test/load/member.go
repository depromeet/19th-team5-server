package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json/v2"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"sync"
	"time"

	"github.com/coder/websocket"
)

// seatsPerRoom is two interviewers followed by two interviewees.
const seatsPerRoom = 4

type simulation struct {
	cfg       config
	rec       *recorder
	transport func() *http.Transport
}

// member is a signed-in account with its own connections, like one browser.
type member struct {
	email  string
	token  string
	client *http.Client
}

func (s *simulation) newMember(email string) *member {
	t := s.transport()
	// Browsers use HTTP/2, which a custom TLS config turns off by default.
	t.ForceAttemptHTTP2 = true
	return &member{email: email, client: &http.Client{Transport: t}}
}

// call sends in as JSON to path under /api/v1 and, if out is not nil, decodes
// the response into it.
func (m *member) call(ctx context.Context, baseURL, method, path string, in, out any) error {
	var body io.Reader
	if in != nil {
		data, err := json.Marshal(in)
		if err != nil {
			return err
		}
		body = bytes.NewReader(data)
	}
	req, err := http.NewRequestWithContext(ctx, method, baseURL+"/api/v1"+path, body)
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/json")
	if m.token != "" {
		req.Header.Set("Authorization", "Bearer "+m.token)
	}
	resp, err := m.client.Do(req)
	if err != nil {
		return err
	}
	defer func() {
		// The body is read below; Close only releases it.
		_ = resp.Body.Close()
	}()
	data, err := io.ReadAll(resp.Body)
	if err != nil {
		return err
	}
	if resp.StatusCode/100 != 2 {
		return fmt.Errorf("%s %s: status %d: %s", method, path, resp.StatusCode, data)
	}
	if out == nil {
		return nil
	}
	return json.Unmarshal(data, out)
}

func (m *member) logIn(ctx context.Context, baseURL, password string) error {
	var tokens struct {
		AccessToken string `json:"accessToken"`
	}
	if err := m.call(ctx, baseURL, http.MethodPost, "/auth/login", map[string]string{"email": m.email, "password": password}, &tokens); err != nil {
		return err
	}
	m.token = tokens.AccessToken
	return nil
}

// memberEmail returns the email of the nth member that members.sql inserts.
func memberEmail(n int) string {
	return fmt.Sprintf("load-%d@load.test", n+1)
}

// createRooms logs the operator in and makes the on-demand rooms.
func (s *simulation) createRooms(ctx context.Context) (admin *member, rooms []int64, err error) {
	admin = s.newMember("admin1@moing.test")
	if err := admin.logIn(ctx, s.cfg.baseURL, s.cfg.password); err != nil {
		return nil, nil, err
	}
	for range s.cfg.rooms {
		var room struct {
			ID int64 `json:"id"`
		}
		if err := admin.call(ctx, s.cfg.baseURL, http.MethodPost, "/admin/interview-rooms", map[string]any{
			"title": "[부하] 자유방", "roomType": "PERSONALITY", "scheduleType": "ON_DEMAND",
			"intervieweeSeats": 2, "interviewerSeats": 2,
		}, &room); err != nil {
			return nil, nil, err
		}
		rooms = append(rooms, room.ID)
	}
	return admin, rooms, nil
}

// timedCall is call against the address under test, recorded as name.
func (s *simulation) timedCall(ctx context.Context, m *member, name, method, path string) {
	start := time.Now()
	if err := m.call(ctx, s.cfg.baseURL, method, path, nil, nil); err != nil {
		if ctx.Err() == nil {
			s.rec.fail(name, err)
		}
		return
	}
	s.rec.observe(name, time.Since(start))
}

// browse reads the pages a member opens, in turn, every mean interval on average.
func (s *simulation) browse(ctx context.Context, m *member, mean time.Duration) {
	paths := []string{
		"/interview-rooms?role=INTERVIEWER",
		"/reservations",
		"/members/me",
		"/interview-rooms?role=INTERVIEWEE",
		"/lobby/chat-messages",
		"/notices/banner",
	}
	for i := 0; sleepRandom(ctx, mean); i++ {
		s.timedCall(ctx, m, "read", http.MethodGet, paths[i%len(paths)])
	}
}

// logInRepeatedly logs members in from new browsers.
func (s *simulation) logInRepeatedly(ctx context.Context, members int) {
	for i := 0; sleepRandom(ctx, perSecond(s.cfg.loginRate)); i++ {
		go func() {
			// timedLogIn records the failure.
			_ = s.timedLogIn(ctx, s.newMember(memberEmail(i%members)))
		}()
	}
}

// burstLogins logs cfg.loginBurst members in at the same moment and waits for
// all of them. Meanwhile reader reads its own profile 20 times a second, which
// shows whether the burst slows other requests down (ADR-0013).
func (s *simulation) burstLogins(ctx context.Context, reader *member, members int) error {
	start := time.Now()
	var logins sync.WaitGroup
	for i := range s.cfg.loginBurst {
		logins.Go(func() {
			// timedLogIn records the failure.
			_ = s.timedLogIn(ctx, s.newMember(memberEmail(i%members)))
		})
	}
	finished := make(chan struct{})
	go func() {
		logins.Wait()
		close(finished)
	}()

	ticker := time.NewTicker(50 * time.Millisecond)
	defer ticker.Stop()
	var reads sync.WaitGroup
	for {
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-ticker.C:
			reads.Go(func() { s.timedCall(ctx, reader, "burst profile", http.MethodGet, "/members/me") })
		case <-finished:
			fmt.Printf("login burst: %d logins in %.1fs\n", s.cfg.loginBurst, time.Since(start).Seconds())
			reads.Wait()
			return nil
		}
	}
}

func (s *simulation) timedLogIn(ctx context.Context, m *member) error {
	start := time.Now()
	if err := m.logIn(ctx, s.cfg.baseURL, s.cfg.password); err != nil {
		if ctx.Err() == nil {
			s.rec.fail("login", err)
		}
		return err
	}
	s.rec.observe("login", time.Since(start))
	return nil
}

func (s *simulation) streamNotifications(ctx context.Context, m *member) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, s.cfg.baseURL+"/api/v1/notifications/stream", nil)
	if err != nil {
		s.rec.fail("stream", err)
		return
	}
	req.Header.Set("Authorization", "Bearer "+m.token)
	resp, err := m.client.Do(req)
	if err != nil {
		s.rec.fail("stream", err)
		return
	}
	defer func() {
		// The stream has ended; Close only releases it.
		_ = resp.Body.Close()
	}()
	if resp.StatusCode != http.StatusOK {
		s.rec.fail("stream", fmt.Errorf("status %d", resp.StatusCode))
		return
	}
	s.rec.streamsOpen.Add(1)
	lines := bufio.NewScanner(resp.Body)
	for lines.Scan() {
	}
	if ctx.Err() == nil {
		s.rec.fail("stream", fmt.Errorf("closed by the server: %w", io.ErrUnexpectedEOF))
	}
}

// dial opens a WebSocket at path with a new ticket.
func (s *simulation) dial(ctx context.Context, m *member, path string) (*websocket.Conn, error) {
	var issued struct {
		Ticket string `json:"ticket"`
	}
	if err := m.call(ctx, s.cfg.baseURL, http.MethodPost, "/auth/ws-ticket", nil, &issued); err != nil {
		return nil, err
	}
	//nolint:bodyclose // coder/websocket: "You never need to close resp.Body yourself."
	ws, _, err := websocket.Dial(ctx, websocketURL(s.cfg.baseURL)+path+"?ticket="+url.QueryEscape(issued.Ticket),
		&websocket.DialOptions{HTTPClient: &http.Client{Transport: s.transport()}})
	if err != nil {
		return nil, err
	}
	// The generator trusts the server, whose participant lists exceed the default limit.
	ws.SetReadLimit(1 << 20)
	return ws, nil
}

func writeMessage(ctx context.Context, ws *websocket.Conn, typ string, payload any) error {
	data, err := json.Marshal(map[string]any{"type": typ, "payload": payload})
	if err != nil {
		return err
	}
	return ws.Write(ctx, websocket.MessageText, data)
}
