package main

import (
	"context"
	"log/slog"
	"net"
	"testing"
)

func TestRunStops(t *testing.T) {
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if err := run(ctx, slog.New(slog.DiscardHandler), "127.0.0.1:0", "http://localhost"); err != nil {
		t.Errorf("run(canceled) = %v, want nil", err)
	}
}

func TestRunListenFails(t *testing.T) {
	var lc net.ListenConfig
	ln, err := lc.Listen(t.Context(), "tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("Listen() failed: %v", err)
	}
	t.Cleanup(func() {
		if err := ln.Close(); err != nil {
			t.Errorf("Close() failed: %v", err)
		}
	})
	addr := ln.Addr().String()
	if err := run(t.Context(), slog.New(slog.DiscardHandler), addr, "http://localhost"); err == nil {
		t.Errorf("run(%s) succeeded on an address in use", addr)
	}
}
