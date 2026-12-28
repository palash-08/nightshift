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
	randv2 "math/rand/v2"
	"net/http"
	"net/netip"
	"net/url"
	"os"
	"os/exec"
	"strconv"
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
	maxErrorBodyBytes    = 4096
	maxResponseBodyBytes = 128 * 1024
	maxWorkerStderrBytes = 4096
	defaultHTTPTimeout   = 2 * time.Second
	maxReportBackoff     = 30 * time.Second
	reportErrLogEvery    = 20
)

// reportPayload matches the exact JSON contract posted to /api/agent/report.
type reportPayload struct {
	Healthy       bool            `json:"healthy"`
	Detail        string          `json:"detail"`
	Managed       bool            `json:"managed"`
	Stopped       bool            `json:"stopped"`
	BootID        string          `json:"boot_id"`
	HostID        string          `json:"host_id,omitempty"`
	BaseProbe     bool            `json:"base_probe"`
	ConfigVersion int             `json:"config_version"`
	Monitors      []monitorResult `json:"monitors"`
	Host          *hostSummary    `json:"host,omitempty"`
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
	HostID        string
	HTTPTimeout   time.Duration
}

type agent struct {
	cfg       agentConfig
	reportURL string
	client    *http.Client
	sup       *workerSupervisor
	runner    *monitorRunner
	host      *hostCollector
	stderr    io.Writer

	lastReportErr string
	errRepeat     int
}

type reportHTTPError struct {
	statusCode int
	retryAfter time.Duration
}

func (e *reportHTTPError) Error() string {
	return fmt.Sprintf("controller returned HTTP %d", e.statusCode)
}

func parseRetryAfter(header string) time.Duration {
	raw := strings.TrimSpace(header)
	if raw == "" {
		return 0
	}
	if secs, err := strconv.ParseInt(raw, 10, 64); err == nil {
		if secs <= 0 {
			return 0
		}
		if secs > int64(maxReportBackoff/time.Second) {
			return maxReportBackoff
		}
		return time.Duration(secs) * time.Second
	} else if errors.Is(err, strconv.ErrRange) && !strings.HasPrefix(raw, "-") {
		return maxReportBackoff
	}
	if t, err := http.ParseTime(raw); err == nil {
		d := time.Until(t)
		if d <= 0 {
			return 0
		}
		if d > maxReportBackoff {
			return maxReportBackoff
		}
		return d
	}
	return 0
}

