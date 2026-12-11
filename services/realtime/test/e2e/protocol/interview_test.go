//go:build e2e

package protocol_test

import (
	"context"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"fmt"
	"net/http"
	"net/url"
	"os"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/voice/protocol"
	"github.com/pion/rtp"
	"github.com/pion/webrtc/v4"
)

// Seed accounts of core's local profile (docs/design/dev-seed.md). Both have
// the documents and the ticket an interviewee reservation needs.
const (
	interviewerEmail = "user2@moing.test"
	intervieweeEmail = "user1@moing.test"
)

// TestDemoInterviewWithVoice runs a whole interview in the demo room: both
// reserve, join, the interviewer starts, the interviewee sits, both hear each
// other, and the interviewer finishes. The demo room must already exist and be
// listed in realtime's -demo_interview_ids (DEPLOY.md "시연방").
func TestDemoInterviewWithVoice(t *testing.T) {
	interviewID := os.Getenv("E2E_DEMO_INTERVIEW_ID")
	if interviewID == "" {
		t.Skip("E2E_DEMO_INTERVIEW_ID is not set")
	}
	// core calls the same room roomId, a number; realtime calls it
	// interviewId, a string.
	roomID, err := strconv.ParseInt(interviewID, 10, 64)
	if err != nil {
		t.Fatalf("E2E_DEMO_INTERVIEW_ID = %q: %v", interviewID, err)
	}
	ctx := t.Context()
	coreURL := strings.TrimRight(envOrDefault("E2E_CORE_URL", "http://localhost:8080"), "/")
	realtimeURL := strings.TrimRight(envOrDefault("E2E_REALTIME_URL", "ws://localhost:8081"), "/")
	// The seed accounts' password, 1234 in core's local profile.
	password := envOrDefault("E2E_SEED_PASSWORD", "1234")
	waitRealtimeReady(ctx, t, realtimeURL)

	// realtime reads the participant list once, when the first participant
	// joins, so both reserve before either joins.
	interviewerToken := loginAndReserve(ctx, t, coreURL, roomID, interviewerEmail, password, "INTERVIEWER")
	intervieweeToken := loginAndReserve(ctx, t, coreURL, roomID, intervieweeEmail, password, "INTERVIEWEE")
	interviewer := joinRoom(ctx, t, coreURL, realtimeURL, interviewID, interviewerEmail, interviewerToken)
	interviewee := joinRoom(ctx, t, coreURL, realtimeURL, interviewID, intervieweeEmail, intervieweeToken)

	steps := []struct {
		name string
		run  func() error
	}{
		{"interviewer sees WAITING", func() error { return interviewer.waitStage(ctx, "WAITING") }},
		{"interviewee sees WAITING", func() error { return interviewee.waitStage(ctx, "WAITING") }},
		{"interviewer starts", func() error {
			return interviewer.write(ctx, "interview.advanceStage", map[string]string{"expectedStage": "WAITING"})
		}},
		{"interviewee sees SEATING", func() error { return interviewee.waitStage(ctx, "SEATING") }},
		{"interviewee sits", func() error { return interviewee.write(ctx, "interview.sit", nil) }},
		{"interviewer sees INTERVIEWING", func() error { return interviewer.waitStage(ctx, "INTERVIEWING") }},
		{"interviewee sees INTERVIEWING", func() error { return interviewee.waitStage(ctx, "INTERVIEWING") }},
		{"interviewer joins voice", func() error { return interviewer.joinVoice(ctx) }},
		{"interviewee joins voice", func() error { return interviewee.joinVoice(ctx) }},
		{"interviewer hears interviewee", func() error { return interviewer.waitHearing(ctx, interviewee.pid) }},
		{"interviewee hears interviewer", func() error { return interviewee.waitHearing(ctx, interviewer.pid) }},
		{"interviewer finishes", func() error {
			return interviewer.write(ctx, "interview.advanceStage", map[string]string{"expectedStage": "INTERVIEWING"})
		}},
		{"interviewer sees FINISHED", func() error { return interviewer.waitStage(ctx, "FINISHED") }},
		{"interviewee sees FINISHED", func() error { return interviewee.waitStage(ctx, "FINISHED") }},
		// Leaving empties the room, so realtime drops it and the next run
		// starts from WAITING again.
		{"interviewer leaves", func() error { return interviewer.write(ctx, "room.leave", nil) }},
		{"interviewee leaves", func() error { return interviewee.write(ctx, "room.leave", nil) }},
	}
	for _, step := range steps {
		if err := step.run(); err != nil {
			t.Fatalf("%s: %v", step.name, err)
		}
	}
}

