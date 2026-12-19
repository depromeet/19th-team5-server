package room_test

import (
	"context"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"fmt"
	"log/slog"
	"net"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/interview"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/room"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/space"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/voice/media/pion"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/voice/protocol"
	"github.com/depromeet/19th-team5-server/services/realtime/internal/voice/signaling"
	"github.com/google/go-cmp/cmp"
	"github.com/pion/rtp"
	"github.com/pion/webrtc/v4"
)

type mapVerifier map[string]string

func (v mapVerifier) Verify(_ context.Context, ticket string) (string, error) {
	id, ok := v[ticket]
	if !ok {
		return "", errors.New("invalid ticket")
	}
	return id, nil
}

type staticStore []room.Member

func (s staticStore) Reservation(_ context.Context, _ string) (room.Reservation, error) {
	return room.Reservation{Members: s}, nil
}

type wsParticipant struct {
	ParticipantID string     `json:"participantId"`
	Nickname      string     `json:"nickname"`
	Role          room.Role  `json:"role"`
	Avatar        string     `json:"avatar"`
	State         room.State `json:"state"`
	Ready         bool       `json:"ready"`
}

type wsVoiceClient struct {
	t      *testing.T
	ticket string
	wsURL  string

	mu           sync.Mutex
	ws           *websocket.Conn
	pid          string
	participants []wsParticipant
	stage        string
	cancelReason string
	pc           *webrtc.PeerConnection
	mic          *webrtc.TrackLocalStaticRTP
	micOn        bool
	stop         chan struct{}
	heard        map[string]time.Time
	wg           sync.WaitGroup
}

func newWSVoiceClient(t *testing.T, baseURL, ticket string) *wsVoiceClient {
	return &wsVoiceClient{
		t:      t,
		ticket: ticket,
		wsURL:  "ws" + strings.TrimPrefix(baseURL, "http") + "/ws?ticket=" + ticket,
		heard:  make(map[string]time.Time),
	}
}

func (c *wsVoiceClient) connectAndJoinRoom(ctx context.Context, interviewID string) (string, error) {
	ws, resp, err := websocket.Dial(ctx, c.wsURL, nil)
	if resp != nil && resp.Body != nil {
		// The handshake response body is unused; Close only releases it.
		_ = resp.Body.Close()
	}
	if err != nil {
		return "", err
	}
	c.mu.Lock()
	c.ws = ws
	c.mu.Unlock()

	if err := c.sendJSON(ctx, "room.join", map[string]string{"interviewId": interviewID}); err != nil {
		return "", err
	}
	joinedCh := make(chan string, 1)
	c.wg.Go(func() {
		c.readLoop(ctx, ws, joinedCh)
	})

	select {
	case pid := <-joinedCh:
		c.mu.Lock()
		c.pid = pid
		c.mu.Unlock()
		return pid, nil
	case <-time.After(5 * time.Second):
		return "", errors.New("timed out waiting for room.joined")
	}
}

