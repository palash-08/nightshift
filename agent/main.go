package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"io"
	"os"
	"os/signal"
	"strconv"
	"strings"
	"syscall"
	"time"
)

const (
	defaultHealthURL     = "http://127.0.0.1:18990/health"
	defaultControllerURL = "http://127.0.0.1:8000"
	defaultInterval      = 3 * time.Second
	minReportInterval    = 1 * time.Second
	defaultHostID        = "default"
	maxHostIDLen         = 48
	demoWorkerAddr       = "127.0.0.1:18990"
	tokenEnvVar          = "NIGHTSHIFT_AGENT_TOKEN"
)

func defaultHostname() string {
	h, err := os.Hostname()
	if err != nil {
		return defaultHostID
	}
	return sanitizeHostID(h)
}

func validateHostID(raw string) (string, bool, error) {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" {
		return "", false, errors.New("must not be empty")
	}
	var b strings.Builder
	b.Grow(len(trimmed))
	for i := 0; i < len(trimmed); i++ {
		c := trimmed[i]
		if c >= 'A' && c <= 'Z' {
			c += 'a' - 'A'
		}
		if (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-' {
			b.WriteByte(c)
			continue
		}
		return "", false, fmt.Errorf("invalid character %q (allowed: a-z, A-Z, 0-9, '.', '_', '-')", trimmed[i])
	}
	out := b.String()
	if len(out) > maxHostIDLen {
		return out[:maxHostIDLen], true, nil
	}
	return out, false, nil
}

func sanitizeHostID(raw string) string {
	var b strings.Builder
	b.Grow(len(raw))
	for i := 0; i < len(raw); i++ {
		c := raw[i]
		if c >= 'A' && c <= 'Z' {
			c += 'a' - 'A'
		}
		if (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-' {
			b.WriteByte(c)
			if b.Len() >= maxHostIDLen {
				break
			}
		}
	}
	if b.Len() == 0 {
		return defaultHostID
	}
	return b.String()
}

func main() {
	os.Exit(runCLI(os.Args[1:], os.Getenv, os.Stderr))
}

func runCLI(args []string, getenv func(string) string, stderr io.Writer) int {
	fs := flag.NewFlagSet("nightshift-agent", flag.ContinueOnError)
	fs.SetOutput(stderr)

	healthURL := fs.String("url", defaultHealthURL, "HTTP health endpoint to probe")
	controllerURL := fs.String("controller", defaultControllerURL, "Nightshift controller base URL")
	interval := fs.Duration("interval", defaultInterval, "Probe and report interval")
	hostFlag := fs.String("host", defaultHostname(), "Stable host identifier reported to the controller")
	allowInsecureHTTP := fs.Bool("allow-insecure-http", false, "Allow plain http:// for non-loopback -controller URLs")
	demo := fs.Bool("demo", false, "Supervise a disposable demo HTTP worker on 127.0.0.1:18990")
	dynamicOnly := fs.Bool("dynamic", false, "Run only controller-synced dynamic monitors (no base -url probe)")
	demoWorker := fs.Bool("demo-worker", false, "Internal mode: run the disposable demo HTTP worker on 127.0.0.1:18990")
	parentPID := fs.Int("parent-pid", 0, "Internal mode: expected parent PID for -demo-worker")

	if err := fs.Parse(args); err != nil {
		return 2
	}
	if fs.NArg() != 0 {
		fmt.Fprintf(stderr, "unexpected arguments: %v\n", fs.Args())
		return 2
	}

	hostExplicit := false
	fs.Visit(func(f *flag.Flag) {
		if f.Name == "host" {
			hostExplicit = true
		}
	})

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	go func() {
		<-ctx.Done()
		// Restore default signal handling so a second SIGINT/SIGTERM exits immediately.
		stop()
	}()

	if *demoWorker {
		if *demo {
			fmt.Fprintln(stderr, "-demo and -demo-worker cannot be combined")
			return 2
		}
		if *parentPID < 0 {
			fmt.Fprintln(stderr, "-parent-pid must be zero or a positive PID")
			return 2
		}
		if strings.TrimSpace(getenv(tokenEnvVar)) != "" {
			fmt.Fprintf(stderr, "refusing to start demo worker with %s set\n", tokenEnvVar)
			return 1
		}
		if err := runDemoWorker(ctx, demoWorkerAddr, *parentPID); err != nil {
			fmt.Fprintf(stderr, "demo worker error: %v\n", err)
			return 1
		}
		return 0
	}

	token := strings.TrimSpace(getenv(tokenEnvVar))
	if token == "" {
		fmt.Fprintf(stderr, "%s environment variable is required\n", tokenEnvVar)
		return 1
	}

	if *demo && *dynamicOnly {
		fmt.Fprintln(stderr, "-demo and -dynamic cannot be combined")
		return 2
	}
	if *demo && *healthURL != defaultHealthURL {
		fmt.Fprintln(stderr, "-demo only probes its own worker")
		return 2
	}
	baseProbe := !*dynamicOnly
	if baseProbe {
		if err := validateHTTPURL(*healthURL); err != nil {
			fmt.Fprintf(stderr, "invalid -url: %v\n", err)
			return 2
		}
	}
	if err := validateControllerURL(*controllerURL, *allowInsecureHTTP); err != nil {
		fmt.Fprintf(stderr, "invalid -controller: %v\n", err)
		return 2
	}
	if *interval < minReportInterval {
		fmt.Fprintf(stderr, "invalid -interval: must be at least %s\n", minReportInterval)
		return 2
	}

	var hostID string
	if hostExplicit {
		var truncated bool
		var err error
		hostID, truncated, err = validateHostID(*hostFlag)
		if err != nil {
			fmt.Fprintf(stderr, "invalid -host: %v\n", err)
			return 2
		}
		if truncated {
			fmt.Fprintf(stderr, "warning: -host %q exceeds %d characters; truncated to %q\n", *hostFlag, maxHostIDLen, hostID)
		}
	} else {
		hostID = sanitizeHostID(*hostFlag)
		if raw, err := os.Hostname(); err == nil && len(raw) > maxHostIDLen {
			fmt.Fprintf(stderr, "warning: hostname %q exceeds %d characters; truncated to %q\n", raw, maxHostIDLen, hostID)
		}
	}

	bootID, err := generateBootID()
	if err != nil {
		fmt.Fprintf(stderr, "failed to generate boot_id: %v\n", err)
		return 1
	}

	var sup *workerSupervisor
	if *demo {
		exe, err := os.Executable()
		if err != nil {
			fmt.Fprintf(stderr, "failed to locate executable: %v\n", err)
			return 1
		}
		sup = newWorkerSupervisor(exe, []string{"-demo-worker", "-parent-pid", strconv.Itoa(os.Getpid())}, nil)
		if err := sup.Start(); err != nil {
			fmt.Fprintf(stderr, "failed to start demo worker: %v\n", err)
			return 1
		}
		defer sup.Stop()
		waitForWorkerReady(ctx, *healthURL, 2*time.Second)
		if ctx.Err() != nil {
			return 0
		}
	}

	cfg := agentConfig{
		HealthURL:     *healthURL,
		ControllerURL: *controllerURL,
		Token:         token,
		Interval:      *interval,
		Managed:       *demo,
		BaseProbe:     baseProbe,
		BootID:        bootID,
		HostID:        hostID,
	}

	ag := newAgent(cfg, sup, stderr)
	if err := ag.Run(ctx); err != nil {
		fmt.Fprintf(stderr, "agent error: %v\n", err)
		return 1
	}
	return 0
}