type envelope struct {
	Type    string         `json:"type"`
	Payload jsontext.Value `json:"payload"`
}

// stackClient is one participant: a WebSocket to realtime and, after
// joinVoice, a peer connection that sends a silent Opus stream.
type stackClient struct {
	t    *testing.T
	name string
	ws   *websocket.Conn
	pid  string
	// msgs carries every message except voice.offer, which the read loop
	// answers itself.
	msgs chan envelope

	mu    sync.Mutex
	pc    *webrtc.PeerConnection
	mic   *webrtc.TrackLocalStaticRTP
	micOn bool
	heard map[string]chan struct{}
}

// loginAndReserve logs in as email with password, makes sure it has a
// reservation of role in roomID and returns the access token.
func loginAndReserve(ctx context.Context, t *testing.T, coreURL string, roomID int64, email, password, role string) string {
	t.Helper()
	var tokens struct {
		AccessToken string `json:"accessToken"`
	}
	doJSON(ctx, t, http.MethodPost, coreURL+"/api/v1/auth/login", "", map[string]string{"email": email, "password": password}, &tokens)
	reserve(ctx, t, coreURL, tokens.AccessToken, roomID, role)
	return tokens.AccessToken
}

// reserve reuses the account's reservation in roomID, such as one made for a
// demo by hand, or makes one and cancels it when the test ends.
func reserve(ctx context.Context, t *testing.T, coreURL, token string, roomID int64, role string) {
	t.Helper()
	var list struct {
		Items []struct {
			Room struct {
				ID int64 `json:"id"`
			} `json:"room"`
		} `json:"items"`
	}
	doJSON(ctx, t, http.MethodGet, coreURL+"/api/v1/reservations?status=RESERVED", token, nil, &list)
	for _, r := range list.Items {
		if r.Room.ID == roomID {
			return
		}
	}
	var created struct {
		ID int64 `json:"id"`
	}
	doJSON(ctx, t, http.MethodPost, coreURL+"/api/v1/reservations", token, map[string]any{"roomId": roomID, "role": role}, &created)
	t.Cleanup(func() {
		doJSON(context.WithoutCancel(ctx), t, http.MethodDelete, coreURL+"/api/v1/reservations/"+strconv.FormatInt(created.ID, 10), token, nil, nil)
	})
}

// joinRoom connects to realtime with a ticket for token and joins the room
// interviewID.
func joinRoom(ctx context.Context, t *testing.T, coreURL, realtimeURL, interviewID, email, token string) *stackClient {
	t.Helper()
	var issued struct {
		Ticket string `json:"ticket"`
	}
	doJSON(ctx, t, http.MethodPost, coreURL+"/api/v1/auth/ws-ticket", token, nil, &issued)
	//nolint:bodyclose // coder/websocket: "You never need to close resp.Body yourself."
	ws, _, err := websocket.Dial(ctx, realtimeURL+"/ws?ticket="+url.QueryEscape(issued.Ticket), nil)
	if err != nil {
		t.Fatalf("%s: websocket.Dial() error = %v", email, err)
	}
	c := &stackClient{t: t, name: email, ws: ws, msgs: make(chan envelope, 64), heard: make(map[string]chan struct{})}
	t.Cleanup(c.close)
	go c.readLoop(ctx)

	if err := c.write(ctx, "room.join", map[string]string{"interviewId": interviewID}); err != nil {
		t.Fatalf("%s: send room.join: %v", email, err)
	}
	p, err := c.waitFor(ctx, "room.joined", nil)
	if err != nil {
		t.Fatalf("%s: %v", email, err)
	}
	var joined struct {
		ParticipantID string `json:"participantId"`
	}
	if err := json.Unmarshal(p, &joined); err != nil {
		t.Fatalf("%s: unmarshal room.joined %s: %v", email, p, err)
	}
	c.pid = joined.ParticipantID
	return c
}