func (c *wsVoiceClient) joinVoice(ctx context.Context) error {
	var s webrtc.SettingEngine
	s.SetIncludeLoopbackCandidate(true)
	pc, err := webrtc.NewAPI(webrtc.WithSettingEngine(s)).NewPeerConnection(webrtc.Configuration{})
	if err != nil {
		return err
	}
	mic, err := webrtc.NewTrackLocalStaticRTP(webrtc.RTPCodecCapability{MimeType: webrtc.MimeTypeOpus}, "mic", c.ticket)
	if err != nil {
		// Creating the track failed; this only releases the peer connection.
		_ = pc.Close()
		return err
	}
	pc.OnICECandidate(func(cand *webrtc.ICECandidate) {
		if cand != nil {
			// A lost candidate shows up as a failed connection, which the test checks.
			_ = c.sendJSON(ctx, "voice.candidate", protocol.Candidate(cand.ToJSON()))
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

	stop := make(chan struct{})
	c.wg.Go(func() {
		ticker := time.NewTicker(20 * time.Millisecond)
		defer ticker.Stop()
		p := &rtp.Packet{Version: 2, Payload: []byte{0xf8, 0xff, 0xfe}}
		for {
			select {
			case <-stop:
				return
			case <-ticker.C:
				p.SequenceNumber++
				p.Timestamp += 960
				// A dropped packet shows up as missing audio, which the test checks.
				_ = mic.WriteRTP(p)
			}
		}
	})

	c.mu.Lock()
	c.pc, c.mic, c.micOn, c.stop = pc, mic, false, stop
	c.mu.Unlock()
	return c.sendJSON(ctx, "voice.join", nil)
}

func (c *wsVoiceClient) readLoop(ctx context.Context, ws *websocket.Conn, joinedCh chan<- string) {
	var sentJoined bool
	for {
		_, data, err := ws.Read(ctx)
		if err != nil {
			return
		}
		var env struct {
			Type    string         `json:"type"`
			Payload jsontext.Value `json:"payload"`
		}
		if err := json.Unmarshal(data, &env); err != nil {
			continue
		}
		switch env.Type {
		case "room.joined":
			var p struct {
				ParticipantID string `json:"participantId"`
			}
			if err := json.Unmarshal(env.Payload, &p); err == nil && !sentJoined {
				sentJoined = true
				joinedCh <- p.ParticipantID
			}
		case "room.participants":
			var p struct {
				Participants []wsParticipant `json:"participants"`
			}
			if err := json.Unmarshal(env.Payload, &p); err != nil {
				continue
			}
			c.mu.Lock()
			c.participants = p.Participants
			c.mu.Unlock()
		case "voice.offer":
			c.handleOffer(ctx, env.Payload)
		case "interview.state":
			var p struct {
				Stage        string `json:"stage"`
				CancelReason string `json:"cancelReason"`
			}
			if err := json.Unmarshal(env.Payload, &p); err != nil {
				continue
			}
			c.mu.Lock()
			c.stage = p.Stage
			c.cancelReason = p.CancelReason
			c.mu.Unlock()
		}
	}
}

func (c *wsVoiceClient) handleOffer(ctx context.Context, payload jsontext.Value) {
	var offer protocol.Offer
	if err := json.Unmarshal(payload, &offer); err != nil {
		return
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.pc == nil {
		return
	}
	if err := c.pc.SetRemoteDescription(webrtc.SessionDescription{Type: webrtc.SDPTypeOffer, SDP: offer.SDP}); err != nil {
		c.t.Errorf("%s: SetRemoteDescription failed: %v", c.ticket, err)
		return
	}
	if !c.micOn {
		if _, err := c.pc.AddTrack(c.mic); err != nil {
			c.t.Errorf("%s: AddTrack failed: %v", c.ticket, err)
			return
		}
		c.micOn = true
	}
	answer, err := c.pc.CreateAnswer(nil)
	if err != nil {
		c.t.Errorf("%s: CreateAnswer failed: %v", c.ticket, err)
		return
	}
	if err := c.pc.SetLocalDescription(answer); err != nil {
		c.t.Errorf("%s: SetLocalDescription failed: %v", c.ticket, err)
		return
	}
	// A lost answer shows up as a failed connection, which the test checks.
	_ = c.sendJSONLocked(ctx, "voice.answer", protocol.Answer{SDP: answer.SDP, OfferID: offer.OfferID})
}

func (c *wsVoiceClient) sendJSON(ctx context.Context, typ string, payload any) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.sendJSONLocked(ctx, typ, payload)
}

func (c *wsVoiceClient) sendJSONLocked(ctx context.Context, typ string, payload any) error {
	if c.ws == nil {
		return errors.New("websocket not connected")
	}
	data, err := json.Marshal(struct {
		Type    string `json:"type"`
		Payload any    `json:"payload"`
	}{typ, payload})
	if err != nil {
		return err
	}
	return c.ws.Write(ctx, websocket.MessageText, data)
}

func (c *wsVoiceClient) waitParticipants(want []wsParticipant) error {
	deadline := time.Now().Add(5 * time.Second)
	for {
		c.mu.Lock()
		got := c.participants
		c.mu.Unlock()
		if cmp.Equal(want, got) {
			return nil
		}
		if time.Now().After(deadline) {
			return fmt.Errorf("%s participants diff (-want +got):\n%s", c.ticket, cmp.Diff(want, got))
		}
		time.Sleep(10 * time.Millisecond)
	}
}

func (c *wsVoiceClient) waitHearing(streamID string, since time.Time) error {
	deadline := time.Now().Add(15 * time.Second)
	for {
		c.mu.Lock()
		heardAt := c.heard[streamID]
		c.mu.Unlock()
		if heardAt.After(since) {
			return nil
		}
		if time.Now().After(deadline) {
			return fmt.Errorf("%s did not hear %s", c.ticket, streamID)
		}
		time.Sleep(10 * time.Millisecond)
	}
}

func (c *wsVoiceClient) close() {
	c.mu.Lock()
	if c.stop != nil {
		close(c.stop)
		c.stop = nil
	}
	if c.pc != nil {
		// Best-effort close during test cleanup.
		_ = c.pc.Close()
		c.pc = nil
	}
	if c.ws != nil {
		// Best-effort close during test cleanup.
		_ = c.ws.CloseNow()
		c.ws = nil
	}
	c.mu.Unlock()
	c.wg.Wait()
}

func dialWS(ctx context.Context, t *testing.T, baseURL, ticket string) *websocket.Conn {
	t.Helper()
	wsURL := "ws" + strings.TrimPrefix(baseURL, "http") + "/ws?ticket=" + ticket
	ws, resp, err := websocket.Dial(ctx, wsURL, nil)
	if resp != nil && resp.Body != nil {
		// Best-effort close of the upgrade response body.
		_ = resp.Body.Close()
	}
	if err != nil {
		t.Fatalf("dial %s: %v", ticket, err)
	}
	t.Cleanup(func() {
		// Best-effort socket close during test cleanup.
		_ = ws.CloseNow()
	})
	return ws
}

// readType reads from ws until a message of wantType arrives and returns its
// payload.
func readType(ctx context.Context, t *testing.T, ws *websocket.Conn, wantType string) jsontext.Value {
	t.Helper()
	readCtx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	for {
		_, data, err := ws.Read(readCtx)
		if err != nil {
			t.Fatalf("read waiting for %s: %v", wantType, err)
		}
		var env struct {
			Type    string         `json:"type"`
			Payload jsontext.Value `json:"payload"`
		}
		if err := json.Unmarshal(data, &env); err != nil {
			t.Fatalf("unmarshal %q: %v", data, err)
		}
		if env.Type == wantType {
			return env.Payload
		}
	}
}

func TestRoomAndVoiceOverWebSocket(t *testing.T) {
	ctx := t.Context()

	var lc net.ListenConfig
	udp, err := lc.ListenPacket(ctx, "udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("ListenPacket() failed: %v", err)
	}
	tcp, err := lc.Listen(ctx, "tcp4", "127.0.0.1:0")
	if err != nil {
		if closeErr := udp.Close(); closeErr != nil {
			t.Errorf("udp.Close() failed: %v", closeErr)
		}
		t.Fatalf("Listen() failed: %v", err)
	}
	driver := pion.NewDriver(udp, tcp, pion.Options{})
	t.Cleanup(func() {
		t.Helper()
		if err := driver.Close(); err != nil {
			t.Errorf("Driver.Close() failed: %v", err)
		}
	})

	voiceSrv := signaling.NewServer(driver, slog.New(slog.DiscardHandler))
	roomSrv := room.NewServer(
		mapVerifier{"t1": "m1", "t2": "m2"},
		staticStore{
			{MemberID: "m1", Nickname: "Alice", Role: room.RoleInterviewer, Avatar: "boy"},
			{MemberID: "m2", Nickname: "Bob", Role: room.RoleInterviewee, Avatar: "girl"},
		},
		room.Options{
			Logger: slog.New(slog.DiscardHandler),
			NewVoiceRoom: func(send func(ctx context.Context, participantID string, msg []byte)) room.VoiceRoom {
				return voiceSrv.NewRoom(send)
			},
		},
	)
	ts := httptest.NewServer(roomSrv)
	t.Cleanup(func() {
		t.Helper()
		// Best-effort server shutdown during test cleanup.
		_ = roomSrv.Shutdown(context.WithoutCancel(ctx))
		ts.Close()
	})

	c1 := newWSVoiceClient(t, ts.URL, "t1")
	c2 := newWSVoiceClient(t, ts.URL, "t2")
	t.Cleanup(func() {
		t.Helper()
		c1.close()
		c2.close()
	})

	pid1, err := c1.connectAndJoinRoom(ctx, "interview-1")
	if err != nil {
		t.Fatalf("c1 join room failed: %v", err)
	}
	pid2, err := c2.connectAndJoinRoom(ctx, "interview-1")
	if err != nil {
		t.Fatalf("c2 join room failed: %v", err)
	}

	if err := c1.sendJSON(ctx, "room.setReady", map[string]bool{"ready": true}); err != nil {
		t.Fatalf("c1 send room.setReady failed: %v", err)
	}
	wantParticipants := []wsParticipant{
		{ParticipantID: pid1, Nickname: "Alice", Role: room.RoleInterviewer, Avatar: "boy", State: room.StateConnected, Ready: true},
		{ParticipantID: pid2, Nickname: "Bob", Role: room.RoleInterviewee, Avatar: "girl", State: room.StateConnected, Ready: false},
	}
	if err := c2.waitParticipants(wantParticipants); err != nil {
		t.Fatalf("c2 waitParticipants: %v", err)
	}

	start := time.Now()
	if err := c1.joinVoice(ctx); err != nil {
		t.Fatalf("c1 join voice failed: %v", err)
	}
	if err := c2.joinVoice(ctx); err != nil {
		t.Fatalf("c2 join voice failed: %v", err)
	}

	if err := c1.waitHearing(pid2, start); err != nil {
		t.Fatalf("c1 waitHearing(%s): %v", pid2, err)
	}
	if err := c2.waitHearing(pid1, start); err != nil {
		t.Fatalf("c2 waitHearing(%s): %v", pid1, err)
	}
}

func TestSpaceSyncOverWebSocket(t *testing.T) {
	ctx := t.Context()

	roomSrv := room.NewServer(
		mapVerifier{"t1": "m1", "t2": "m2"},
		staticStore{
			{MemberID: "m1", Nickname: "Alice", Role: room.RoleInterviewer, Avatar: "boy"},
			{MemberID: "m2", Nickname: "Bob", Role: room.RoleInterviewee, Avatar: "girl"},
		},
		room.Options{
			Logger: slog.New(slog.DiscardHandler),
			NewSpaceRoom: func(send func(ctx context.Context, participantID string, msg []byte)) room.SpaceRoom {
				return space.NewRoom(send)
			},
		},
	)
	ts := httptest.NewServer(roomSrv)
	t.Cleanup(func() {
		// Best-effort server shutdown during test cleanup.
		_ = roomSrv.Shutdown(context.WithoutCancel(ctx))
		ts.Close()
	})

	type spaceAvatar struct {
		ParticipantID string  `json:"participantId"`
		X             float64 `json:"x"`
		Z             float64 `json:"z"`
		YawRad        float64 `json:"yawRad"`
		Pose          string  `json:"pose"`
	}
	type spaceState struct {
		Avatars []spaceAvatar `json:"avatars"`
	}

	ws1 := dialWS(ctx, t, ts.URL, "t1")
	if err := ws1.Write(ctx, websocket.MessageText, []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`)); err != nil {
		t.Fatalf("ws1 room.join: %v", err)
	}
	var gotState spaceState
	if err := json.Unmarshal(readType(ctx, t, ws1, "space.state"), &gotState); err != nil {
		t.Fatalf("unmarshal ws1 space.state: %v", err)
	}
	if diff := cmp.Diff(spaceState{Avatars: []spaceAvatar{}}, gotState); diff != "" {
		t.Fatalf("ws1 initial space.state diff (-want +got):\n%s", diff)
	}

	if err := ws1.Write(ctx, websocket.MessageText, []byte(`{"type":"space.move","payload":{"x":2.5,"z":-1,"yawRad":1.5,"pose":"STAND"}}`)); err != nil {
		t.Fatalf("ws1 space.move: %v", err)
	}

	ws2 := dialWS(ctx, t, ts.URL, "t2")
	if err := ws2.Write(ctx, websocket.MessageText, []byte(`{"type":"room.join","payload":{"interviewId":"i1"}}`)); err != nil {
		t.Fatalf("ws2 room.join: %v", err)
	}
	gotState = spaceState{}
	if err := json.Unmarshal(readType(ctx, t, ws2, "space.state"), &gotState); err != nil {
		t.Fatalf("unmarshal ws2 space.state: %v", err)
	}
	wantState := spaceState{
		Avatars: []spaceAvatar{{ParticipantID: "p1", X: 2.5, Z: -1, YawRad: 1.5, Pose: "STAND"}},
	}
	if diff := cmp.Diff(wantState, gotState); diff != "" {
		t.Fatalf("ws2 space.state diff (-want +got):\n%s", diff)
	}

	if err := ws2.Write(ctx, websocket.MessageText, []byte(`{"type":"space.move","payload":{"x":-3,"z":4,"yawRad":0,"pose":"SIT"}}`)); err != nil {
		t.Fatalf("ws2 space.move: %v", err)
	}
	var gotMoved spaceAvatar
	if err := json.Unmarshal(readType(ctx, t, ws1, "space.moved"), &gotMoved); err != nil {
		t.Fatalf("unmarshal ws1 space.moved: %v", err)
	}
	wantMoved := spaceAvatar{ParticipantID: "p2", X: -3, Z: 4, YawRad: 0, Pose: "SIT"}
	if diff := cmp.Diff(wantMoved, gotMoved); diff != "" {
		t.Errorf("ws1 space.moved diff (-want +got):\n%s", diff)
	}
}

func TestInterviewStageOverWebSocket(t *testing.T) {
	ctx := t.Context()

	roomSrv := room.NewServer(
		mapVerifier{"t1": "m1", "t2": "m2"},
		staticStore{
			{MemberID: "m1", Nickname: "Alice", Role: room.RoleInterviewer, Avatar: "boy"},
			{MemberID: "m2", Nickname: "Bob", Role: room.RoleInterviewee, Avatar: "girl"},
		},
		room.Options{
			Logger: slog.New(slog.DiscardHandler),
			NewInterviewRoom: func(send func(ctx context.Context, participantID string, msg []byte), onStageChange func(ctx context.Context, stage string), _ string, _ room.Reservation) room.InterviewRoom {
				return interview.NewRoom(send, interview.Options{
					Schedule: interview.Schedule{
						StartTime: time.Now(),
						Duration:  3 * time.Hour,
					},
					ExpectedInterviewees: 1,
					OnStageChange:        onStageChange,
				})
			},
		},
	)
	ts := httptest.NewServer(roomSrv)
	t.Cleanup(func() {
		// Best-effort server shutdown during test cleanup.
		_ = roomSrv.Shutdown(context.WithoutCancel(ctx))
		ts.Close()
	})

	type interviewState struct {
		Stage                string   `json:"stage"`
		SeatedParticipantIDs []string `json:"seatedParticipantIds"`
		AutoSeated           bool     `json:"autoSeated"`
	}
	readState := func(ws *websocket.Conn) interviewState {
		t.Helper()
		var got interviewState
		if err := json.Unmarshal(readType(ctx, t, ws, "interview.state"), &got); err != nil {
			t.Fatalf("unmarshal interview.state: %v", err)
		}
		return got
	}
	write := func(ws *websocket.Conn, msg string) {
		t.Helper()
		if err := ws.Write(ctx, websocket.MessageText, []byte(msg)); err != nil {
			t.Fatalf("write %s: %v", msg, err)
		}
	}
	joinMsg := `{"type":"room.join","payload":{"interviewId":"i1"}}`

	ws1 := dialWS(ctx, t, ts.URL, "t1")
	write(ws1, joinMsg)
	if diff := cmp.Diff(interviewState{Stage: "SEATING", SeatedParticipantIDs: []string{"p1"}}, readState(ws1)); diff != "" {
		t.Errorf("ws1 interview.state diff (-want +got):\n%s", diff)
	}

	ws2 := dialWS(ctx, t, ts.URL, "t2")
	write(ws2, joinMsg)
	if diff := cmp.Diff(interviewState{Stage: "SEATING", SeatedParticipantIDs: []string{"p1"}}, readState(ws2)); diff != "" {
		t.Fatalf("ws2 interview.state diff (-want +got):\n%s", diff)
	}

	write(ws2, `{"type":"interview.sit"}`)
	interviewing := interviewState{Stage: "INTERVIEWING", SeatedParticipantIDs: []string{"p1", "p2"}}
	if diff := cmp.Diff(interviewing, readState(ws1)); diff != "" {
		t.Errorf("ws1 interview.state diff (-want +got):\n%s", diff)
	}
	if diff := cmp.Diff(interviewing, readState(ws2)); diff != "" {
		t.Errorf("ws2 interview.state diff (-want +got):\n%s", diff)
	}

}

func (c *wsVoiceClient) heardSince(streamID string, since time.Time) bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.heard[streamID].After(since)
}

func (c *wsVoiceClient) waitStage(want string) error {
	deadline := time.Now().Add(5 * time.Second)
	for {
		c.mu.Lock()
		got := c.stage
		c.mu.Unlock()
		if got == want {
			return nil
		}
		if time.Now().After(deadline) {
			return fmt.Errorf("%s stage = %q, want %q", c.ticket, got, want)
		}
		time.Sleep(10 * time.Millisecond)
	}
}

func TestVoiceWaitingSeatingAndFinishOverWebSocket(t *testing.T) {
	ctx := t.Context()

	var lc net.ListenConfig
	udp, err := lc.ListenPacket(ctx, "udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("ListenPacket() failed: %v", err)
	}
	tcp, err := lc.Listen(ctx, "tcp4", "127.0.0.1:0")
	if err != nil {
		if closeErr := udp.Close(); closeErr != nil {
			t.Errorf("udp.Close() failed: %v", closeErr)
		}
		t.Fatalf("Listen() failed: %v", err)
	}
	driver := pion.NewDriver(udp, tcp, pion.Options{})
	t.Cleanup(func() {
		t.Helper()
		if err := driver.Close(); err != nil {
			t.Errorf("Driver.Close() failed: %v", err)
		}
	})

	voiceSrv := signaling.NewServer(driver, slog.New(slog.DiscardHandler))
	roomSrv := room.NewServer(
		mapVerifier{"t1": "m1", "t2": "m2", "t3": "m3"},
		staticStore{
			{MemberID: "m1", Nickname: "I1", Role: room.RoleInterviewer, Avatar: "1"},
			{MemberID: "m2", Nickname: "I2", Role: room.RoleInterviewer, Avatar: "2"},
			{MemberID: "m3", Nickname: "E1", Role: room.RoleInterviewee, Avatar: "1"},
		},
		room.Options{
			Logger: slog.New(slog.DiscardHandler),
			NewVoiceRoom: func(send func(ctx context.Context, participantID string, msg []byte)) room.VoiceRoom {
				return voiceSrv.NewRoom(send)
			},
			NewInterviewRoom: func(send func(ctx context.Context, participantID string, msg []byte), onStageChange func(ctx context.Context, stage string), _ string, _ room.Reservation) room.InterviewRoom {
				return interview.NewRoom(send, interview.Options{
					Schedule: interview.Schedule{
						StartTime: time.Now().Add(time.Hour),
						Duration:  30 * time.Minute,
					},
					ExpectedInterviewees: 1,
					ManualStart:          true,
					OnStageChange:        onStageChange,
				})
			},
		},
	)
	ts := httptest.NewServer(roomSrv)
	t.Cleanup(func() {
		t.Helper()
		// Best-effort server shutdown during test cleanup.
		_ = roomSrv.Shutdown(context.WithoutCancel(ctx))
		ts.Close()
	})

	c1 := newWSVoiceClient(t, ts.URL, "t1")
	c2 := newWSVoiceClient(t, ts.URL, "t2")
	c3 := newWSVoiceClient(t, ts.URL, "t3")
	t.Cleanup(func() {
		t.Helper()
		c1.close()
		c2.close()
		c3.close()
	})

	pid1, err := c1.connectAndJoinRoom(ctx, "interview-1")
	if err != nil {
		t.Fatalf("c1 join room failed: %v", err)
	}
	pid2, err := c2.connectAndJoinRoom(ctx, "interview-1")
	if err != nil {
		t.Fatalf("c2 join room failed: %v", err)
	}
	pid3, err := c3.connectAndJoinRoom(ctx, "interview-1")
	if err != nil {
		t.Fatalf("c3 join room failed: %v", err)
	}

	start := time.Now()
	for _, c := range []*wsVoiceClient{c1, c2, c3} {
		if err := c.joinVoice(ctx); err != nil {
			t.Fatalf("%s join voice failed: %v", c.ticket, err)
		}
	}
	// In WAITING, interviewers hear each other while the interviewee is isolated.
	if err := c1.waitHearing(pid2, start); err != nil {
		t.Fatalf("WAITING c1 waitHearing(%s): %v", pid2, err)
	}
	if err := c2.waitHearing(pid1, start); err != nil {
		t.Fatalf("WAITING c2 waitHearing(%s): %v", pid1, err)
	}
	time.Sleep(200 * time.Millisecond)
	if c3.heardSince(pid1, start) || c3.heardSince(pid2, start) {
		t.Error("during WAITING, interviewee heard an interviewer")
	}
	if c1.heardSince(pid3, start) || c2.heardSince(pid3, start) {
		t.Error("during WAITING, an interviewer heard the interviewee")
	}

	// Advancing to SEATING expands voice to the whole room.
	seatingAt := time.Now()
	if err := c1.sendJSON(ctx, "interview.advanceStage", map[string]string{"expectedStage": "WAITING"}); err != nil {
		t.Fatalf("advanceStage WAITING failed: %v", err)
	}
	if err := c3.waitHearing(pid1, seatingAt); err != nil {
		t.Fatalf("SEATING c3 waitHearing(%s): %v", pid1, err)
	}
	if err := c1.waitHearing(pid3, seatingAt); err != nil {
		t.Fatalf("SEATING c1 waitHearing(%s): %v", pid3, err)
	}

	// Sit to enter INTERVIEWING, then end early to enter FINISHED.
	if err := c3.sendJSON(ctx, "interview.sit", nil); err != nil {
		t.Fatalf("interview.sit failed: %v", err)
	}
	if err := c1.waitStage("INTERVIEWING"); err != nil {
		t.Fatalf("c1 waitStage(INTERVIEWING): %v", err)
	}
	if err := c1.sendJSON(ctx, "interview.advanceStage", map[string]string{"expectedStage": "INTERVIEWING"}); err != nil {
		t.Fatalf("advanceStage INTERVIEWING failed: %v", err)
	}
	if err := c1.waitStage("FINISHED"); err != nil {
		t.Fatalf("c1 waitStage(FINISHED): %v", err)
	}
	// Wait for in-flight RTP packets to drain, then confirm voice stopped.
	time.Sleep(300 * time.Millisecond)
	finishedAt := time.Now()
	time.Sleep(200 * time.Millisecond)
	if c1.heardSince(pid2, finishedAt) || c3.heardSince(pid1, finishedAt) {
		t.Error("after FINISHED, audio packets continued to arrive")
	}

	// WebSocket stays open after FINISHED.
	if err := c1.sendJSON(ctx, "room.setReady", map[string]bool{"ready": true}); err != nil {
		t.Fatalf("room.setReady after FINISHED failed: %v", err)
	}
	wantParticipants := []wsParticipant{
		{ParticipantID: pid1, Nickname: "I1", Role: room.RoleInterviewer, Avatar: "1", State: room.StateConnected, Ready: true},
		{ParticipantID: pid2, Nickname: "I2", Role: room.RoleInterviewer, Avatar: "2", State: room.StateConnected, Ready: false},
		{ParticipantID: pid3, Nickname: "E1", Role: room.RoleInterviewee, Avatar: "1", State: room.StateConnected, Ready: false},
	}
	if err := c3.waitParticipants(wantParticipants); err != nil {
		t.Fatalf("after FINISHED, WebSocket did not stay open: %v", err)
	}
}

func TestRoomNoShowCancelClosesVoice(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
	defer cancel()

	var lc net.ListenConfig
	udp, err := lc.ListenPacket(ctx, "udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("ListenPacket() failed: %v", err)
	}
	tcp, err := lc.Listen(ctx, "tcp4", "127.0.0.1:0")
	if err != nil {
		if closeErr := udp.Close(); closeErr != nil {
			t.Errorf("udp.Close() failed: %v", closeErr)
		}
		t.Fatalf("Listen() failed: %v", err)
	}
	driver := pion.NewDriver(udp, tcp, pion.Options{})
	t.Cleanup(func() {
		t.Helper()
		if err := driver.Close(); err != nil {
			t.Errorf("Driver.Close() failed: %v", err)
		}
	})

	open := time.Now().Add(-10*time.Minute + 600*time.Millisecond)
	start := time.Now().Add(time.Hour)
	voiceSrv := signaling.NewServer(driver, slog.New(slog.DiscardHandler))
	roomSrv := room.NewServer(
		mapVerifier{"t1": "m1", "t2": "m2"},
		staticStore{
			{MemberID: "m1", Nickname: "I1", Role: room.RoleInterviewer, Avatar: "1"},
			{MemberID: "m2", Nickname: "E1", Role: room.RoleInterviewee, Avatar: "1"},
		},
		room.Options{
			Logger: slog.New(slog.DiscardHandler),
			NewVoiceRoom: func(send func(ctx context.Context, participantID string, msg []byte)) room.VoiceRoom {
				return voiceSrv.NewRoom(send)
			},
			NewInterviewRoom: func(send func(ctx context.Context, participantID string, msg []byte), onStageChange func(ctx context.Context, stage string), _ string, _ room.Reservation) room.InterviewRoom {
				return interview.NewRoom(send, interview.Options{
					Schedule: interview.Schedule{
						WaitingRoomOpenTime: open,
						StartTime:           start,
						Duration:            30 * time.Minute,
					},
					ExpectedInterviewees: 1,
					OnStageChange:        onStageChange,
				})
			},
		},
	)
	ts := httptest.NewServer(roomSrv)
	t.Cleanup(func() {
		t.Helper()
		// Best-effort server shutdown during test cleanup.
		_ = roomSrv.Shutdown(context.WithoutCancel(ctx))
		ts.Close()
	})

	c1 := newWSVoiceClient(t, ts.URL, "t1")
	c2 := newWSVoiceClient(t, ts.URL, "t2")
	t.Cleanup(func() {
		t.Helper()
		c1.close()
		c2.close()
	})

	if _, err := c1.connectAndJoinRoom(ctx, "interview-noshow"); err != nil {
		t.Fatalf("c1 join room failed: %v", err)
	}
	if _, err := c2.connectAndJoinRoom(ctx, "interview-noshow"); err != nil {
		t.Fatalf("c2 join room failed: %v", err)
	}
	if err := c1.joinVoice(ctx); err != nil {
		t.Fatalf("c1 join voice failed: %v", err)
	}

	// 1:1 attendance triggers CANCELED at open + 10m and closes voice immediately.
	if err := c1.waitStage("CANCELED"); err != nil {
		t.Fatalf("c1 waitStage(CANCELED): %v", err)
	}
	if err := c2.waitStage("CANCELED"); err != nil {
		t.Fatalf("c2 waitStage(CANCELED): %v", err)
	}
}

type integrationDropoutReporter struct {
	mu      sync.Mutex
	members []string
}

func (r *integrationDropoutReporter) ReportDropout(_ context.Context, _, memberID string, _ time.Time) error {
	r.mu.Lock()
	r.members = append(r.members, memberID)
	r.mu.Unlock()
	return nil
}

func (r *integrationDropoutReporter) snapshot() []string {
	r.mu.Lock()
	defer r.mu.Unlock()
	out := make([]string, len(r.members))
	copy(out, r.members)
	return out
}

func TestRoomDropoutRoleEmptyCancelsAndClosesVoice(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 20*time.Second)
	defer cancel()

	var lc net.ListenConfig
	udp, err := lc.ListenPacket(ctx, "udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("ListenPacket() failed: %v", err)
	}
	tcp, err := lc.Listen(ctx, "tcp4", "127.0.0.1:0")
	if err != nil {
		if closeErr := udp.Close(); closeErr != nil {
			t.Errorf("udp.Close() failed: %v", closeErr)
		}
		t.Fatalf("Listen() failed: %v", err)
	}
	driver := pion.NewDriver(udp, tcp, pion.Options{})
	t.Cleanup(func() {
		t.Helper()
		if err := driver.Close(); err != nil {
			t.Errorf("Driver.Close() failed: %v", err)
		}
	})

	rep := &integrationDropoutReporter{}
	voiceSrv := signaling.NewServer(driver, slog.New(slog.DiscardHandler))
	roomSrv := room.NewServer(
		mapVerifier{"t1": "m1", "t2": "m2"},
		staticStore{
			{MemberID: "m1", Nickname: "I1", Role: room.RoleInterviewer, Avatar: "1"},
			{MemberID: "m2", Nickname: "E1", Role: room.RoleInterviewee, Avatar: "1"},
		},
		room.Options{
			Logger:          slog.New(slog.DiscardHandler),
			GracePeriod:     150 * time.Millisecond,
			DropoutReporter: rep,
			NewVoiceRoom: func(send func(ctx context.Context, participantID string, msg []byte)) room.VoiceRoom {
				return voiceSrv.NewRoom(send)
			},
			NewInterviewRoom: func(send func(ctx context.Context, participantID string, msg []byte), onStageChange func(ctx context.Context, stage string), _ string, _ room.Reservation) room.InterviewRoom {
				return interview.NewRoom(send, interview.Options{
					Schedule: interview.Schedule{
						StartTime: time.Now(),
						Duration:  30 * time.Minute,
					},
					ExpectedInterviewees: 1,
					OnStageChange:        onStageChange,
				})
			},
		},
	)
	ts := httptest.NewServer(roomSrv)
	t.Cleanup(func() {
		t.Helper()
		// Best-effort server shutdown during test cleanup.
		_ = roomSrv.Shutdown(context.WithoutCancel(ctx))
		ts.Close()
	})

	c1 := newWSVoiceClient(t, ts.URL, "t1")
	c2 := newWSVoiceClient(t, ts.URL, "t2")
	t.Cleanup(func() {
		t.Helper()
		c1.close()
		c2.close()
	})

	pid1, err := c1.connectAndJoinRoom(ctx, "interview-dropout")
	if err != nil {
		t.Fatalf("c1 join room failed: %v", err)
	}
	pid2, err := c2.connectAndJoinRoom(ctx, "interview-dropout")
	if err != nil {
		t.Fatalf("c2 join room failed: %v", err)
	}
	if err := c2.sendJSON(ctx, "interview.sit", nil); err != nil {
		t.Fatalf("c2 sit failed: %v", err)
	}
	if err := c1.waitStage("INTERVIEWING"); err != nil {
		t.Fatalf("c1 waitStage(INTERVIEWING): %v", err)
	}

	start := time.Now()
	if err := c1.joinVoice(ctx); err != nil {
		t.Fatalf("c1 join voice failed: %v", err)
	}
	if err := c2.joinVoice(ctx); err != nil {
		t.Fatalf("c2 join voice failed: %v", err)
	}
	if err := c1.waitHearing(pid2, start); err != nil {
		t.Fatalf("c1 waitHearing(%s): %v", pid2, err)
	}
	if err := c2.waitHearing(pid1, start); err != nil {
		t.Fatalf("c2 waitHearing(%s): %v", pid1, err)
	}

	// Sole interviewee leaves; after 150ms grace expires, room cancels with ROLE_EMPTY and closes voice.
	if err := c2.sendJSON(ctx, "room.leave", nil); err != nil {
		t.Fatalf("c2 room.leave failed: %v", err)
	}
	if err := c1.waitStage("CANCELED"); err != nil {
		t.Fatalf("c1 waitStage(CANCELED): %v", err)
	}
	c1.mu.Lock()
	gotReason := c1.cancelReason
	c1.mu.Unlock()
	if gotReason != "ROLE_EMPTY" {
		t.Errorf("c1 cancelReason = %q, want ROLE_EMPTY", gotReason)
	}
	if diff := cmp.Diff([]string{"m2"}, rep.snapshot()); diff != "" {
		t.Errorf("ReportDropout members diff (-want +got):\n%s", diff)
	}
	time.Sleep(300 * time.Millisecond)
	canceledAt := time.Now()
	time.Sleep(200 * time.Millisecond)
	if c1.heardSince(pid2, canceledAt) {
		t.Error("after ROLE_EMPTY CANCELED, audio packets continued to arrive")
	}
}