func newHTTPClient(timeout time.Duration) *http.Client {
	if timeout <= 0 {
		timeout = defaultHTTPTimeout
	}
	tr := http.DefaultTransport.(*http.Transport).Clone()
	return &http.Client{
		Transport: tr,
		Timeout:   timeout,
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
	if sup != nil {
		sup.setStderr(stderr)
	}
	return &agent{
		cfg:       cfg,
		reportURL: reportURL,
		client:    client,
		sup:       sup,
		runner:    newMonitorRunner(stderr),
		host:      newHostCollector(),
		stderr:    stderr,
	}
}

func (a *agent) Close() {
	if a.runner != nil {
		a.runner.Close()
	}
	if a.client != nil {
		a.client.CloseIdleConnections()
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

func isLoopbackURLHost(rawHost string) bool {
	host := strings.TrimSuffix(strings.ToLower(strings.Trim(strings.TrimSpace(rawHost), "[]")), ".")
	if host == "localhost" {
		return true
	}
	addr, err := netip.ParseAddr(host)
	if err != nil {
		return false
	}
	return addr.Unmap().IsLoopback()
}

func validateControllerURL(raw string, allowInsecureHTTP bool) error {
	if err := validateHTTPURL(raw); err != nil {
		return err
	}
	u, _ := url.Parse(raw)
	if u.Scheme == "http" && !allowInsecureHTTP && !isLoopbackURLHost(u.Hostname()) {
		return errors.New("non-loopback controller URL must use https:// (or pass -allow-insecure-http)")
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
	if a.cfg.BaseProbe && ctx.Err() == nil {
		healthy, detail = a.probe(ctx)
		if !healthy && a.cfg.Managed && a.sup != nil {
			stopped = a.sup.Stopped()
		}
	}
	results := a.runner.snapshot()
	var host *hostSummary
	if a.host != nil && ctx.Err() == nil {
		host = a.host.sample(ctx, a.runner.sampler)
	}
	return reportPayload{
		Healthy:       healthy,
		Detail:        detail,
		Managed:       a.cfg.Managed,
		Stopped:       stopped,
		BootID:        a.cfg.BootID,
		HostID:        a.cfg.HostID,
		BaseProbe:     a.cfg.BaseProbe,
		ConfigVersion: a.runner.version(),
		Monitors:      results,
		Host:          host,
	}
}

func (a *agent) sendReport(ctx context.Context, rep reportPayload) (*reportResponse, error) {
	var buf bytes.Buffer
	enc := json.NewEncoder(&buf)
	enc.SetEscapeHTML(false)
	if err := enc.Encode(rep); err != nil {
		return nil, err
	}
	body := bytes.TrimSuffix(buf.Bytes(), []byte("\n"))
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

	if resp.StatusCode != http.StatusOK {
		_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, maxErrorBodyBytes))
		var retryAfter time.Duration
		if resp.StatusCode == http.StatusTooManyRequests || resp.StatusCode == http.StatusServiceUnavailable {
			retryAfter = parseRetryAfter(resp.Header.Get("Retry-After"))
		}
		return nil, &reportHTTPError{statusCode: resp.StatusCode, retryAfter: retryAfter}
	}

	respBytes, err := io.ReadAll(io.LimitReader(resp.Body, maxResponseBodyBytes+1))
	if err != nil {
		return nil, err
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

func (a *agent) logReportFailure(err error) {
	msg := err.Error()
	if msg != a.lastReportErr {
		a.lastReportErr = msg
		a.errRepeat = 1
		fmt.Fprintf(a.stderr, "report failed: %v\n", err)
		return
	}
	a.errRepeat++
	if a.errRepeat%reportErrLogEvery == 0 {
		fmt.Fprintf(a.stderr, "report failed (%d consecutive): %v\n", a.errRepeat, err)
	}
}

func (a *agent) logReportRecovery() {
	if a.lastReportErr == "" {
		return
	}
	fmt.Fprintf(a.stderr, "report recovered after %d failures\n", a.errRepeat)
	a.lastReportErr = ""
	a.errRepeat = 0
}

func (a *agent) nextBackoff(failures int, retryAfter time.Duration) time.Duration {
	base := a.cfg.Interval
	if base < minReportInterval {
		base = minReportInterval
	}
	delay := base
	for i := 1; i < failures && delay < maxReportBackoff; i++ {
		delay *= 2
		if delay > maxReportBackoff || delay <= 0 {
			delay = maxReportBackoff
		}
	}
	jitter := time.Duration(float64(delay) * (0.8 + 0.4*randv2.Float64()))
	if jitter > maxReportBackoff {
		jitter = maxReportBackoff
	}
	if jitter < minReportInterval {
		jitter = minReportInterval
	}
	if retryAfter > jitter {
		if retryAfter > maxReportBackoff {
			return maxReportBackoff
		}
		return retryAfter
	}
	return jitter
}

func (a *agent) step(ctx context.Context) (bool, time.Duration) {
	rep := a.buildReport(ctx)
	if ctx.Err() != nil {
		return false, 0
	}
	resp, err := a.sendReport(ctx, rep)
	if err != nil {
		if ctx.Err() == nil {
			a.logReportFailure(err)
		}
		var httpErr *reportHTTPError
		if errors.As(err, &httpErr) {
			return false, httpErr.retryAfter
		}
		return false, 0
	}
	a.logReportRecovery()
	a.runner.ackLogs(rep.Monitors)
	a.handleAction(resp)
	return true, 0
}

func (a *agent) Run(ctx context.Context) error {
	defer a.Close()

	if ctx.Err() != nil {
		return nil
	}

	probeCtx, cancelProbes := context.WithCancel(ctx)
	probeDone := make(chan struct{})
	go func() {
		defer close(probeDone)
		a.runner.runLoop(probeCtx)
	}()
	defer func() {
		cancelProbes()
		<-probeDone
	}()

	failures := 0
	nextWait := func(ok bool, retryAfter time.Duration) time.Duration {
		if ok {
			failures = 0
			return a.cfg.Interval
		}
		failures++
		return a.nextBackoff(failures, retryAfter)
	}

	ok, retryAfter := a.step(ctx)
	if ctx.Err() != nil {
		return nil
	}
	timer := time.NewTimer(nextWait(ok, retryAfter))
	defer timer.Stop()

	for {
		select {
		case <-ctx.Done():
			return nil
		case <-timer.C:
			ok, retryAfter = a.step(ctx)
			if ctx.Err() != nil {
				return nil
			}
			timer.Reset(nextWait(ok, retryAfter))
		}
	}
}

func waitForWorkerReady(ctx context.Context, healthURL string, maxWait time.Duration) {
	client := newHTTPClient(250 * time.Millisecond)
	defer client.CloseIdleConnections()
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

// cappedPassthroughWriter forwards up to remaining bytes to w and discards the rest
// so child stderr errors (e.g. bind failures) stay visible without unbounded output.
type cappedPassthroughWriter struct {
	mu        sync.Mutex
	w         io.Writer
	remaining int
}

func (c *cappedPassthroughWriter) Write(p []byte) (int, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.w != nil && c.remaining > 0 {
		chunk := p
		if len(chunk) > c.remaining {
			chunk = chunk[:c.remaining]
		}
		c.remaining -= len(chunk)
		_, _ = c.w.Write(chunk)
	}
	return len(p), nil
}

// workerSupervisor manages a single fixed disposable child process.
// It never runs a shell or arbitrary commands.
type workerSupervisor struct {
	exe  string
	args []string
	env  []string

	mu      sync.Mutex
	stderr  io.Writer
	cmd     *exec.Cmd
	done    chan struct{}
	running bool
	exited  bool
}

func (s *workerSupervisor) setStderr(w io.Writer) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.stderr == nil {
		s.stderr = w
	}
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
	target := s.stderr
	if target == nil {
		target = os.Stderr
	}
	cmd.Stderr = &cappedPassthroughWriter{w: target, remaining: maxWorkerStderrBytes}
	cmd.WaitDelay = 500 * time.Millisecond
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
