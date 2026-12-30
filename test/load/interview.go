package main

import (
	"context"
	"encoding/binary"
	"encoding/json/v2"
	"errors"
	"fmt"
	"net/http"
	"strconv"
	"time"

	"github.com/coder/websocket"
	"github.com/pion/rtp"
	"github.com/pion/webrtc/v4"
)

// participant is one member's side of an interview: the room WebSocket and the
// voice connection. Its fields are used only by the read loop.
type participant struct {
	sim  *simulation
	ws   *websocket.Conn
	pc   *webrtc.PeerConnection
	mic  *webrtc.TrackLocalStaticRTP
	seat int

	micAdded      bool
	seated        bool
	interviewing  bool
	intervieweeID string
}

// joinInterview reserves a seat, enters the room, passes the mic check, speaks without a pause
// and follows the interview stages. Seat 0 asks the questions and seat 3 keeps
// changing its avatar state.
func (s *simulation) joinInterview(ctx context.Context, m *member, roomID int64, seat int) {
	p := &participant{sim: s, seat: seat}
	err := p.run(ctx, m, roomID)
	if ctx.Err() == nil {
		s.rec.fail("interview", err)
	}
}

// run always returns a non-nil error, which is why the interview ended.
func (p *participant) run(ctx context.Context, m *member, roomID int64) error {
	role := "INTERVIEWER"
	if p.seat >= 2 {
		role = "INTERVIEWEE"
	}
	if err := m.call(ctx, p.sim.cfg.baseURL, http.MethodPost, "/reservations", map[string]any{"roomId": roomID, "role": role}, nil); err != nil {
		return err
	}
	ws, err := p.sim.dial(ctx, m, "/ws")
	if err != nil {
		return err
	}
	p.ws = ws
	if err := p.openVoice(ctx); err != nil {
		return err
	}
	if err := writeMessage(ctx, ws, "room.join", map[string]string{"interviewId": strconv.FormatInt(roomID, 10)}); err != nil {
		return err
	}
	for {
		_, data, err := ws.Read(ctx)
		if err != nil {
			return err
		}
		var msg message
		if err := json.Unmarshal(data, &msg); err != nil {
			return err
		}
		if err := p.handle(ctx, msg); err != nil {
			return fmt.Errorf("%s: %w", msg.Type, err)
		}
	}
}

func (p *participant) handle(ctx context.Context, msg message) error {
	switch msg.Type {
	case "room.joined":
		if err := writeMessage(ctx, p.ws, "room.completeMicCheck", nil); err != nil {
			return err
		}
		return writeMessage(ctx, p.ws, "voice.join", nil)
	case "room.participants":
		var list struct {
			Participants []struct {
				ParticipantID string `json:"participantId"`
				Role          string `json:"role"`
			} `json:"participants"`
		}
		if err := json.Unmarshal(msg.Payload, &list); err != nil {
			return err
		}
		for _, other := range list.Participants {
			if other.Role == "INTERVIEWEE" {
				p.intervieweeID = other.ParticipantID
			}
		}
	case "interview.state":
		return p.followStage(ctx, msg)
	case "voice.offer":
		return p.answer(ctx, msg)
	case "space.moved":
		p.sim.observeMove("room move", msg.Payload)
	case "room.error", "interview.error", "space.error", "voice.error":
		return errors.New(string(msg.Payload))
	}
	return nil
}

func (p *participant) followStage(ctx context.Context, msg message) error {
	var state struct {
		Stage           string `json:"stage"`
		CurrentQuestion struct {
			Text string `json:"text"`
		} `json:"currentQuestion"`
	}
	if err := json.Unmarshal(msg.Payload, &state); err != nil {
		return err
	}
	if state.Stage == "SEATING" && p.seat >= 2 && !p.seated {
		p.seated = true
		return writeMessage(ctx, p.ws, "interview.sit", nil)
	}
	if state.Stage != "INTERVIEWING" {
		return nil
	}
	if state.CurrentQuestion.Text != "" {
		// The text of a question is its send time.
		sent, err := strconv.ParseInt(state.CurrentQuestion.Text, 10, 64)
		if err != nil {
			return err
		}
		p.sim.rec.observe("question", time.Since(time.UnixMicro(sent)))
	}
	if p.interviewing {
		return nil
	}
	p.interviewing = true
	switch p.seat {
	case 0:
		go p.askQuestions(ctx, p.intervieweeID)
	case 3:
		go p.sim.move(ctx, p.ws, "SIT")
	}
	return nil
}

