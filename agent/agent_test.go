package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func TestProbeOutcomesAndNoRedirects(t *testing.T) {
	cases := []struct {
		name       string
		status     int
		location   string
		wantOK     bool
		wantDetail string
	}{
		{name: "ok", status: http.StatusOK, wantOK: true, wantDetail: "HTTP 200"},
		{name: "service unavailable", status: http.StatusServiceUnavailable, wantOK: false, wantDetail: "HTTP 503"},
		{name: "actual HTTP status", status: http.StatusInternalServerError, wantOK: false, wantDetail: "HTTP 500"},
		{name: "redirect not followed", status: http.StatusFound, location: "/other", wantOK: false, wantDetail: "HTTP 302"},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			var otherHits atomic.Int32
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r.URL.Path == "/other" {
					otherHits.Add(1)
					w.WriteHeader(http.StatusOK)
					return
				}
				if tc.location != "" {
					w.Header().Set("Location", tc.location)
				}
				w.WriteHeader(tc.status)
			}))
			defer srv.Close()

			ag := newAgent(agentConfig{
				HealthURL:     srv.URL + "/health",
				ControllerURL: "http://127.0.0.1:1",
				Token:         "tok",
				Interval:      time.Second,
				BootID:        "abc123",
			}, nil, nil)

			ok, detail := ag.probe(context.Background())
			if ok != tc.wantOK || detail != tc.wantDetail {
				t.Fatalf("probe() = (%v, %q), want (%v, %q)", ok, detail, tc.wantOK, tc.wantDetail)
			}
			if otherHits.Load() != 0 {
				t.Fatalf("expected no redirect follow, got %d hits on /other", otherHits.Load())
			}
		})
	}

	t.Run("unreachable", func(t *testing.T) {
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {}))
		closedURL := srv.URL
		srv.Close()

		ag := newAgent(agentConfig{
			HealthURL:     closedURL + "/health",
			ControllerURL: "http://127.0.0.1:1",
			Token:         "tok",
			Interval:      time.Second,
			BootID:        "abc123",
		}, nil, nil)

		ok, detail := ag.probe(context.Background())
		if ok || detail != "unreachable" {
			t.Fatalf("probe() = (%v, %q), want (false, %q)", ok, detail, "unreachable")
		}
	})
}

