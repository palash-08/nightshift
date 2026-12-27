package main

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"math"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"os"
	"os/exec"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
)

const (
	maxDynamicMonitors  = 25
	maxConcurrentProbes = 4
	minMonitorInterval  = 5 * time.Second
	maxLogBytes         = 2048
	metricCacheTTL      = 2 * time.Second
	probeTimeout        = 2 * time.Second
)

var (
	unitNameRE = regexp.MustCompile(`^[a-zA-Z0-9@_.-]{1,80}\.service$`)
	allowedMounts = map[string]bool{
		"/":     true,
		"/home": true,
		"/var":  true,
		"/tmp":  true,
	}
	metadataHosts = map[string]bool{
		"169.254.169.254":         true,
		"100.100.100.200":         true,
		"metadata.google.internal": true,
		"metadata.goog":           true,
		"fd00:ec2::254":           true,
	}
)

type monitorSpec struct {
	ID        string   `json:"id"`
	Name      string   `json:"name"`
	Kind      string   `json:"kind"`
	Target    string   `json:"target"`
	Interval  int      `json:"interval"`
	Threshold *float64 `json:"threshold"`
	Mount     *string  `json:"mount"`
	Paused    bool     `json:"paused"`
}

type monitorResult struct {
	ID        string   `json:"id"`
	Healthy   bool     `json:"healthy"`
	Detail    string   `json:"detail"`
	Value     *float64 `json:"value,omitempty"`
	Log       string   `json:"log,omitempty"`
	CheckedAt int64    `json:"checked_at"`
}

func isMetadataHost(host string) bool {
	clean := strings.TrimSuffix(strings.ToLower(strings.Trim(strings.TrimSpace(host), "[]")), ".")
	if metadataHosts[clean] {
		return true
	}
	if addr, err := netip.ParseAddr(clean); err == nil {
		return metadataHosts[addr.String()]
	}
	return false
}

func sanitizeMonitorLog(raw string) string {
	var b strings.Builder
	b.Grow(min(len(raw), maxLogBytes))
	for i := 0; i < len(raw) && b.Len() < maxLogBytes; i++ {
		c := raw[i]
		if c == '\n' || (c >= 32 && c < 127) {
			b.WriteByte(c)
		} else {
			b.WriteByte(' ')
		}
	}
	return strings.TrimSpace(b.String())
}

func clampDetail(text string) string {
	clean := strings.TrimSpace(strings.ReplaceAll(text, "\n", " "))
	if clean == "" {
		return "unknown"
	}
	if len(clean) > 160 {
		return clean[:160]
	}
	return clean
}

// metricSampler caches /proc and statfs readings briefly so multiple rules share one kernel read.
type metricSampler struct {
	mu       sync.Mutex
	lastRead time.Time
	hasCPU   bool
	cpuTotal uint64
	cpuIdle  uint64
	cpuPct   float64
	memPct   float64
	diskPct  map[string]float64
}

func newMetricSampler() *metricSampler {
	return &metricSampler{diskPct: make(map[string]float64)}
}

func readCPUTimes() (uint64, uint64, error) {
	data, err := os.ReadFile("/proc/stat")
	if err != nil {
		return 0, 0, err
	}
	line, _, _ := strings.Cut(string(data), "\n")
	fields := strings.Fields(line)
	if len(fields) < 5 || fields[0] != "cpu" {
		return 0, 0, errors.New("unexpected /proc/stat format")
	}
	var total, idle uint64
	for i := 1; i < len(fields); i++ {
		v, err := strconv.ParseUint(fields[i], 10, 64)
		if err != nil {
			return 0, 0, err
		}
		total += v
		if i == 4 || i == 5 {
			idle += v
		}
	}
	return total, idle, nil
}