func (p *participant) askQuestions(ctx context.Context, targetID string) {
	for sleepRandom(ctx, 30*time.Second) {
		if err := writeMessage(ctx, p.ws, "interview.askQuestion", map[string]string{
			"targetParticipantId": targetID,
			"text":                strconv.FormatInt(time.Now().UnixMicro(), 10),
		}); err != nil {
			return // The read loop reports the lost connection.
		}
	}
}

// openVoice prepares the peer connection. The server's first offer starts it.
func (p *participant) openVoice(ctx context.Context) error {
	var err error
	if p.pc, err = webrtc.NewPeerConnection(webrtc.Configuration{}); err != nil {
		return err
	}
	if p.mic, err = webrtc.NewTrackLocalStaticRTP(webrtc.RTPCodecCapability{MimeType: webrtc.MimeTypeOpus}, "mic", "load"); err != nil {
		return err
	}
	p.pc.OnICECandidate(func(c *webrtc.ICECandidate) {
		if c != nil {
			// The read loop reports a lost connection, and the report shows voice that never connects.
			_ = writeMessage(ctx, p.ws, "voice.candidate", c.ToJSON())
		}
	})
	p.pc.OnConnectionStateChange(func(state webrtc.PeerConnectionState) {
		if state == webrtc.PeerConnectionStateConnected {
			p.sim.rec.voiceConnected.Add(1)
		}
	})
	p.pc.OnTrack(func(track *webrtc.TrackRemote, _ *webrtc.RTPReceiver) { p.sim.listen(track) })
	go p.speak(ctx)
	return nil
}

func (p *participant) answer(ctx context.Context, msg message) error {
	var offer struct {
		SDP     string `json:"sdp"`
		OfferID int    `json:"offerId"`
	}
	if err := json.Unmarshal(msg.Payload, &offer); err != nil {
		return err
	}
	if err := p.pc.SetRemoteDescription(webrtc.SessionDescription{Type: webrtc.SDPTypeOffer, SDP: offer.SDP}); err != nil {
		return err
	}
	if !p.micAdded {
		if _, err := p.pc.AddTrack(p.mic); err != nil {
			return err
		}
		p.micAdded = true
	}
	answer, err := p.pc.CreateAnswer(nil)
	if err != nil {
		return err
	}
	if err := p.pc.SetLocalDescription(answer); err != nil {
		return err
	}
	return writeMessage(ctx, p.ws, "voice.answer", map[string]any{"sdp": answer.SDP, "offerId": offer.OfferID})
}

// speak sends an 80-byte packet, the size of 32 kbps Opus, every 20ms. The
// payload starts with the send time.
func (p *participant) speak(ctx context.Context) {
	ticker := time.NewTicker(20 * time.Millisecond)
	defer ticker.Stop()
	packet := &rtp.Packet{Version: 2, Payload: make([]byte, 80)}
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
		packet.SequenceNumber++
		packet.Timestamp += 960
		binary.BigEndian.PutUint64(packet.Payload, uint64(time.Now().UnixMicro()))
		if err := p.mic.WriteRTP(packet); err != nil {
			return // WriteRTP fails only after the peer connection is closed.
		}
	}
}

// listen counts the packets of track, the gaps in their sequence numbers and
// their delay.
func (s *simulation) listen(track *webrtc.TrackRemote) {
	var last uint16
	counting := false
	for {
		packet, _, err := track.ReadRTP()
		if err != nil {
			return
		}
		if !s.rec.measuring.Load() || len(packet.Payload) < 8 {
			counting = false
			continue
		}
		s.rec.rtpReceived.Add(1)
		// A gap above half the range is a reordered packet, not a loss.
		if gap := packet.SequenceNumber - last; counting && gap > 1 && gap < 1<<15 {
			s.rec.rtpLost.Add(int64(gap - 1))
		}
		counting = true
		last = packet.SequenceNumber
		//nolint:gosec // speak wrote a positive int64.
		s.rec.observe("voice", time.Since(time.UnixMicro(int64(binary.BigEndian.Uint64(packet.Payload)))))
	}
}