func TestReportExactJSONAuthAndNoRedirect(t *testing.T) {
	var gotAuth string
	var gotKeys []string
	var gotMap map[string]any
	var redirectHits atomic.Int32

	controller := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/redirected" {
			redirectHits.Add(1)
			w.WriteHeader(http.StatusOK)
			return
		}
		if r.URL.Path != "/api/agent/report" || r.Method != http.MethodPost {
			http.NotFound(w, r)
			return
		}
		gotAuth = r.Header.Get("Authorization")
		raw, err := io.ReadAll(r.Body)
		if err != nil {
			t.Fatalf("read body: %v", err)
		}
		if err := json.Unmarshal(raw, &gotMap); err != nil {
			t.Fatalf("unmarshal: %v", err)
		}
		for k := range gotMap {
			gotKeys = append(gotKeys, k)
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"action":null}`))
	}))
	defer controller.Close()

	ag := newAgent(agentConfig{
		HealthURL:     "http://127.0.0.1:1/health",
		ControllerURL: controller.URL,
		Token:         "secret-test-token",
		Interval:      time.Second,
		Managed:       false,
		BootID:        "boot-xyz",
	}, nil, nil)

	resp, err := ag.sendReport(context.Background(), reportPayload{
		Healthy: false,
		Detail:  "unreachable",
		Managed: false,
		Stopped: false,
		BootID:  "boot-xyz",
	})
	if err != nil {
		t.Fatalf("sendReport() error = %v", err)
	}
	if resp.Action != nil {
		t.Fatalf("expected nil action, got %v", *resp.Action)
	}
	if gotAuth != "Bearer secret-test-token" {
		t.Fatalf("Authorization = %q, want Bearer secret-test-token", gotAuth)
	}
	wantKeys := map[string]bool{
		"healthy": true,
		"detail":  true,
		"managed": true,
		"stopped": true,
		"boot_id": true,
	}
	if len(gotKeys) != len(wantKeys) {
		t.Fatalf("unexpected keys: %v", gotKeys)
	}
	for _, k := range gotKeys {
		if !wantKeys[k] {
			t.Fatalf("unexpected key %q", k)
		}
	}
	if gotMap["healthy"] != false || gotMap["managed"] != false || gotMap["stopped"] != false || gotMap["detail"] != "unreachable" || gotMap["boot_id"] != "boot-xyz" {
		t.Fatalf("unexpected payload map: %v", gotMap)
	}

	// Ensure report client refuses redirects so Authorization header is never forwarded.
	redirCtrl := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/redirected" {
			redirectHits.Add(1)
			return
		}
		http.Redirect(w, r, "/redirected", http.StatusTemporaryRedirect)
	}))
	defer redirCtrl.Close()

	ag2 := newAgent(agentConfig{
		HealthURL:     "http://127.0.0.1:1/health",
		ControllerURL: redirCtrl.URL,
		Token:         "secret-test-token",
		Interval:      time.Second,
		BootID:        "boot-xyz",
	}, nil, nil)
	if _, err := ag2.sendReport(context.Background(), reportPayload{Detail: "unreachable", BootID: "boot-xyz"}); err == nil {
		t.Fatal("expected error on redirect response")
	}
	if redirectHits.Load() != 0 {
		t.Fatalf("report followed redirect %d times", redirectHits.Load())
	}
}

func TestParseReportResponseFailClosed(t *testing.T) {
	valid := []struct {
		body       string
		wantAction string
		wantNil    bool
	}{
		{`{"action":null}`, "", true},
		{`{"action":"restart_worker"}`, "restart_worker", false},
	}
	for _, tc := range valid {
		got, err := parseReportResponse([]byte(tc.body))
		if err != nil {
			t.Fatalf("parseReportResponse(%s) error = %v", tc.body, err)
		}
		if tc.wantNil && got.Action != nil {
			t.Fatalf("expected nil action for %s", tc.body)
		}
		if !tc.wantNil && (got.Action == nil || *got.Action != tc.wantAction) {
			t.Fatalf("got %v, want %q", got.Action, tc.wantAction)
		}
	}

	invalid := []string{
		``,
		`not json`,
		`{"action":null,"extra":1}`,
		`{"action":123}`,
		`{"action":null} {}`,
	}
	for _, body := range invalid {
		if _, err := parseReportResponse([]byte(body)); err == nil {
			t.Fatalf("expected error for invalid response %q", body)
		}
	}
}

func TestRunCLIFailsClosed(t *testing.T) {
	cases := []struct {
		name string
		args []string
		env  map[string]string
	}{
		{name: "missing token", args: nil, env: map[string]string{}},
		{name: "blank token", args: nil, env: map[string]string{tokenEnvVar: "   "}},
		{name: "bad url scheme", args: []string{"-url", "file:///etc/passwd"}, env: map[string]string{tokenEnvVar: "ok"}},
		{name: "url with userinfo", args: []string{"-url", "http://user:pass@127.0.0.1:18990/health"}, env: map[string]string{tokenEnvVar: "ok"}},
		{name: "bad controller url", args: []string{"-controller", "ftp://127.0.0.1:8000"}, env: map[string]string{tokenEnvVar: "ok"}},
		{name: "zero interval", args: []string{"-interval", "0s"}, env: map[string]string{tokenEnvVar: "ok"}},
		{name: "negative interval", args: []string{"-interval", "-1s"}, env: map[string]string{tokenEnvVar: "ok"}},
		{name: "positional args", args: []string{"extra"}, env: map[string]string{tokenEnvVar: "ok"}},
		{name: "both demo flags", args: []string{"-demo", "-demo-worker"}, env: map[string]string{tokenEnvVar: "ok"}},
		{name: "demo worker with token", args: []string{"-demo-worker"}, env: map[string]string{tokenEnvVar: "ok"}},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			var errBuf bytes.Buffer
			code := runCLI(tc.args, func(k string) string { return tc.env[k] }, &errBuf)
			if code == 0 {
				t.Fatalf("expected non-zero exit code for %s", tc.name)
			}
			if strings.Contains(errBuf.String(), "secret") {
				t.Fatalf("stderr leaked secret: %q", errBuf.String())
			}
		})
	}
}

func TestGenerateBootIDRandom(t *testing.T) {
	a, err := generateBootID()
	if err != nil {
		t.Fatalf("generateBootID() error = %v", err)
	}
	b, err := generateBootID()
	if err != nil {
		t.Fatalf("generateBootID() error = %v", err)
	}
	if len(a) != 32 || a == b {
		t.Fatalf("expected distinct 32-char hex boot IDs, got %q and %q", a, b)
	}
}

func TestDemoWorkerSecurity(t *testing.T) {
	var crashed atomic.Bool
	h := newDemoWorkerHandler(func() { crashed.Store(true) })

	// GET /health -> 200
	req := httptest.NewRequest(http.MethodGet, "http://127.0.0.1:18990/health", nil)
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("GET /health = %d, want 200", rec.Code)
	}

	// POST /health -> 405
	req = httptest.NewRequest(http.MethodPost, "http://127.0.0.1:18990/health", nil)
	rec = httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	if rec.Code != http.StatusMethodNotAllowed {
		t.Fatalf("POST /health = %d, want 405", rec.Code)
	}

	// GET /crash -> 405
	req = httptest.NewRequest(http.MethodGet, "http://127.0.0.1:18990/crash", nil)
	rec = httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	if rec.Code != http.StatusMethodNotAllowed || crashed.Load() {
		t.Fatalf("GET /crash = %d, crashed=%v", rec.Code, crashed.Load())
	}

	// Rejected /crash requests
	blocked := []struct {
		name       string
		remoteAddr string
		host       string
		origin     string
		fetchSite  string
	}{
		{name: "non-loopback remote", remoteAddr: "203.0.113.10:54321", host: "127.0.0.1:18990"},
		{name: "non-loopback host", remoteAddr: "127.0.0.1:54321", host: "evil.example:18990"},
		{name: "cross-origin evil", remoteAddr: "127.0.0.1:54321", host: "127.0.0.1:18990", origin: "http://evil.example"},
		{name: "cross-origin other port", remoteAddr: "127.0.0.1:54321", host: "127.0.0.1:18990", origin: "http://127.0.0.1:8000"},
		{name: "null origin", remoteAddr: "127.0.0.1:54321", host: "127.0.0.1:18990", origin: "null"},
		{name: "sec-fetch-site cross-site", remoteAddr: "127.0.0.1:54321", host: "127.0.0.1:18990", fetchSite: "cross-site"},
		{name: "sec-fetch-site same-site", remoteAddr: "127.0.0.1:54321", host: "127.0.0.1:18990", fetchSite: "same-site"},
	}
	for _, tc := range blocked {
		t.Run(tc.name, func(t *testing.T) {
			r := httptest.NewRequest(http.MethodPost, "http://"+tc.host+"/crash", nil)
			r.RemoteAddr = tc.remoteAddr
			r.Host = tc.host
			if tc.origin != "" {
				r.Header.Set("Origin", tc.origin)
			}
			if tc.fetchSite != "" {
				r.Header.Set("Sec-Fetch-Site", tc.fetchSite)
			}
			w := httptest.NewRecorder()
			h.ServeHTTP(w, r)
			if w.Code != http.StatusForbidden {
				t.Fatalf("%s: got %d, want 403", tc.name, w.Code)
			}
			if crashed.Load() {
				t.Fatalf("%s triggered crash", tc.name)
			}
		})
	}

	// Loopback POST /crash without browser headers -> 200 and crashes
	req = httptest.NewRequest(http.MethodPost, "http://127.0.0.1:18990/crash", nil)
	req.RemoteAddr = "127.0.0.1:54321"
	req.Host = "127.0.0.1:18990"
	rec = httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK || !crashed.Load() {
		t.Fatalf("loopback POST /crash = %d, crashed=%v", rec.Code, crashed.Load())
	}
}

func TestHelperWorkerProcess(t *testing.T) {
	if os.Getenv("NIGHTSHIFT_TEST_HELPER_WORKER") != "1" {
		return
	}
	// Fail immediately if the agent token leaked into the child env.
	if os.Getenv(tokenEnvVar) != "" {
		os.Exit(9)
	}
	// Wait until signalled or told to exit quickly.
	if os.Getenv("NIGHTSHIFT_TEST_EXIT_NOW") == "1" {
		os.Exit(1)
	}
	time.Sleep(10 * time.Second)
	os.Exit(0)
}

func TestSupervisorRestartOnlyWhenExitedAndManaged(t *testing.T) {
	exe, err := os.Executable()
	if err != nil {
		t.Fatalf("os.Executable: %v", err)
	}

	t.Run("non-managed ignores restart_worker", func(t *testing.T) {
		var errBuf bytes.Buffer
		ag := newAgent(agentConfig{
			HealthURL:     "http://127.0.0.1:1/health",
			ControllerURL: "http://127.0.0.1:1",
			Token:         "tok",
			Interval:      time.Second,
			Managed:       false,
			BootID:        "b1",
		}, nil, &errBuf)
		act := actionRestart
		ag.handleAction(&reportResponse{Action: &act})
		if !strings.Contains(errBuf.String(), "not in demo managed mode") {
			t.Fatalf("expected ignore log, got %q", errBuf.String())
		}
	})

	t.Run("unknown action ignored", func(t *testing.T) {
		var errBuf bytes.Buffer
		ag := newAgent(agentConfig{
			HealthURL:     "http://127.0.0.1:1/health",
			ControllerURL: "http://127.0.0.1:1",
			Token:         "tok",
			Interval:      time.Second,
			Managed:       true,
			BootID:        "b1",
		}, nil, &errBuf)
		act := "run_shell"
		ag.handleAction(&reportResponse{Action: &act})
		if !strings.Contains(errBuf.String(), "unknown controller action") {
			t.Fatalf("expected unknown action log, got %q", errBuf.String())
		}
	})

	t.Run("refuses restart while running and restarts once exited", func(t *testing.T) {
		sup := newWorkerSupervisor(
			exe,
			[]string{"-test.run=^TestHelperWorkerProcess$"},
			[]string{"NIGHTSHIFT_TEST_HELPER_WORKER=1"},
		)
		if err := sup.Start(); err != nil {
			t.Fatalf("Start: %v", err)
		}
		defer sup.Stop()

		if sup.Stopped() {
			t.Fatal("expected running child not to be stopped")
		}
		restarted, err := sup.RestartIfStopped()
		if err != nil || restarted {
			t.Fatalf("RestartIfStopped while running = (%v, %v), want (false, nil)", restarted, err)
		}

		// Now switch to an exiting child to simulate a crash -> restart cycle.
		sup.Stop()
		if !sup.Stopped() {
			t.Fatal("expected stopped after Stop()")
		}

		sup2 := newWorkerSupervisor(
			exe,
			[]string{"-test.run=^TestHelperWorkerProcess$"},
			[]string{"NIGHTSHIFT_TEST_HELPER_WORKER=1", "NIGHTSHIFT_TEST_EXIT_NOW=1"},
		)
		if err := sup2.Start(); err != nil {
			t.Fatalf("Start sup2: %v", err)
		}
		deadline := time.Now().Add(3 * time.Second)
		for !sup2.Stopped() && time.Now().Before(deadline) {
			time.Sleep(20 * time.Millisecond)
		}
		if !sup2.Stopped() {
			sup2.Stop()
			t.Fatal("expected child to exit on its own")
		}

		var mu sync.Mutex
		var reports []reportPayload
		controller := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			var rep reportPayload
			if err := json.NewDecoder(r.Body).Decode(&rep); err != nil {
				t.Errorf("decode report: %v", err)
				w.WriteHeader(http.StatusBadRequest)
				return
			}
			mu.Lock()
			reports = append(reports, rep)
			n := len(reports)
			mu.Unlock()
			w.Header().Set("Content-Type", "application/json")
			if n == 1 {
				_, _ = w.Write([]byte(`{"action":"restart_worker"}`))
				return
			}
			_, _ = w.Write([]byte(`{"action":null}`))
		}))
		defer controller.Close()

		// Update env so restarted child stays alive long enough to observe running state.
		sup2.mu.Lock()
		sup2.env = []string{"NIGHTSHIFT_TEST_HELPER_WORKER=1"}
		sup2.mu.Unlock()

		var errBuf bytes.Buffer
		ag := newAgent(agentConfig{
			HealthURL:     "http://127.0.0.1:1/health",
			ControllerURL: controller.URL,
			Token:         "tok",
			Interval:      time.Second,
			Managed:       true,
			BootID:        "b2",
		}, sup2, &errBuf)
		defer sup2.Stop()

		ag.step(context.Background())
		if sup2.Stopped() {
			t.Fatalf("expected child to be restarted after restart_worker, stderr=%q", errBuf.String())
		}
		ag.step(context.Background())

		mu.Lock()
		defer mu.Unlock()
		if len(reports) != 2 {
			t.Fatalf("expected 2 reports, got %d", len(reports))
		}
		if !reports[0].Managed || !reports[0].Stopped {
			t.Fatalf("first report = %+v, want managed=true stopped=true", reports[0])
		}
		if !reports[1].Managed || reports[1].Stopped {
			t.Fatalf("second report = %+v, want managed=true stopped=false", reports[1])
		}
	})
}

func TestAgentEnvIsolationForDefaultSupervisor(t *testing.T) {
	sup := newWorkerSupervisor("true", nil, nil)
	if sup.env == nil {
		t.Fatal("expected non-nil empty default child env")
	}
	if len(sup.env) != 0 {
		t.Fatalf("expected empty default child env, got %v", sup.env)
	}
	got := sanitizedChildEnv([]string{"PATH=/bin", tokenEnvVar + "=secret", "FOO=1"})
	if got == nil {
		t.Fatal("sanitized env must be non-nil")
	}
	for _, kv := range got {
		if strings.HasPrefix(kv, tokenEnvVar+"=") || kv == tokenEnvVar {
			t.Fatalf("token remained in child env: %v", got)
		}
	}
	if len(got) != 2 {
		t.Fatalf("unexpected sanitized env: %v", got)
	}
}

func TestDefaultSupervisorChildDoesNotInheritToken(t *testing.T) {
	t.Setenv(tokenEnvVar, "leak-me-not-token")
	sleepBin := "/bin/sleep"
	if _, err := os.Stat(sleepBin); err != nil {
		t.Fatalf("sleep binary: %v", err)
	}
	sup := newWorkerSupervisor(sleepBin, []string{"8"}, nil)
	if err := sup.Start(); err != nil {
		t.Fatalf("Start: %v", err)
	}
	defer sup.Stop()

	sup.mu.Lock()
	pid := 0
	if sup.cmd != nil && sup.cmd.Process != nil {
		pid = sup.cmd.Process.Pid
	}
	sup.mu.Unlock()
	if pid == 0 {
		t.Fatal("expected running child pid")
	}

	environ, err := os.ReadFile(fmt.Sprintf("/proc/%d/environ", pid))
	if err != nil {
		t.Fatalf("read child environ: %v", err)
	}
	if bytes.Contains(environ, []byte("leak-me-not-token")) || bytes.Contains(environ, []byte(tokenEnvVar+"=")) {
		t.Fatalf("child inherited agent token: %q", environ)
	}

	sup.Stop()
	if !sup.Stopped() {
		t.Fatal("expected child to be reaped after Stop")
	}
	if _, err := os.Stat(fmt.Sprintf("/proc/%d", pid)); err == nil {
		t.Fatalf("child pid %d still present after Stop", pid)
	}
}