// readLoop hands every message but voice.offer to msgs and answers offers
// itself. It returns, closing msgs, when the connection closes or ctx ends.
func (c *stackClient) readLoop(ctx context.Context) {
	defer close(c.msgs)
	for {
		_, data, err := c.ws.Read(ctx)
		if err != nil {
			return
		}
		var env envelope
		if err := json.Unmarshal(data, &env); err != nil {
			c.t.Errorf("%s: unmarshal %q: %v", c.name, data, err)
			return
		}
		if env.Type == "voice.offer" {
			c.answer(ctx, env.Payload)
			continue
		}
		select {
		case c.msgs <- env:
		case <-ctx.Done():
			return
		}
	}
}

// waitFor returns the payload of the next message of typ for which match, if
// not nil, reports true. It skips other messages and fails on any *.error
// message.
func (c *stackClient) waitFor(ctx context.Context, typ string, match func(jsontext.Value) (bool, error)) (jsontext.Value, error) {
	timeout := time.After(10 * time.Second)
	for {
		select {
		case env, ok := <-c.msgs:
			if !ok {
				return nil, fmt.Errorf("connection closed while waiting for %s", typ)
			}
			if strings.HasSuffix(env.Type, ".error") {
				return nil, fmt.Errorf("got %s %s while waiting for %s", env.Type, env.Payload, typ)
			}
			if env.Type != typ {
				continue
			}
			if match == nil {
				return env.Payload, nil
			}
			ok, err := match(env.Payload)
			if err != nil {
				return nil, err
			}
			if ok {
				return env.Payload, nil
			}
		case <-timeout:
			return nil, fmt.Errorf("timed out waiting for %s", typ)
		case <-ctx.Done():
			return nil, fmt.Errorf("waiting for %s: %w", typ, ctx.Err())
		}
	}
}

func (c *stackClient) waitStage(ctx context.Context, stage string) error {
	_, err := c.waitFor(ctx, "interview.state", func(p jsontext.Value) (bool, error) {
		var s struct {
			Stage string `json:"stage"`
		}
		if err := json.Unmarshal(p, &s); err != nil {
			return false, fmt.Errorf("unmarshal interview.state %s: %w", p, err)
		}
		return s.Stage == stage, nil
	})
	return err
}

func (c *stackClient) write(ctx context.Context, typ string, payload any) error {
	data, err := json.Marshal(struct {
		Type    string `json:"type"`
		Payload any    `json:"payload,omitempty"`
	}{typ, payload})
	if err != nil {
		return err
	}
	return c.ws.Write(ctx, websocket.MessageText, data)
}

// joinVoice opens a peer connection that sends a silent Opus frame every 20ms
// and sends voice.join.
func (c *stackClient) joinVoice(ctx context.Context) error {
	pc, err := webrtc.NewPeerConnection(webrtc.Configuration{})
	if err != nil {
		return err
	}
	mic, err := webrtc.NewTrackLocalStaticRTP(webrtc.RTPCodecCapability{MimeType: webrtc.MimeTypeOpus}, "mic", c.name)
	if err != nil {
		return err
	}
	pc.OnICECandidate(func(cand *webrtc.ICECandidate) {
		if cand != nil {
			// A lost candidate shows up as audio never heard, which the test checks.
			_ = c.write(ctx, "voice.candidate", protocol.Candidate(cand.ToJSON()))
		}
	})
	pc.OnTrack(func(remote *webrtc.TrackRemote, _ *webrtc.RTPReceiver) {
		if _, _, err := remote.ReadRTP(); err != nil {
			return
		}
		close(c.heardCh(remote.StreamID()))
		for {
			if _, _, err := remote.ReadRTP(); err != nil {
				return
			}
		}
	})
	c.mu.Lock()
	c.pc, c.mic = pc, mic
	c.mu.Unlock()

	go func() {
		ticker := time.NewTicker(20 * time.Millisecond)
		defer ticker.Stop()
		p := &rtp.Packet{Version: 2, Payload: []byte{0xf8, 0xff, 0xfe}}
		for {
			select {
			case <-ctx.Done():
				return
			case <-ticker.C:
				p.SequenceNumber++
				p.Timestamp += 960
				// WriteRTP fails only after the peer connection is closed.
				if err := mic.WriteRTP(p); err != nil {
					return
				}
			}
		}
	}()
	return c.write(ctx, "voice.join", nil)
}

