//go:build e2e

package protocol_test

import (
	"context"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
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
// reserve and join, one sees the other move, neither hears the other while
// waiting, they hear each other after the interviewer starts, a question
// reaches both, the interviewee reconnects, and finishing stops the voice.
// The demo room must already exist and be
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

	const question = "자기소개를 해 주세요"
	move := map[string]any{"x": 1.5, "z": -2.0, "yawRad": 1.0, "pose": "STAND"}
	var reconnected time.Time

	var interviewerMe, intervieweeMe struct {
		CareerLevel      string `json:"careerLevel"`
		IntervieweeCount int    `json:"intervieweeCount"`
		InterviewerCount int    `json:"interviewerCount"`
	}
	doJSON(ctx, t, http.MethodGet, coreURL+"/api/v1/members/me", interviewerToken, nil, &interviewerMe)
	doJSON(ctx, t, http.MethodGet, coreURL+"/api/v1/members/me", intervieweeToken, nil, &intervieweeMe)

	steps := []struct {
		name string
		run  func() error
	}{
		{"interviewee sees participant profiles", func() error {
			return interviewee.waitParticipantProfiles(ctx, map[string]participantProfile{
				interviewer.pid: {
					careerLevel:      interviewerMe.CareerLevel,
					intervieweeCount: interviewerMe.IntervieweeCount,
					interviewerCount: interviewerMe.InterviewerCount,
				},
				interviewee.pid: {
					careerLevel:      intervieweeMe.CareerLevel,
					intervieweeCount: intervieweeMe.IntervieweeCount,
					interviewerCount: intervieweeMe.InterviewerCount,
				},
			})
		}},
		{"interviewer sees WAITING", func() error { return interviewer.waitStage(ctx, "WAITING") }},
		{"interviewee sees WAITING", func() error { return interviewee.waitStage(ctx, "WAITING") }},
		{"interviewer moves", func() error { return interviewer.write(ctx, "space.move", move) }},
		{"interviewee sees the move", func() error { return interviewee.waitMoved(ctx, interviewer.pid) }},
		{"interviewer joins voice", func() error { return interviewer.joinVoice(ctx) }},
		{"interviewee joins voice", func() error { return interviewee.joinVoice(ctx) }},
		{"interviewer connects voice", func() error { return interviewer.waitConnected(ctx) }},
		{"interviewee connects voice", func() error { return interviewee.waitConnected(ctx) }},
		{"waiting room keeps the interviewee apart", func() error {
			since := time.Now()
			time.Sleep(time.Second)
			return errors.Join(interviewer.silentSince(interviewee.pid, since), interviewee.silentSince(interviewer.pid, since))
		}},
		{"interviewer starts", func() error {
			return interviewer.write(ctx, "interview.advanceStage", map[string]string{"expectedStage": "WAITING"})
		}},
		{"interviewee sees SEATING", func() error { return interviewee.waitStage(ctx, "SEATING") }},
		{"interviewer hears interviewee", func() error { return interviewer.waitHearing(ctx, interviewee.pid, time.Time{}) }},
		{"interviewee hears interviewer", func() error { return interviewee.waitHearing(ctx, interviewer.pid, time.Time{}) }},
		{"interviewee sits", func() error { return interviewee.write(ctx, "interview.sit", nil) }},
		{"interviewer sees INTERVIEWING", func() error { return interviewer.waitStage(ctx, "INTERVIEWING") }},
		{"interviewee sees INTERVIEWING", func() error { return interviewee.waitStage(ctx, "INTERVIEWING") }},
		{"interviewer asks", func() error {
			return interviewer.write(ctx, "interview.askQuestion", map[string]string{"targetParticipantId": interviewee.pid, "text": question})
		}},
		{"interviewer sees the question", func() error { return interviewer.waitQuestion(ctx, question) }},
		{"interviewee sees the question", func() error { return interviewee.waitQuestion(ctx, question) }},
		{"interviewee reconnects", func() error {
			pid := interviewee.pid
			if err := interviewee.ws.CloseNow(); err != nil {
				return err
			}
			interviewee.connect(ctx, coreURL, realtimeURL, interviewID, intervieweeToken)
			reconnected = time.Now()
			if interviewee.pid != pid {
				return fmt.Errorf("rejoined as %s, want %s", interviewee.pid, pid)
			}
			return nil
		}},
		{"interviewee gets positions again", func() error {
			_, err := interviewee.waitFor(ctx, "space.state", nil)
			return err
		}},
		{"interviewee gets the question again", func() error { return interviewee.waitQuestion(ctx, question) }},
		{"interviewee still hears", func() error { return interviewee.waitHearing(ctx, interviewer.pid, reconnected) }},
		{"interviewer finishes", func() error {
			return interviewer.write(ctx, "interview.advanceStage", map[string]string{"expectedStage": "INTERVIEWING"})
		}},
		{"interviewer sees FINISHED", func() error { return interviewer.waitStage(ctx, "FINISHED") }},
		{"interviewee sees FINISHED", func() error { return interviewee.waitStage(ctx, "FINISHED") }},
		{"finishing stops the voice", func() error {
			// Packets already on the way arrive first.
			time.Sleep(300 * time.Millisecond)
			since := time.Now()
			time.Sleep(500 * time.Millisecond)
			return errors.Join(interviewer.silentSince(interviewee.pid, since), interviewee.silentSince(interviewer.pid, since))
		}},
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
	pid  string
	// msgs carries every message except voice.offer, which the read loop
	// answers itself.
	msgs chan envelope

	wsMu sync.Mutex
	ws   *websocket.Conn

	mu    sync.Mutex
	pc    *webrtc.PeerConnection
	mic   *webrtc.TrackLocalStaticRTP
	micOn bool
	// heard is when audio from each participant last arrived.
	heard map[string]time.Time
}

// loginAndReserve logs in as email with password, makes sure it has a
// reservation of role in roomID and returns the access token.
func loginAndReserve(ctx context.Context, t *testing.T, coreURL string, roomID int64, email, password, role string) string {
	t.Helper()
	token := login(ctx, t, coreURL, email, password)
	reserve(ctx, t, coreURL, token, roomID, role)
	return token
}

// login logs in as email with password and returns the access token.
func login(ctx context.Context, t *testing.T, coreURL, email, password string) string {
	t.Helper()
	var tokens struct {
		AccessToken string `json:"accessToken"`
	}
	doJSON(ctx, t, http.MethodPost, coreURL+"/api/v1/auth/login", "", map[string]string{"email": email, "password": password}, &tokens)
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
	id := createReservation(ctx, t, coreURL, token, roomID, role)
	t.Cleanup(func() {
		doJSON(context.WithoutCancel(ctx), t, http.MethodDelete, coreURL+"/api/v1/reservations/"+strconv.FormatInt(id, 10), token, nil, nil)
	})
}

// createReservation reserves a seat of role in roomID and returns the ID of the
// reservation.
func createReservation(ctx context.Context, t *testing.T, coreURL, token string, roomID int64, role string) int64 {
	t.Helper()
	var created struct {
		ID int64 `json:"id"`
	}
	doJSON(ctx, t, http.MethodPost, coreURL+"/api/v1/reservations", token, map[string]any{"roomId": roomID, "role": role}, &created)
	return created.ID
}

// joinRoom connects to realtime with a ticket for token and joins the room
// interviewID.
func joinRoom(ctx context.Context, t *testing.T, coreURL, realtimeURL, interviewID, email, token string) *stackClient {
	t.Helper()
	c := &stackClient{t: t, name: email, heard: make(map[string]time.Time)}
	t.Cleanup(c.close)
	c.connect(ctx, coreURL, realtimeURL, interviewID, token)
	return c
}

// connect opens a WebSocket with a new ticket and joins the room. It keeps the
// peer connection, so calling it again reconnects as the frontend does.
func (c *stackClient) connect(ctx context.Context, coreURL, realtimeURL, interviewID, token string) {
	c.t.Helper()
	var issued struct {
		Ticket string `json:"ticket"`
	}
	doJSON(ctx, c.t, http.MethodPost, coreURL+"/api/v1/auth/ws-ticket", token, nil, &issued)
	//nolint:bodyclose // coder/websocket: "You never need to close resp.Body yourself."
	ws, _, err := websocket.Dial(ctx, realtimeURL+"/ws?ticket="+url.QueryEscape(issued.Ticket), nil)
	if err != nil {
		c.t.Fatalf("%s: websocket.Dial() error = %v", c.name, err)
	}
	c.wsMu.Lock()
	c.ws = ws
	c.wsMu.Unlock()
	c.msgs = make(chan envelope, 64)
	go c.readLoop(ctx, ws, c.msgs)

	if err := c.write(ctx, "room.join", map[string]string{"interviewId": interviewID}); err != nil {
		c.t.Fatalf("%s: send room.join: %v", c.name, err)
	}
	p, err := c.waitFor(ctx, "room.joined", nil)
	if err != nil {
		c.t.Fatalf("%s: %v", c.name, err)
	}
	var joined struct {
		ParticipantID string `json:"participantId"`
	}
	if err := json.Unmarshal(p, &joined); err != nil {
		c.t.Fatalf("%s: unmarshal room.joined %s: %v", c.name, p, err)
	}
	c.pid = joined.ParticipantID
}

// completeMicCheck reports a passed microphone check, which is what core
// records as attendance.
func (c *stackClient) completeMicCheck(ctx context.Context) {
	c.t.Helper()
	if err := c.write(ctx, "room.completeMicCheck", nil); err != nil {
		c.t.Fatalf("%s: send room.completeMicCheck: %v", c.name, err)
	}
}

// readLoop hands every message but voice.offer to msgs and answers offers
// itself. It returns, closing msgs, when the connection closes or ctx ends.
func (c *stackClient) readLoop(ctx context.Context, ws *websocket.Conn, msgs chan<- envelope) {
	defer close(msgs)
	for {
		_, data, err := ws.Read(ctx)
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
		case msgs <- env:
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

type participantProfile struct {
	careerLevel      string
	intervieweeCount int
	interviewerCount int
}

// waitParticipantProfiles waits for a room.participants snapshot containing
// every participant in want and checks their avatar, careerLevel, and counts.
func (c *stackClient) waitParticipantProfiles(ctx context.Context, want map[string]participantProfile) error {
	_, err := c.waitFor(ctx, "room.participants", func(p jsontext.Value) (bool, error) {
		var msg struct {
			Participants []struct {
				ParticipantID    string `json:"participantId"`
				Avatar           string `json:"avatar"`
				CareerLevel      string `json:"careerLevel"`
				IntervieweeCount int    `json:"intervieweeCount"`
				InterviewerCount int    `json:"interviewerCount"`
			} `json:"participants"`
		}
		if err := json.Unmarshal(p, &msg); err != nil {
			return false, fmt.Errorf("unmarshal room.participants %s: %w", p, err)
		}
		if len(msg.Participants) < len(want) {
			return false, nil
		}
		seen := make(map[string]bool, len(msg.Participants))
		for _, got := range msg.Participants {
			w, ok := want[got.ParticipantID]
			if !ok {
				continue
			}
			seen[got.ParticipantID] = true
			if got.Avatar != "1" && got.Avatar != "2" {
				return false, fmt.Errorf("participant %s avatar = %q, want 1 or 2", got.ParticipantID, got.Avatar)
			}
			if got.CareerLevel != w.careerLevel || got.IntervieweeCount != w.intervieweeCount || got.InterviewerCount != w.interviewerCount {
				return false, fmt.Errorf("participant %s profile = (%q, %d, %d), want (%q, %d, %d)",
					got.ParticipantID, got.CareerLevel, got.IntervieweeCount, got.InterviewerCount,
					w.careerLevel, w.intervieweeCount, w.interviewerCount)
			}
		}
		return len(seen) == len(want), nil
	})
	return err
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

// waitMoved waits for the avatar of participant pid to move.
func (c *stackClient) waitMoved(ctx context.Context, pid string) error {
	_, err := c.waitFor(ctx, "space.moved", func(p jsontext.Value) (bool, error) {
		var m struct {
			ParticipantID string `json:"participantId"`
		}
		if err := json.Unmarshal(p, &m); err != nil {
			return false, fmt.Errorf("unmarshal space.moved %s: %w", p, err)
		}
		return m.ParticipantID == pid, nil
	})
	return err
}

// waitQuestion waits for an interview.state whose current question is text.
func (c *stackClient) waitQuestion(ctx context.Context, text string) error {
	_, err := c.waitQuestionID(ctx, text)
	return err
}

// waitQuestionID waits for an interview.state whose current question matches
// text and returns its server-assigned questionId.
func (c *stackClient) waitQuestionID(ctx context.Context, text string) (string, error) {
	var questionID string
	_, err := c.waitFor(ctx, "interview.state", func(p jsontext.Value) (bool, error) {
		var s struct {
			CurrentQuestion struct {
				QuestionID string `json:"questionId"`
				Text       string `json:"text"`
			} `json:"currentQuestion"`
		}
		if err := json.Unmarshal(p, &s); err != nil {
			return false, fmt.Errorf("unmarshal interview.state %s: %w", p, err)
		}
		if s.CurrentQuestion.Text != text {
			return false, nil
		}
		questionID = s.CurrentQuestion.QuestionID
		return true, nil
	})
	return questionID, err
}

func (c *stackClient) write(ctx context.Context, typ string, payload any) error {
	data, err := json.Marshal(struct {
		Type    string `json:"type"`
		Payload any    `json:"payload,omitempty"`
	}{typ, payload})
	if err != nil {
		return err
	}
	c.wsMu.Lock()
	ws := c.ws
	c.wsMu.Unlock()
	return ws.Write(ctx, websocket.MessageText, data)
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
			_ = c.write(ctx, "voice.candidate", cand.ToJSON())
		}
	})
	pc.OnTrack(func(remote *webrtc.TrackRemote, _ *webrtc.RTPReceiver) {
		for {
			if _, _, err := remote.ReadRTP(); err != nil {
				return
			}
			c.mu.Lock()
			c.heard[remote.StreamID()] = time.Now()
			c.mu.Unlock()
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

// sessionDescription is the payload of voice.offer and voice.answer.
type sessionDescription struct {
	SDP     string `json:"sdp"`
	OfferID int    `json:"offerId"`
}

// answer applies a voice.offer, adds the microphone on the first offer and
// sends voice.answer. It runs on the read loop, so it reports failures with
// Errorf.
func (c *stackClient) answer(ctx context.Context, payload jsontext.Value) {
	var offer sessionDescription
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
	if err := c.write(ctx, "voice.answer", sessionDescription{SDP: answer.SDP, OfferID: offer.OfferID}); err != nil {
		c.t.Errorf("%s: send voice.answer: %v", c.name, err)
	}
}

// waitConnected waits for the peer connection to connect.
func (c *stackClient) waitConnected(ctx context.Context) error {
	return c.poll(ctx, "voice to connect", func() bool {
		return c.pc.ConnectionState() == webrtc.PeerConnectionStateConnected
	})
}

// poll waits until done, which runs with c.mu held, reports true.
func (c *stackClient) poll(ctx context.Context, what string, done func() bool) error {
	timeout := time.After(15 * time.Second)
	for {
		c.mu.Lock()
		ok := done()
		c.mu.Unlock()
		if ok {
			return nil
		}
		select {
		case <-time.After(20 * time.Millisecond):
		case <-timeout:
			return fmt.Errorf("timed out waiting for %s", what)
		case <-ctx.Done():
			return fmt.Errorf("waiting for %s: %w", what, ctx.Err())
		}
	}
}

// silentSince reports an error if audio from participant pid arrived after
// since.
func (c *stackClient) silentSince(pid string, since time.Time) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.heard[pid].After(since) {
		return fmt.Errorf("%s heard %s, want silence", c.name, pid)
	}
	return nil
}

// waitHearing waits for audio from participant pid that arrives after since
// and logs whether the connection runs over UDP or ICE-TCP.
func (c *stackClient) waitHearing(ctx context.Context, pid string, since time.Time) error {
	if err := c.poll(ctx, "audio from "+pid, func() bool { return c.heard[pid].After(since) }); err != nil {
		return err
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
	c.wsMu.Lock()
	defer c.wsMu.Unlock()
	if c.ws != nil {
		// Best-effort close during test cleanup.
		_ = c.ws.CloseNow()
	}
}