func readMemoryPercent() (float64, error) {
	data, err := os.ReadFile("/proc/meminfo")
	if err != nil {
		return 0, err
	}
	var total, avail uint64
	for _, line := range strings.Split(string(data), "\n") {
		fields := strings.Fields(line)
		if len(fields) < 2 {
			continue
		}
		switch fields[0] {
		case "MemTotal:":
			total, _ = strconv.ParseUint(fields[1], 10, 64)
		case "MemAvailable:":
			avail, _ = strconv.ParseUint(fields[1], 10, 64)
		}
	}
	if total == 0 {
		return 0, errors.New("MemTotal missing")
	}
	used := total - min(avail, total)
	return round1(100 * float64(used) / float64(total)), nil
}

func readDiskPercent(mount string) (float64, error) {
	if !allowedMounts[mount] {
		return 0, errors.New("mount not allowed")
	}
	var st syscall.Statfs_t
	if err := syscall.Statfs(mount, &st); err != nil {
		return 0, err
	}
	total := st.Blocks * uint64(st.Bsize)
	if total == 0 {
		return 0, errors.New("zero filesystem size")
	}
	avail := st.Bavail * uint64(st.Bsize)
	used := total - min(avail, total)
	return round1(100 * float64(used) / float64(total)), nil
}

func round1(v float64) float64 {
	if math.IsNaN(v) || math.IsInf(v, 0) {
		return 0
	}
	return math.Round(v*10) / 10
}

func (m *metricSampler) sample(metric, mount string) (float64, error) {
	m.mu.Lock()
	defer m.mu.Unlock()

	now := time.Now()
	stale := m.lastRead.IsZero() || now.Sub(m.lastRead) >= metricCacheTTL
	if metric == "cpu_percent" && (stale || !m.hasCPU) {
		t1, i1, err := readCPUTimes()
		if err != nil {
			return 0, err
		}
		if !m.hasCPU {
			time.Sleep(150 * time.Millisecond)
			t2, i2, err := readCPUTimes()
			if err != nil {
				return 0, err
			}
			m.cpuTotal, m.cpuIdle, m.hasCPU = t2, i2, true
			if dt := t2 - t1; dt > 0 {
				di := min(i2-i1, dt)
				m.cpuPct = round1(100 * float64(dt-di) / float64(dt))
			}
		} else if dt := t1 - m.cpuTotal; dt > 0 {
			di := min(i1-m.cpuIdle, dt)
			m.cpuPct = round1(100 * float64(dt-di) / float64(dt))
			m.cpuTotal, m.cpuIdle = t1, i1
		}
		m.lastRead = now
	}
	if metric == "memory_percent" && (stale || m.memPct == 0) {
		pct, err := readMemoryPercent()
		if err != nil {
			return 0, err
		}
		m.memPct = pct
		m.lastRead = now
	}
	if metric == "disk_percent" {
		if stale {
			clear(m.diskPct)
			m.lastRead = now
		}
		if v, ok := m.diskPct[mount]; ok {
			return v, nil
		}
		pct, err := readDiskPercent(mount)
		if err != nil {
			return 0, err
		}
		m.diskPct[mount] = pct
		return pct, nil
	}
	switch metric {
	case "cpu_percent":
		return m.cpuPct, nil
	case "memory_percent":
		return m.memPct, nil
	default:
		return 0, errors.New("unsupported metric")
	}
}

type monitorRunner struct {
	client  *http.Client
	sampler *metricSampler

	mu            sync.Mutex
	configVersion int
	specs         map[string]monitorSpec
	nextRun       map[string]time.Time
	results       map[string]monitorResult
	prevHealthy   map[string]bool
}

func newMonitorRunner(client *http.Client) *monitorRunner {
	return &monitorRunner{
		client:      client,
		sampler:     newMetricSampler(),
		specs:       make(map[string]monitorSpec),
		nextRun:     make(map[string]time.Time),
		results:     make(map[string]monitorResult),
		prevHealthy: make(map[string]bool),
	}
}

func (r *monitorRunner) version() int {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.configVersion
}

