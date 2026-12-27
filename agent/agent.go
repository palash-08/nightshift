package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os/exec"
	"strings"
	"sync"
	"syscall"
	"time"
)

const (
	detailHTTP200     = "HTTP 200"
	detailUnreachable = "unreachable"
	actionRestart     = "restart_worker"

	maxProbeBodyBytes    = 4096
	maxResponseBodyBytes = 4096
	defaultHTTPTimeout   = 2 * time.Second
)

// reportPayload matches the exact JSON contract posted to /api/agent/report.
type reportPayload struct {
	Healthy       bool            `json:"healthy"`
	Detail        string          `json:"detail"`
	Managed       bool            `json:"managed"`
	Stopped       bool            `json:"stopped"`
	BootID        string          `json:"boot_id"`
	BaseProbe     bool            `json:"base_probe"`
	ConfigVersion int             `json:"config_version"`
	Monitors      []monitorResult `json:"monitors"`
}

// reportResponse matches the exact JSON response returned by /api/agent/report.
type reportResponse struct {
	Action        *string        `json:"action"`
	ConfigVersion int            `json:"config_version"`
	Monitors      *[]monitorSpec `json:"monitors"`
}

type agentConfig struct {
	HealthURL     string
	ControllerURL string
	Token         string
	Interval      time.Duration
	Managed       bool
	BaseProbe     bool
	BootID        string
	HTTPTimeout   time.Duration
}

type agent struct {
	cfg       agentConfig
	reportURL string
	client    *http.Client
	sup       *workerSupervisor
	runner    *monitorRunner
	stderr    io.Writer
}

func newHTTPClient(timeout time.Duration) *http.Client {
	if timeout <= 0 {
		timeout = defaultHTTPTimeout
	}
	return &http.Client{
		Timeout: timeout,
		CheckRedirect: func(*http.Request, []*http.Request) error {
			return http.ErrUseLastResponse
		},
	}
}

func newAgent(cfg agentConfig, sup *workerSupervisor, stderr io.Writer) *agent {
	if stderr == nil {
		stderr = io.Discard
	}
	timeout := cfg.HTTPTimeout
	if timeout <= 0 {
		timeout = defaultHTTPTimeout
	}
	reportURL := strings.TrimRight(cfg.ControllerURL, "/") + "/api/agent/report"
	client := newHTTPClient(timeout)
	return &agent{
		cfg:       cfg,
		reportURL: reportURL,
		client:    client,
		sup:       sup,
		runner:    newMonitorRunner(client),
		stderr:    stderr,
	}
}

func validateHTTPURL(raw string) error {
	u, err := url.Parse(raw)
	if err != nil {
		return err
	}
	if u.Scheme != "http" && u.Scheme != "https" {
		return errors.New("scheme must be http or https")
	}
	if u.Host == "" {
		return errors.New("host is required")
	}
	if u.User != nil {
		return errors.New("userinfo is not allowed in URL")
	}
	return nil
}

func generateBootID() (string, error) {
	var b [16]byte
	if _, err := rand.Read(b[:]); err != nil {
		return "", err
	}
	return hex.EncodeToString(b[:]), nil
}

func (a *agent) probe(ctx context.Context) (bool, string) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, a.cfg.HealthURL, nil)
	if err != nil {
		return false, detailUnreachable
	}
	resp, err := a.client.Do(req)
	if err != nil {
		return false, detailUnreachable
	}
	defer resp.Body.Close()
	_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, maxProbeBodyBytes))

	if resp.StatusCode == http.StatusOK {
		return true, detailHTTP200
	}
	return false, fmt.Sprintf("HTTP %d", resp.StatusCode)
}

func (a *agent) buildReport(ctx context.Context) reportPayload {
	healthy := true
	detail := "idle"
	stopped := false
	if a.cfg.BaseProbe {
		healthy, detail = a.probe(ctx)
		if a.cfg.Managed && a.sup != nil {
			stopped = a.sup.Stopped()
		}
	}
	results := a.runner.runDue(ctx)
	return reportPayload{
		Healthy:       healthy,
		Detail:        detail,
		Managed:       a.cfg.Managed,
		Stopped:       stopped,
		BootID:        a.cfg.BootID,
		BaseProbe:     a.cfg.BaseProbe,
		ConfigVersion: a.runner.version(),
		Monitors:      results,
	}
}

func (a *agent) sendReport(ctx context.Context, rep reportPayload) (*reportResponse, error) {
	body, err := json.Marshal(rep)
	if err != nil {
		return nil, err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, a.reportURL, bytes.NewReader(body))
	if err != nil {
		return nil, err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Authorization", "Bearer "+a.cfg.Token)

	resp, err := a.client.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()

	respBytes, err := io.ReadAll(io.LimitReader(resp.Body, maxResponseBodyBytes+1))
	if err != nil {
		return nil, err
	}
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("controller returned HTTP %d", resp.StatusCode)
	}
	if len(respBytes) > maxResponseBodyBytes {
		return nil, errors.New("controller response too large")
	}

	return parseReportResponse(respBytes)
}

func parseReportResponse(data []byte) (*reportResponse, error) {
	var parsed reportResponse
	dec := json.NewDecoder(bytes.NewReader(data))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&parsed); err != nil {
		return nil, fmt.Errorf("invalid controller response: %w", err)
	}
	// Reject trailing tokens.
	if err := dec.Decode(&struct{}{}); err != io.EOF {
		return nil, errors.New("invalid controller response: trailing data")
	}
	return &parsed, nil
}

