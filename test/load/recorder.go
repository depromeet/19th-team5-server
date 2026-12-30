package main

import (
	"errors"
	"fmt"
	"maps"
	"slices"
	"sync"
	"sync/atomic"
	"time"
)

// recorder collects latencies and failures. Latencies observed before measuring
// is set are kept apart as ramp latencies.
type recorder struct {
	measuring atomic.Bool

	lobbyConnected atomic.Int64
	voiceConnected atomic.Int64
	streamsOpen    atomic.Int64
	movesReceived  atomic.Int64
	rtpReceived    atomic.Int64
	rtpLost        atomic.Int64

	mu        sync.Mutex
	latencies map[string][]time.Duration
	failures  map[string][]error
}

func newRecorder() *recorder {
	return &recorder{latencies: make(map[string][]time.Duration), failures: make(map[string][]error)}
}

func (r *recorder) observe(name string, d time.Duration) {
	if !r.measuring.Load() {
		name = "ramp " + name
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	r.latencies[name] = append(r.latencies[name], d)
}

func (r *recorder) fail(name string, err error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.failures[name] = append(r.failures[name], err)
}

// print writes the latency percentiles and returns an error if anything failed.
func (r *recorder) print() error {
	r.mu.Lock()
	defer r.mu.Unlock()
	for _, name := range slices.Sorted(maps.Keys(r.latencies)) {
		l := r.latencies[name]
		slices.Sort(l)
		at := func(q float64) float64 {
			return float64(l[int(float64(len(l)-1)*q)].Microseconds()) / 1000
		}
		fmt.Printf("  %-16s n=%-6d p50=%.1fms p95=%.1fms p99=%.1fms max=%.1fms\n", name, len(l), at(0.5), at(0.95), at(0.99), at(1))
	}
	var errs []error
	for _, name := range slices.Sorted(maps.Keys(r.failures)) {
		f := r.failures[name]
		errs = append(errs, fmt.Errorf("%d %s failures, first: %w", len(f), name, f[0]))
	}
	return errors.Join(errs...)
}
