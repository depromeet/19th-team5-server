// Command admin serves the admin pages for operators. It has no database: every
// page is made of what core's REST API returns.
package main

import (
	"context"
	"flag"
	"log/slog"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	"github.com/depromeet/19th-team5-server/services/admin/internal/core"
	"github.com/depromeet/19th-team5-server/services/admin/internal/web"
)

func main() {
	httpAddr := flag.String("http_addr", "127.0.0.1:8082", "HTTP listen address")
	coreURL := flag.String("core_url", "http://localhost:8080", "base URL of the core server")
	flag.Parse()

	logger := slog.New(slog.NewTextHandler(os.Stderr, nil))
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	err := run(ctx, logger, *httpAddr, *coreURL)
	stop()
	if err != nil {
		logger.Error("admin server failed", "err", err)
		os.Exit(1)
	}
}

// run serves until ctx is done or the HTTP server fails.
func run(ctx context.Context, logger *slog.Logger, httpAddr, coreURL string) error {
	srv := &http.Server{
		Addr:              httpAddr,
		Handler:           web.NewHandler(core.NewClient(coreURL), logger),
		ReadHeaderTimeout: 5 * time.Second,
	}
	errCh := make(chan error, 1)
	go func() {
		logger.Info("admin server listening", "http", httpAddr, "core", coreURL)
		errCh <- srv.ListenAndServe()
	}()
	select {
	case err := <-errCh:
		return err
	case <-ctx.Done():
	}

	logger.Info("shutting down admin server")
	shutdownCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 10*time.Second)
	defer cancel()
	return srv.Shutdown(shutdownCtx)
}