func (a *agent) handleAction(resp *reportResponse) {
	if resp == nil {
		return
	}
	if resp.Monitors != nil {
		a.runner.applyConfig(resp.ConfigVersion, *resp.Monitors)
	}
	if resp.Action == nil {
		return
	}
	if *resp.Action != actionRestart {
		fmt.Fprintf(a.stderr, "ignoring unknown controller action: %q\n", *resp.Action)
		return
	}
	if !a.cfg.Managed || a.sup == nil {
		fmt.Fprintln(a.stderr, "ignoring restart_worker: agent is not in demo managed mode")
		return
	}
	restarted, err := a.sup.RestartIfStopped()
	if err != nil {
		fmt.Fprintf(a.stderr, "failed to restart demo worker: %v\n", err)
		return
	}
	if !restarted {
		fmt.Fprintln(a.stderr, "ignoring restart_worker: demo worker has not exited")
	}
}

func (a *agent) step(ctx context.Context) {
	rep := a.buildReport(ctx)
	resp, err := a.sendReport(ctx, rep)
	if err != nil {
		if ctx.Err() == nil {
			fmt.Fprintf(a.stderr, "report failed: %v\n", err)
		}
		return
	}
	a.handleAction(resp)
}

func (a *agent) Run(ctx context.Context) error {
	a.step(ctx)

	ticker := time.NewTicker(a.cfg.Interval)
	defer ticker.Stop()

	for {
		select {
		case <-ctx.Done():
			return nil
		case <-ticker.C:
			a.step(ctx)
		}
	}
}

func waitForWorkerReady(ctx context.Context, healthURL string, maxWait time.Duration) {
	client := newHTTPClient(250 * time.Millisecond)
	deadline := time.Now().Add(maxWait)
	for {
		if ctx.Err() != nil {
			return
		}
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, healthURL, nil)
		if err == nil {
			if resp, err := client.Do(req); err == nil {
				_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, maxProbeBodyBytes))
				resp.Body.Close()
				if resp.StatusCode == http.StatusOK {
					return
				}
			}
		}
		if time.Now().After(deadline) {
			return
		}
		select {
		case <-ctx.Done():
			return
		case <-time.After(50 * time.Millisecond):
		}
	}
}

// workerSupervisor manages a single fixed disposable child process.
// It never runs a shell or arbitrary commands.
type workerSupervisor struct {
	exe  string
	args []string
	env  []string

	mu      sync.Mutex
	cmd     *exec.Cmd
	done    chan struct{}
	running bool
	exited  bool
}

func newWorkerSupervisor(exe string, args []string, env []string) *workerSupervisor {
	argsCopy := append([]string(nil), args...)
	return &workerSupervisor{
		exe:  exe,
		args: argsCopy,
		env:  sanitizedChildEnv(env),
	}
}

// sanitizedChildEnv returns a non-nil environment for the disposable child.
// A nil cmd.Env makes os/exec inherit the parent environment, and
// append([]string(nil), empty...) also yields nil, which would leak
// NIGHTSHIFT_AGENT_TOKEN. Always return an explicit slice and drop the token.
func sanitizedChildEnv(env []string) []string {
	out := make([]string, 0, len(env))
	prefix := tokenEnvVar + "="
	for _, kv := range env {
		if kv == tokenEnvVar || strings.HasPrefix(kv, prefix) {
			continue
		}
		out = append(out, kv)
	}
	return out
}

func (s *workerSupervisor) startLocked() error {
	cmd := exec.Command(s.exe, s.args...)
	cmd.Env = sanitizedChildEnv(s.env)
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	if err := cmd.Start(); err != nil {
		return err
	}
	done := make(chan struct{})
	s.cmd = cmd
	s.done = done
	s.running = true
	s.exited = false

	go func(c *exec.Cmd, ch chan struct{}) {
		_ = c.Wait()
		s.mu.Lock()
		if s.cmd == c {
			s.running = false
			s.exited = true
		}
		s.mu.Unlock()
		close(ch)
	}(cmd, done)
	return nil
}

func (s *workerSupervisor) Start() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.running {
		return errors.New("demo worker is already running")
	}
	return s.startLocked()
}

func (s *workerSupervisor) Stopped() bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.exited && !s.running
}

func (s *workerSupervisor) RestartIfStopped() (bool, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if !s.exited || s.running {
		return false, nil
	}
	if err := s.startLocked(); err != nil {
		return false, err
	}
	return true, nil
}

func (s *workerSupervisor) Stop() {
	s.mu.Lock()
	cmd := s.cmd
	done := s.done
	running := s.running
	s.mu.Unlock()

	if !running || cmd == nil || cmd.Process == nil {
		return
	}

	_ = syscall.Kill(-cmd.Process.Pid, syscall.SIGTERM)
	_ = cmd.Process.Signal(syscall.SIGTERM)
	select {
	case <-done:
		return
	case <-time.After(2 * time.Second):
	}
	_ = syscall.Kill(-cmd.Process.Pid, syscall.SIGKILL)
	_ = cmd.Process.Kill()
	<-done
}