func (r *monitorRunner) applyConfig(version int, list []monitorSpec) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if version < r.configVersion {
		return
	}
	if len(list) > maxDynamicMonitors {
		list = list[:maxDynamicMonitors]
	}
	nextSpecs := make(map[string]monitorSpec, len(list))
	now := time.Now()
	for _, spec := range list {
		if spec.ID == "" || spec.Paused {
			continue
		}
		nextSpecs[spec.ID] = spec
		prev, existed := r.specs[spec.ID]
		if !existed || prev.Kind != spec.Kind || prev.Target != spec.Target || prev.Interval != spec.Interval {
			r.nextRun[spec.ID] = now
		}
	}
	for id := range r.results {
		if _, ok := nextSpecs[id]; !ok {
			delete(r.results, id)
			delete(r.nextRun, id)
			delete(r.prevHealthy, id)
		}
	}
	r.specs = nextSpecs
	r.configVersion = version
}

func (r *monitorRunner) runDue(ctx context.Context) []monitorResult {
	now := time.Now()
	r.mu.Lock()
	due := make([]monitorSpec, 0, len(r.specs))
	prevMap := make(map[string]bool, len(r.specs))
	hasPrev := make(map[string]bool, len(r.specs))
	for id, spec := range r.specs {
		if next, ok := r.nextRun[id]; !ok || !now.Before(next) {
			due = append(due, spec)
			interval := time.Duration(spec.Interval) * time.Second
			if interval < minMonitorInterval {
				interval = minMonitorInterval
			}
			r.nextRun[id] = now.Add(interval)
			if ph, ok := r.prevHealthy[id]; ok {
				prevMap[id] = ph
				hasPrev[id] = true
			}
		}
	}
	r.mu.Unlock()

	if len(due) > 0 {
		sem := make(chan struct{}, maxConcurrentProbes)
		var wg sync.WaitGroup
		fresh := make([]monitorResult, len(due))
		for i, spec := range due {
			wg.Add(1)
			go func(idx int, s monitorSpec) {
				defer wg.Done()
				select {
				case sem <- struct{}{}:
					defer func() { <-sem }()
				case <-ctx.Done():
					return
				}
				fetchLog := !hasPrev[s.ID] || prevMap[s.ID]
				res := r.execute(ctx, s, fetchLog)
				res.CheckedAt = time.Now().UnixMilli()
				fresh[idx] = res
			}(i, spec)
		}
		wg.Wait()

		r.mu.Lock()
		for _, res := range fresh {
			if res.ID == "" {
				continue
			}
			if _, ok := r.specs[res.ID]; !ok {
				continue
			}
			r.prevHealthy[res.ID] = res.Healthy
			r.results[res.ID] = res
		}
		r.mu.Unlock()
	}

	r.mu.Lock()
	defer r.mu.Unlock()
	out := make([]monitorResult, 0, len(r.results))
	for id, res := range r.results {
		if _, ok := r.specs[id]; ok {
			out = append(out, res)
			// Only send failure log snippet once per failure transition.
			if res.Log != "" {
				res.Log = ""
				r.results[id] = res
			}
		}
	}
	return out
}

func (r *monitorRunner) execute(ctx context.Context, spec monitorSpec, fetchLog bool) monitorResult {
	switch spec.Kind {
	case "http":
		return r.probeHTTP(ctx, spec)
	case "tcp":
		return r.probeTCP(ctx, spec)
	case "metric":
		return r.probeMetric(spec)
	case "systemd":
		return r.probeSystemd(ctx, spec, fetchLog)
	default:
		return monitorResult{ID: spec.ID, Healthy: false, Detail: "unsupported kind"}
	}
}