// answer applies a voice.offer, adds the microphone on the first offer and
// sends voice.answer. It runs on the read loop, so it reports failures with
// Errorf.
func (c *stackClient) answer(ctx context.Context, payload jsontext.Value) {
	var offer protocol.Offer
	if err := json.Unmarshal(payload, &offer); err != nil {
		c.t.Errorf("%s: unmarshal voice.offer: %v", c.name, err)
		return
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	if err := c.pc.SetRemoteDescription(webrtc.SessionDescription{Type: webrtc.SDPTypeOffer, SDP: offer.SDP}); err != nil {
		c.t.Errorf("%s: SetRemoteDescription() error = %v", c.name, err)
		return
	}
	if !c.micOn {
		if _, err := c.pc.AddTrack(c.mic); err != nil {
			c.t.Errorf("%s: AddTrack() error = %v", c.name, err)
			return
		}
		c.micOn = true
	}
	answer, err := c.pc.CreateAnswer(nil)
	if err != nil {
		c.t.Errorf("%s: CreateAnswer() error = %v", c.name, err)
		return
	}
	if err := c.pc.SetLocalDescription(answer); err != nil {
		c.t.Errorf("%s: SetLocalDescription() error = %v", c.name, err)
		return
	}
	if err := c.write(ctx, "voice.answer", protocol.Answer{SDP: answer.SDP, OfferID: offer.OfferID}); err != nil {
		c.t.Errorf("%s: send voice.answer: %v", c.name, err)
	}
}

// heardCh returns the channel closed when audio from streamID first arrives,
// creating it for whichever of OnTrack and waitHearing comes first.
func (c *stackClient) heardCh(streamID string) chan struct{} {
	c.mu.Lock()
	defer c.mu.Unlock()
	ch, ok := c.heard[streamID]
	if !ok {
		ch = make(chan struct{})
		c.heard[streamID] = ch
	}
	return ch
}

// waitHearing waits for audio from participant pid and logs whether the
// connection runs over UDP or ICE-TCP.
func (c *stackClient) waitHearing(ctx context.Context, pid string) error {
	select {
	case <-c.heardCh(pid):
	case <-time.After(15 * time.Second):
		return fmt.Errorf("did not hear %s within 15s", pid)
	case <-ctx.Done():
		return fmt.Errorf("waiting to hear %s: %w", pid, ctx.Err())
	}
	c.mu.Lock()
	pair, err := c.pc.GetSenders()[0].Transport().ICETransport().GetSelectedCandidatePair()
	c.mu.Unlock()
	if err != nil {
		return fmt.Errorf("heard %s but reading the selected candidate pair failed: %w", pid, err)
	}
	if pair == nil {
		return fmt.Errorf("heard %s without a selected candidate pair", pid)
	}
	c.t.Logf("%s heard %s over %s %s:%d", c.name, pid, pair.Local.Protocol, pair.Remote.Address, pair.Remote.Port)
	return nil
}

func (c *stackClient) close() {
	c.mu.Lock()
	if c.pc != nil {
		// Best-effort close during test cleanup.
		_ = c.pc.Close()
	}
	c.mu.Unlock()
	// Best-effort close during test cleanup.
	_ = c.ws.CloseNow()
}
