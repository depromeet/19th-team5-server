// Command load runs the mixed-population load scenario described in README.md
// against a running postgres + core + realtime stack.
package main

import (
	"context"
	"crypto/tls"
	"flag"
	"fmt"
	"math/rand/v2"
	"net/http"
	"os"
	"strings"
	"time"
)

type config struct {
	baseURL  string
	password string
	insecure bool

	lobby      int
	browse     int
	rooms      int
	movers     float64
	moveRate   float64
	chatRate   float64
	loginRate  float64
	loginBurst int
	rampRate   float64
	hold       time.Duration
}

func main() {
	var cfg config
	flag.StringVar(&cfg.baseURL, "base_url", "https://load.test", "address the simulated users connect to")
	flag.StringVar(&cfg.password, "password", "1234", "password shared by the seed operator and the members of members.sql")
	flag.BoolVar(&cfg.insecure, "insecure", false, "accept the certificate of Caddy's internal CA")
	flag.IntVar(&cfg.lobby, "lobby", 200, "members in the lobby")
	flag.IntVar(&cfg.browse, "browse", 60, "members reading pages outside the lobby")
	flag.IntVar(&cfg.rooms, "rooms", 10, "on-demand interview rooms, 4 members each")
	flag.Float64Var(&cfg.movers, "movers", 0.3, "share of lobby members that keep moving, in steps of 0.1")
	flag.Float64Var(&cfg.moveRate, "move_rate", 20, "space.move messages per second of a moving member")
	flag.Float64Var(&cfg.chatRate, "chat_rate", 1, "chat messages per second of the whole lobby")
	flag.Float64Var(&cfg.loginRate, "login_rate", 0.5, "logins per second during the measurement")
	flag.IntVar(&cfg.loginBurst, "login_burst", 0, "logins sent at once when the measurement starts")
	flag.Float64Var(&cfg.rampRate, "ramp_rate", 15, "members logging in and connecting per second before the measurement")
	flag.DurationVar(&cfg.hold, "hold", 20*time.Second, "measurement duration, extended until the login burst has finished")
	flag.Parse()

	if err := run(context.Background(), cfg); err != nil {
		fmt.Fprintln(os.Stderr, "load:", err)
		os.Exit(1)
	}
}

func run(ctx context.Context, cfg config) error {
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	transport := func() *http.Transport {
		return &http.Transport{
			//nolint:gosec // -insecure is set only for the local stack, whose certificate comes from Caddy's internal CA.
			TLSClientConfig: &tls.Config{InsecureSkipVerify: cfg.insecure},
		}
	}
	s := &simulation{cfg: cfg, rec: newRecorder(), transport: transport}

	admin, rooms, err := s.createRooms(ctx)
	if err != nil {
		return fmt.Errorf("create interview rooms: %w", err)
	}
	members := cfg.rooms*seatsPerRoom + cfg.browse + cfg.lobby

	// run.py samples the containers' CPU when it reads these phase lines.
	fmt.Println("PHASE ramp")
	for i := range members {
		go s.simulate(ctx, i, rooms)
		time.Sleep(perSecond(cfg.rampRate))
	}
	time.Sleep(4 * time.Second) // Let the last members connect and pass the mic check.
	for _, id := range rooms {
		if err := admin.call(ctx, cfg.baseURL, http.MethodPost, fmt.Sprintf("/admin/interview-rooms/%d/start", id), nil, nil); err != nil {
			return err
		}
	}
	time.Sleep(5 * time.Second) // Let the interviewees sit and the voice subscriptions settle.

	if cfg.loginRate > 0 {
		go s.logInRepeatedly(ctx, members)
	}
	s.rec.measuring.Store(true)
	fmt.Println("PHASE steady")
	start := time.Now()
	if cfg.loginBurst > 0 {
		if err := s.burstLogins(ctx, admin, members); err != nil {
			return err
		}
	}
	time.Sleep(cfg.hold - time.Since(start))
	elapsed := time.Since(start)
	s.rec.measuring.Store(false)
	fmt.Println("PHASE done")
	return s.report(members, elapsed)
}

// simulate logs member i in and runs it as an interview participant, a browsing
// member or a lobby member until ctx is done. Every member keeps a notification
// stream open.
func (s *simulation) simulate(ctx context.Context, i int, rooms []int64) {
	m := s.newMember(memberEmail(i))
	if err := s.timedLogIn(ctx, m); err != nil {
		return // timedLogIn recorded the failure.
	}
	go s.streamNotifications(ctx, m)
	interviewing := s.cfg.rooms * seatsPerRoom
	switch {
	case i < interviewing:
		s.joinInterview(ctx, m, rooms[i/seatsPerRoom], i%seatsPerRoom)
	case i < interviewing+s.cfg.browse:
		s.browse(ctx, m, 10*time.Second)
	default:
		s.enterLobby(ctx, m, i-interviewing-s.cfg.browse)
	}
}

func (s *simulation) report(total int, elapsed time.Duration) error {
	cfg, rec := s.cfg, s.rec
	seconds := elapsed.Seconds()
	// Each moving member reaches the 9 others of a full lobby channel, and each
	// speaker is heard by the 3 others of the room 50 times a second.
	wantMoves := float64(cfg.lobby) * cfg.movers * cfg.moveRate * 9
	wantRTP := float64(cfg.rooms * seatsPerRoom * 3 * 50)
	fmt.Printf("members=%d lobby=%d/%d browse=%d voice=%d/%d streams=%d/%d\n", total,
		rec.lobbyConnected.Load(), cfg.lobby, cfg.browse,
		rec.voiceConnected.Load(), cfg.rooms*seatsPerRoom, rec.streamsOpen.Load(), total)
	fmt.Printf("lobby moves received/s=%.0f (expected %.0f)  voice packets received/s=%.0f (expected %.0f) lost=%d\n",
		float64(rec.movesReceived.Load())/seconds, wantMoves,
		float64(rec.rtpReceived.Load())/seconds, wantRTP, rec.rtpLost.Load())
	return rec.print()
}

// perSecond returns the interval between events that happen rate times a second.
func perSecond(rate float64) time.Duration {
	return time.Duration(float64(time.Second) / rate)
}

// sleepRandom waits for an exponentially distributed time with the given mean,
// as independent users do, and reports whether ctx is still active.
func sleepRandom(ctx context.Context, mean time.Duration) bool {
	//nolint:gosec // Simulated think time needs no cryptographic randomness.
	wait := time.Duration(rand.ExpFloat64() * float64(mean))
	select {
	case <-ctx.Done():
		return false
	case <-time.After(wait):
		return true
	}
}

// websocketURL converts the http(s) base URL to ws(s).
func websocketURL(baseURL string) string {
	return "ws" + strings.TrimPrefix(baseURL, "http")
}