func (r *monitorRunner) probeHTTP(ctx context.Context, spec monitorSpec) monitorResult {
	u, err := url.Parse(spec.Target)
	if err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.Host == "" || u.User != nil {
		return monitorResult{ID: spec.ID, Healthy: false, Detail: "invalid URL"}
	}
	if isMetadataHost(u.Hostname()) {
		return monitorResult{ID: spec.ID, Healthy: false, Detail: "blocked target"}
	}
	pctx, cancel := context.WithTimeout(ctx, probeTimeout)
	defer cancel()
	req, err := http.NewRequestWithContext(pctx, http.MethodGet, spec.Target, nil)
	if err != nil {
		return monitorResult{ID: spec.ID, Healthy: false, Detail: "unreachable"}
	}
	resp, err := r.client.Do(req)
	if err != nil {
		return monitorResult{ID: spec.ID, Healthy: false, Detail: "unreachable"}
	}
	defer resp.Body.Close()
	_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, maxProbeBodyBytes))
	if resp.StatusCode == http.StatusOK {
		return monitorResult{ID: spec.ID, Healthy: true, Detail: detailHTTP200}
	}
	return monitorResult{ID: spec.ID, Healthy: false, Detail: fmt.Sprintf("HTTP %d", resp.StatusCode)}
}

func (r *monitorRunner) probeTCP(ctx context.Context, spec monitorSpec) monitorResult {
	host, _, err := net.SplitHostPort(spec.Target)
	if err != nil || isMetadataHost(host) {
		return monitorResult{ID: spec.ID, Healthy: false, Detail: "blocked or invalid target"}
	}
	dialer := net.Dialer{Timeout: probeTimeout}
	conn, err := dialer.DialContext(ctx, "tcp", spec.Target)
	if err != nil {
		return monitorResult{ID: spec.ID, Healthy: false, Detail: "port closed"}
	}
	_ = conn.Close()
	return monitorResult{ID: spec.ID, Healthy: true, Detail: "TCP open"}
}

func (r *monitorRunner) probeMetric(spec monitorSpec) monitorResult {
	mount := "/"
	if spec.Mount != nil && *spec.Mount != "" {
		mount = *spec.Mount
	}
	threshold := 90.0
	if spec.Threshold != nil {
		threshold = *spec.Threshold
	}
	val, err := r.sampler.sample(spec.Target, mount)
	if err != nil {
		return monitorResult{ID: spec.ID, Healthy: false, Detail: clampDetail("metric error: " + err.Error())}
	}
	healthy := val < threshold
	op := "<"
	if !healthy {
		op = ">="
	}
	detail := fmt.Sprintf("%.1f%% (%s %g%%)", val, op, threshold)
	v := val
	return monitorResult{ID: spec.ID, Healthy: healthy, Detail: detail, Value: &v}
}

func (r *monitorRunner) probeSystemd(ctx context.Context, spec monitorSpec, fetchLog bool) monitorResult {
	if !unitNameRE.MatchString(spec.Target) {
		return monitorResult{ID: spec.ID, Healthy: false, Detail: "invalid unit"}
	}
	pctx, cancel := context.WithTimeout(ctx, probeTimeout)
	defer cancel()
	out, err := exec.CommandContext(pctx, "systemctl", "is-active", spec.Target).Output()
	state := strings.TrimSpace(string(out))
	if err == nil && state == "active" {
		return monitorResult{ID: spec.ID, Healthy: true, Detail: "active"}
	}
	if state == "" {
		state = "inactive"
	}
	res := monitorResult{ID: spec.ID, Healthy: false, Detail: clampDetail(state)}
	if fetchLog {
		lctx, lcancel := context.WithTimeout(ctx, probeTimeout)
		defer lcancel()
		var buf bytes.Buffer
		cmd := exec.CommandContext(lctx, "journalctl", "--unit="+spec.Target, "-n", "15", "--no-pager", "-o", "cat")
		cmd.Stdout = &buf
		if err := cmd.Run(); err == nil && buf.Len() > 0 {
			res.Log = sanitizeMonitorLog(buf.String())
		}
	}
	return res
}
