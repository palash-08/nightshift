package main

import (
	"context"
	"flag"
	"fmt"
	"io"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"
)

const (
	defaultHealthURL     = "http://127.0.0.1:18990/health"
	defaultControllerURL = "http://127.0.0.1:8000"
	defaultInterval      = 3 * time.Second
	demoWorkerAddr       = "127.0.0.1:18990"
	tokenEnvVar          = "NIGHTSHIFT_AGENT_TOKEN"
)

func main() {
	os.Exit(runCLI(os.Args[1:], os.Getenv, os.Stderr))
}

func runCLI(args []string, getenv func(string) string, stderr io.Writer) int {
	fs := flag.NewFlagSet("nightshift-agent", flag.ContinueOnError)
	fs.SetOutput(stderr)

	healthURL := fs.String("url", defaultHealthURL, "HTTP health endpoint to probe")
	controllerURL := fs.String("controller", defaultControllerURL, "Nightshift controller base URL")
	interval := fs.Duration("interval", defaultInterval, "Probe and report interval")
	demo := fs.Bool("demo", false, "Supervise a disposable demo HTTP worker on 127.0.0.1:18990")
	dynamicOnly := fs.Bool("dynamic", false, "Run only controller-synced dynamic monitors (no base -url probe)")
	demoWorker := fs.Bool("demo-worker", false, "Internal mode: run the disposable demo HTTP worker on 127.0.0.1:18990")

	if err := fs.Parse(args); err != nil {
		return 2
	}
	if fs.NArg() != 0 {
		fmt.Fprintf(stderr, "unexpected arguments: %v\n", fs.Args())
		return 2
	}

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	if *demoWorker {
		if *demo {
			fmt.Fprintln(stderr, "-demo and -demo-worker cannot be combined")
			return 2
		}
		if strings.TrimSpace(getenv(tokenEnvVar)) != "" {
			fmt.Fprintf(stderr, "refusing to start demo worker with %s set\n", tokenEnvVar)
			return 1
		}
		if err := runDemoWorker(ctx, demoWorkerAddr); err != nil {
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
	if err := validateHTTPURL(*controllerURL); err != nil {
		fmt.Fprintf(stderr, "invalid -controller: %v\n", err)
		return 2
	}
	if *interval <= 0 {
		fmt.Fprintln(stderr, "invalid -interval: must be positive")
		return 2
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
		sup = newWorkerSupervisor(exe, []string{"-demo-worker"}, nil)
		if err := sup.Start(); err != nil {
			fmt.Fprintf(stderr, "failed to start demo worker: %v\n", err)
			return 1
		}
		defer sup.Stop()
		waitForWorkerReady(ctx, *healthURL, 2*time.Second)
	}

	cfg := agentConfig{
		HealthURL:     *healthURL,
		ControllerURL: *controllerURL,
		Token:         token,
		Interval:      *interval,
		Managed:       *demo,
		BaseProbe:     baseProbe,
		BootID:        bootID,
	}

	ag := newAgent(cfg, sup, stderr)
	if err := ag.Run(ctx); err != nil {
		fmt.Fprintf(stderr, "agent error: %v\n", err)
		return 1
	}
	return 0
}
