package main

import (
	"context"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"math"
	"net/http"
	"time"

	"github.com/coder/websocket"
)

type message struct {
	Type    string         `json:"type"`
	Payload jsontext.Value `json:"payload"`
}

// enterLobby connects member i of the lobby, which chats, and keeps moving if
// it is among the movers.
func (s *simulation) enterLobby(ctx context.Context, m *member, i int) {
	s.timedCall(ctx, m, "read", http.MethodGet, "/interview-rooms?role=INTERVIEWER")
	s.timedCall(ctx, m, "read", http.MethodGet, "/lobby/chat-messages")
	ws, err := s.dial(ctx, m, "/ws/lobby")
	if err != nil {
		s.rec.fail("lobby", err)
		return
	}
	s.rec.lobbyConnected.Add(1)
	go s.browse(ctx, m, time.Minute)
	// Spreading the movers over every ten members spreads them over the channels.
	if float64(i%10) < s.cfg.movers*10 {
		go s.move(ctx, ws, "STAND")
	}
	if s.cfg.chatRate > 0 {
		go func() {
			for sleepRandom(ctx, perSecond(s.cfg.chatRate/float64(s.cfg.lobby))) {
				if err := writeMessage(ctx, ws, "chat.send", map[string]string{"text": "안녕하세요 오늘 면접 같이 하실 분 계신가요"}); err != nil {
					return // The read loop reports the lost connection.
				}
			}
		}()
	}
	for {
		_, data, err := ws.Read(ctx)
		if err != nil {
			if ctx.Err() == nil {
				s.rec.fail("lobby", err)
			}
			return
		}
		var msg message
		if err := json.Unmarshal(data, &msg); err != nil {
			s.rec.fail("lobby", err)
			return
		}
		switch msg.Type {
		case "space.moved":
			if s.rec.measuring.Load() {
				s.rec.movesReceived.Add(1)
			}
			s.observeMove("lobby move", msg.Payload)
		case "chat.error", "lobby.error", "space.error":
			s.rec.fail("lobby", errors.New(string(data)))
		}
	}
}

// move sends space.move at the configured rate until ws closes. x carries the
// send time, so receivers can measure the delay.
func (s *simulation) move(ctx context.Context, ws *websocket.Conn, pose string) {
	ticker := time.NewTicker(perSecond(s.cfg.moveRate))
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
		if err := writeMessage(ctx, ws, "space.move", map[string]any{"x": clockX(), "z": -2.5, "yawRad": 0.5, "pose": pose}); err != nil {
			return // The read loop reports the lost connection.
		}
	}
}

// clockX returns the current time in seconds modulo 100, which fits the
// allowed coordinate range of [-100, 100].
func clockX() float64 {
	return float64(time.Now().UnixMicro()%100_000_000) / 1e6
}

func (s *simulation) observeMove(name string, payload jsontext.Value) {
	var moved struct {
		X float64 `json:"x"`
	}
	if err := json.Unmarshal(payload, &moved); err != nil {
		s.rec.fail(name, err)
		return
	}
	seconds := math.Mod(clockX()-moved.X+100, 100) // clockX may have wrapped around.
	s.rec.observe(name, time.Duration(seconds*float64(time.Second)))
}
