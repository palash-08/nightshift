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
	"sort"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
	"unicode"
	"unicode/utf8"
)

const (
	maxDynamicMonitors  = 25
	maxConcurrentProbes = 4
	minMonitorInterval  = 5 * time.Second
	minSchedulerSleep   = 50 * time.Millisecond
	maxSchedulerSleep   = 5 * time.Second
	maxLogBytes         = 2048
	maxRawLogBytes      = 4096
	maxReportLogBytes   = 24 * 1024
	maxSystemdOutBytes  = 256
	metricCacheTTL      = 2 * time.Second
	probeTimeout        = 2 * time.Second
	systemdProbeTimeout = 2500 * time.Millisecond
	systemctlBin        = "/usr/bin/systemctl"
	journalctlBin       = "/usr/bin/journalctl"
)

var (
	unitNameRE    = regexp.MustCompile(`^[a-zA-Z0-9@_][a-zA-Z0-9@_.-]{0,79}\.service$`)
	ansiEscapeRE  = regexp.MustCompile(`\x1b(?:\[[0-9;?]*[ -/]*[@-~]|\][^\x07\x1b]*(?:\x07|\x1b\\)|[@-Z\\-_])`)
	allowedMounts = map[string]bool{
		"/":     true,
		"/home": true,
		"/var":  true,
		"/tmp":  true,
	}
	metadataHosts = map[string]bool{
		"169.254.169.254":          true,
		"169.254.170.2":            true,
		"169.254.170.23":           true,
		"100.100.100.200":          true,
		"metadata.google.internal": true,
		"metadata.goog":            true,
		"fd00:ec2::254":            true,
	}
	errBlockedMetadataTarget = errors.New("blocked metadata address")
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

func isBlockedMetadataAddr(addr netip.Addr) bool {
	if !addr.IsValid() {
		return true
	}
	addr = addr.Unmap().WithZone("")
	if addr.IsUnspecified() || addr.IsLinkLocalUnicast() || addr.IsLinkLocalMulticast() {
		return true
	}
	return metadataHosts[addr.String()]
}

func isMetadataHost(host string) bool {
	clean := strings.TrimSuffix(strings.ToLower(strings.Trim(strings.TrimSpace(host), "[]")), ".")
	if metadataHosts[clean] {
		return true
	}
	if addr, err := netip.ParseAddr(clean); err == nil {
		return isBlockedMetadataAddr(addr)
	}
	return false
}

func metadataDialControl(_, address string, _ syscall.RawConn) error {
	ap, err := netip.ParseAddrPort(address)
	if err != nil {
		return fmt.Errorf("invalid dial address: %w", err)
	}
	if isBlockedMetadataAddr(ap.Addr()) {
		return errBlockedMetadataTarget
	}
	return nil
}

func newSafeDialer(timeout time.Duration) *net.Dialer {
	return &net.Dialer{
		Timeout:   timeout,
		KeepAlive: 30 * time.Second,
		Control:   metadataDialControl,
	}
}

func newMonitorTransport() *http.Transport {
	dialer := newSafeDialer(probeTimeout)
	return &http.Transport{
		DialContext:           dialer.DialContext,
		MaxIdleConns:          16,
		MaxIdleConnsPerHost:   4,
		IdleConnTimeout:       30 * time.Second,
		TLSHandshakeTimeout:   probeTimeout,
		ResponseHeaderTimeout: probeTimeout,
		ExpectContinueTimeout: 1 * time.Second,
	}
}

// boundedWriter retains at most limit bytes while reporting full writes so child
// processes never hit SIGPIPE or drop output on truncation.
type boundedWriter struct {
	limit int
	buf   bytes.Buffer
}

func (w *boundedWriter) Write(p []byte) (int, error) {
	if rem := w.limit - w.buf.Len(); rem > 0 {
		if len(p) > rem {
			w.buf.Write(p[:rem])
		} else {
			w.buf.Write(p)
		}
	}
	return len(p), nil
}

func stripControlRunes(s string, keepNewline bool) string {
	s = ansiEscapeRE.ReplaceAllString(s, "")
	var b strings.Builder
	b.Grow(len(s))
	for _, r := range s {
		switch {
		case r == utf8.RuneError:
			b.WriteByte(' ')
		case r == '\n' && keepNewline:
			b.WriteByte('\n')
		case r == '\n' || r == '\r' || r == '\t':
			b.WriteByte(' ')
		case r < 32 || r == 127 || unicode.IsControl(r) || unicode.Is(unicode.Cf, r):
			b.WriteByte(' ')
		default:
			b.WriteRune(r)
		}
	}
	return b.String()
}

func sanitizeMonitorLog(raw string) string {
	clean := stripControlRunes(raw, true)
	var b strings.Builder
	b.Grow(min(len(clean), maxLogBytes))
	for _, r := range clean {
		n := utf8.RuneLen(r)
		if n < 0 {
			continue
		}
		if b.Len()+n > maxLogBytes {
			break
		}
		b.WriteRune(r)
	}
	return strings.TrimSpace(b.String())
}

func clampDetail(text string) string {
	clean := strings.TrimSpace(stripControlRunes(text, false))
	if clean == "" {
		return "unknown"
	}
	const maxDetailRunes = 160
	runes := []rune(clean)
	if len(runes) > maxDetailRunes {
		return strings.TrimSpace(string(runes[:maxDetailRunes]))
	}
	return clean
}

func systemdChildEnv(base []string) []string {
	cleaned := sanitizedChildEnv(base)
	out := make([]string, 0, len(cleaned)+3)
	for _, kv := range cleaned {
		if strings.HasPrefix(kv, "SYSTEMD_PAGER=") ||
			strings.HasPrefix(kv, "SYSTEMD_COLORS=") ||
			strings.HasPrefix(kv, "LC_ALL=") {
			continue
		}
		out = append(out, kv)
	}
	return append(out, "SYSTEMD_PAGER=cat", "SYSTEMD_COLORS=0", "LC_ALL=C")
}

func resolveBinary(absPath, fallbackName string) (string, error) {
	if info, err := os.Stat(absPath); err == nil && !info.IsDir() {
		return absPath, nil
	}
	return exec.LookPath(fallbackName)
}

func configureSubprocess(cmd *exec.Cmd) {
	cmd.Env = systemdChildEnv(os.Environ())
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	cmd.WaitDelay = 500 * time.Millisecond
	cmd.Cancel = func() error {
		if cmd.Process == nil || cmd.Process.Pid <= 0 {
			return os.ErrProcessDone
		}
		err := syscall.Kill(-cmd.Process.Pid, syscall.SIGKILL)
		if errors.Is(err, syscall.ESRCH) {
			return os.ErrProcessDone
		}
		return err
	}
}

// metricSampler caches /proc and statfs readings briefly per metric so multiple rules share one kernel read.
type metricSampler struct {
	mu       sync.Mutex
	cpuMu    sync.Mutex
	cpuAt    time.Time
	memAt    time.Time
	diskAt   map[string]time.Time
	hasCPU   bool
	cpuTotal uint64
	cpuIdle  uint64
	cpuPct   float64
	memPct   float64
	diskPct  map[string]float64
}

func newMetricSampler() *metricSampler {
	return &metricSampler{
		diskAt:  make(map[string]time.Time),
		diskPct: make(map[string]float64),
	}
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
	total, avail, err := readMemInfo()
	if err != nil {
		return 0, err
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
	blockSize := int64(st.Frsize)
	if blockSize <= 0 {
		blockSize = int64(st.Bsize)
	}
	if blockSize <= 0 {
		return 0, errors.New("invalid filesystem block size")
	}
	bsize := uint64(blockSize)
	total := st.Blocks * bsize
	if total == 0 {
		return 0, errors.New("zero filesystem size")
	}
	avail := st.Bavail * bsize
	used := total - min(avail, total)
	return round1(100 * float64(used) / float64(total)), nil
}

func round1(v float64) float64 {
	if math.IsNaN(v) || math.IsInf(v, 0) {
		return 0
	}
	return math.Round(v*10) / 10
}

func (m *metricSampler) sample(ctx context.Context, metric, mount string) (float64, error) {
	switch metric {
	case "cpu_percent":
		return m.sampleCPU(ctx)
	case "memory_percent":
		m.mu.Lock()
		defer m.mu.Unlock()
		now := time.Now()
		if m.memAt.IsZero() || now.Sub(m.memAt) >= metricCacheTTL {
			pct, err := readMemoryPercent()
			if err != nil {
				return 0, err
			}
			m.memPct = pct
			m.memAt = now
		}
		return m.memPct, nil
	case "disk_percent":
		m.mu.Lock()
		defer m.mu.Unlock()
		now := time.Now()
		if at, ok := m.diskAt[mount]; ok && now.Sub(at) < metricCacheTTL {
			return m.diskPct[mount], nil
		}
		pct, err := readDiskPercent(mount)
		if err != nil {
			return 0, err
		}
		m.diskPct[mount] = pct
		m.diskAt[mount] = now
		return pct, nil
	default:
		return 0, errors.New("unsupported metric")
	}
}

func (m *metricSampler) sampleCPU(ctx context.Context) (float64, error) {
	// Serialize CPU samples without holding mu during /proc reads or the
	// initial 150ms sampling window, so memory/disk probes never block on it.
	m.cpuMu.Lock()
	defer m.cpuMu.Unlock()

	m.mu.Lock()
	now := time.Now()
	if !m.cpuAt.IsZero() && now.Sub(m.cpuAt) < metricCacheTTL && m.hasCPU {
		pct := m.cpuPct
		m.mu.Unlock()
		return pct, nil
	}
	hasCPU := m.hasCPU
	prevTotal := m.cpuTotal
	prevIdle := m.cpuIdle
	prevPct := m.cpuPct
	m.mu.Unlock()

	t1, i1, err := readCPUTimes()
	if err != nil {
		return 0, err
	}
	total, idle, pct := prevTotal, prevIdle, prevPct
	if !hasCPU {
		timer := time.NewTimer(150 * time.Millisecond)
		select {
		case <-ctx.Done():
			timer.Stop()
			return 0, ctx.Err()
		case <-timer.C:
			timer.Stop()
		}
		t2, i2, err := readCPUTimes()
		if err != nil {
			return 0, err
		}
		total, idle = t2, i2
		if t2 > t1 && i2 >= i1 {
			dt := t2 - t1
			di := min(i2-i1, dt)
			pct = round1(100 * float64(dt-di) / float64(dt))
		}
	} else if t1 > prevTotal && i1 >= prevIdle {
		dt := t1 - prevTotal
		di := min(i1-prevIdle, dt)
		pct = round1(100 * float64(dt-di) / float64(dt))
		total, idle = t1, i1
	} else if t1 < prevTotal || i1 < prevIdle {
		total, idle = t1, i1
	}

	m.mu.Lock()
	m.cpuTotal, m.cpuIdle, m.hasCPU = total, idle, true
	m.cpuPct = pct
	m.cpuAt = time.Now()
	m.mu.Unlock()
	return pct, nil
}

type monitorRunner struct {
	transport *http.Transport
	client    *http.Client
	sampler   *metricSampler
	stderr    io.Writer
	wakeCh    chan struct{}

	mu            sync.Mutex
	hasConfig     bool
	configVersion int
	specs         map[string]monitorSpec
	nextRun       map[string]time.Time
	inFlight      map[string]bool
	results       map[string]monitorResult
	prevHealthy   map[string]bool
	logCaptured   map[string]bool
	lastChecked   map[string]int64
	specEpoch     map[string]uint64
	nextEpoch     uint64
}

func newMonitorRunner(stderr io.Writer) *monitorRunner {
	if stderr == nil {
		stderr = io.Discard
	}
	transport := newMonitorTransport()
	client := &http.Client{
		Transport: transport,
		Timeout:   probeTimeout,
		CheckRedirect: func(*http.Request, []*http.Request) error {
			return http.ErrUseLastResponse
		},
	}
	return &monitorRunner{
		transport:   transport,
		client:      client,
		sampler:     newMetricSampler(),
		stderr:      stderr,
		wakeCh:      make(chan struct{}, 1),
		specs:       make(map[string]monitorSpec),
		nextRun:     make(map[string]time.Time),
		inFlight:    make(map[string]bool),
		results:     make(map[string]monitorResult),
		prevHealthy: make(map[string]bool),
		logCaptured: make(map[string]bool),
		lastChecked: make(map[string]int64),
		specEpoch:   make(map[string]uint64),
	}
}

func (r *monitorRunner) Close() {
	if r.transport != nil {
		r.transport.CloseIdleConnections()
	}
}

func (r *monitorRunner) wake() {
	select {
	case r.wakeCh <- struct{}{}:
	default:
	}
}

func specEqual(a, b monitorSpec) bool {
	if a.ID != b.ID || a.Kind != b.Kind || a.Target != b.Target || a.Interval != b.Interval || a.Paused != b.Paused {
		return false
	}
	if (a.Threshold == nil) != (b.Threshold == nil) {
		return false
	}
	if a.Threshold != nil && *a.Threshold != *b.Threshold {
		return false
	}
	if (a.Mount == nil) != (b.Mount == nil) {
		return false
	}
	if a.Mount != nil && *a.Mount != *b.Mount {
		return false
	}
	return true
}

func (r *monitorRunner) version() int {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.configVersion
}

func (r *monitorRunner) applyConfig(version int, list []monitorSpec) {
	r.mu.Lock()
	if r.hasConfig && version == r.configVersion {
		r.mu.Unlock()
		return
	}
	if version < r.configVersion {
		fmt.Fprintf(r.stderr, "config_version moved backwards (%d -> %d); applying authoritative controller config\n", r.configVersion, version)
	}
	if len(list) > maxDynamicMonitors {
		list = list[:maxDynamicMonitors]
	}
	nextSpecs := make(map[string]monitorSpec, len(list))
	now := time.Now()
	changed := false
	for _, spec := range list {
		if spec.ID == "" || spec.Paused {
			continue
		}
		nextSpecs[spec.ID] = spec
		prev, existed := r.specs[spec.ID]
		if !existed || !specEqual(prev, spec) {
			r.nextRun[spec.ID] = now
			r.nextEpoch++
			r.specEpoch[spec.ID] = r.nextEpoch
			delete(r.logCaptured, spec.ID)
			changed = true
		}
	}
	for id := range r.results {
		if _, ok := nextSpecs[id]; !ok {
			delete(r.results, id)
		}
	}
	for id := range r.logCaptured {
		if _, ok := nextSpecs[id]; !ok {
			delete(r.logCaptured, id)
		}
	}
	for id := range r.nextRun {
		if _, ok := nextSpecs[id]; !ok {
			delete(r.nextRun, id)
		}
	}
	for id := range r.prevHealthy {
		if _, ok := nextSpecs[id]; !ok {
			delete(r.prevHealthy, id)
		}
	}
	for id := range r.lastChecked {
		if _, ok := nextSpecs[id]; !ok {
			delete(r.lastChecked, id)
		}
	}
	for id := range r.specEpoch {
		if _, ok := nextSpecs[id]; !ok {
			delete(r.specEpoch, id)
		}
	}
	r.specs = nextSpecs
	r.configVersion = version
	r.hasConfig = true
	r.mu.Unlock()

	if changed {
		r.wake()
	}
}

func (r *monitorRunner) snapshot() []monitorResult {
	r.mu.Lock()
	defer r.mu.Unlock()
	out := make([]monitorResult, 0, len(r.results))
	for id, res := range r.results {
		if _, ok := r.specs[id]; ok {
			out = append(out, res)
		}
	}
	// Send oldest checked results first so excess logs drain fairly across reports.
	sort.Slice(out, func(i, j int) bool {
		if out[i].CheckedAt != out[j].CheckedAt {
			return out[i].CheckedAt < out[j].CheckedAt
		}
		return out[i].ID < out[j].ID
	})
	logBudget := maxReportLogBytes
	for i := range out {
		if out[i].Log == "" {
			continue
		}
		if len(out[i].Log) <= logBudget {
			logBudget -= len(out[i].Log)
		} else {
			// Leave r.results[id].Log intact so unsent logs retry next report and ackLogs matches sent logs.
			out[i].Log = ""
		}
	}
	return out
}

func (r *monitorRunner) ackLogs(sent []monitorResult) {
	r.mu.Lock()
	defer r.mu.Unlock()
	for _, s := range sent {
		if s.Log == "" {
			continue
		}
		cur, ok := r.results[s.ID]
		if ok && cur.CheckedAt == s.CheckedAt && cur.Log == s.Log {
			cur.Log = ""
			r.results[s.ID] = cur
		}
	}
}

func (r *monitorRunner) runLoop(ctx context.Context) {
	sem := make(chan struct{}, maxConcurrentProbes)
	var wg sync.WaitGroup
	defer wg.Wait()

	for {
		if ctx.Err() != nil {
			return
		}
		wait := r.dispatchDue(ctx, sem, &wg)
		timer := time.NewTimer(wait)
		select {
		case <-ctx.Done():
			timer.Stop()
			return
		case <-r.wakeCh:
			timer.Stop()
		case <-timer.C:
		}
	}
}

func (r *monitorRunner) dispatchDue(ctx context.Context, sem chan struct{}, wg *sync.WaitGroup) time.Duration {
	type dueItem struct {
		spec     monitorSpec
		epoch    uint64
		fetchLog bool
	}

	now := time.Now()
	var due []dueItem
	earliest := maxSchedulerSleep

	r.mu.Lock()
	for id, spec := range r.specs {
		if r.inFlight[id] {
			continue
		}
		next, ok := r.nextRun[id]
		if !ok || !now.Before(next) {
			interval := time.Duration(spec.Interval) * time.Second
			if interval < minMonitorInterval {
				interval = minMonitorInterval
			}
			r.nextRun[id] = now.Add(interval)
			r.inFlight[id] = true
			ph, hasPrev := r.prevHealthy[id]
			due = append(due, dueItem{
				spec:     spec,
				epoch:    r.specEpoch[id],
				fetchLog: !hasPrev || ph || !r.logCaptured[id],
			})
			if interval < earliest {
				earliest = interval
			}
		} else if rem := next.Sub(now); rem < earliest {
			earliest = rem
		}
	}
	r.mu.Unlock()

	for _, item := range due {
		wg.Add(1)
		go func(it dueItem) {
			defer wg.Done()
			defer func() {
				r.mu.Lock()
				delete(r.inFlight, it.spec.ID)
				r.mu.Unlock()
				// Wake the scheduler after every completion so queued probes can
				// drain and overdue monitors re-dispatch immediately.
				r.wake()
			}()

			select {
			case sem <- struct{}{}:
				defer func() { <-sem }()
			case <-ctx.Done():
				return
			}
			if ctx.Err() != nil {
				return
			}
			res := r.execute(ctx, it.spec, it.fetchLog)
			if ctx.Err() != nil || res.ID == "" {
				return
			}
			nowMs := time.Now().UnixMilli()
			r.mu.Lock()
			if _, ok := r.specs[res.ID]; ok && r.specEpoch[res.ID] == it.epoch {
				if last := r.lastChecked[res.ID]; nowMs <= last {
					nowMs = last + 1
				}
				r.lastChecked[res.ID] = nowMs
				res.CheckedAt = nowMs
				r.prevHealthy[res.ID] = res.Healthy
				if res.Healthy {
					delete(r.logCaptured, res.ID)
				} else if it.fetchLog {
					if res.Log != "" {
						r.logCaptured[res.ID] = true
					} else {
						delete(r.logCaptured, res.ID)
					}
				}
				r.results[res.ID] = res
			}
			r.mu.Unlock()
		}(item)
	}

	if earliest < minSchedulerSleep {
		return minSchedulerSleep
	}
	return earliest
}

func (r *monitorRunner) execute(ctx context.Context, spec monitorSpec, fetchLog bool) monitorResult {
	switch spec.Kind {
	case "http":
		return r.probeHTTP(ctx, spec)
	case "tcp":
		return r.probeTCP(ctx, spec)
	case "metric":
		return r.probeMetric(ctx, spec)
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
		if errors.Is(err, errBlockedMetadataTarget) {
			return monitorResult{ID: spec.ID, Healthy: false, Detail: "blocked target"}
		}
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
	pctx, cancel := context.WithTimeout(ctx, probeTimeout)
	defer cancel()
	dialer := newSafeDialer(probeTimeout)
	conn, err := dialer.DialContext(pctx, "tcp", spec.Target)
	if err != nil {
		if errors.Is(err, errBlockedMetadataTarget) {
			return monitorResult{ID: spec.ID, Healthy: false, Detail: "blocked target"}
		}
		return monitorResult{ID: spec.ID, Healthy: false, Detail: "port closed"}
	}
	_ = conn.Close()
	return monitorResult{ID: spec.ID, Healthy: true, Detail: "TCP open"}
}

func (r *monitorRunner) probeMetric(ctx context.Context, spec monitorSpec) monitorResult {
	mount := "/"
	if spec.Mount != nil && *spec.Mount != "" {
		mount = *spec.Mount
	}
	threshold := 90.0
	if spec.Threshold != nil {
		if math.IsNaN(*spec.Threshold) || math.IsInf(*spec.Threshold, 0) {
			return monitorResult{ID: spec.ID, Healthy: false, Detail: "invalid threshold"}
		}
		threshold = *spec.Threshold
	}
	val, err := r.sampler.sample(ctx, spec.Target, mount)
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
	systemctlPath, err := resolveBinary(systemctlBin, "systemctl")
	if err != nil {
		return monitorResult{ID: spec.ID, Healthy: false, Detail: "unknown"}
	}
	pctx, cancel := context.WithTimeout(ctx, systemdProbeTimeout)
	defer cancel()
	cmd := exec.CommandContext(pctx, systemctlPath, "--no-ask-password", "is-active", "--", spec.Target)
	configureSubprocess(cmd)
	stdout := &boundedWriter{limit: maxSystemdOutBytes}
	cmd.Stdout = stdout
	err = cmd.Run()
	state := strings.TrimSpace(stdout.buf.String())
	if err == nil && state == "active" {
		return monitorResult{ID: spec.ID, Healthy: true, Detail: "active"}
	}
	if err != nil {
		var exitErr *exec.ExitError
		if !errors.As(err, &exitErr) || state == "" {
			state = "unknown"
		}
	} else if state == "" {
		state = "unknown"
	}
	res := monitorResult{ID: spec.ID, Healthy: false, Detail: clampDetail(state)}
	// systemctl and journalctl share one deadline so a slow failing probe cannot
	// exceed the report interval or stack two full timeouts.
	if fetchLog && state != "unknown" && pctx.Err() == nil {
		journalctlPath, err := resolveBinary(journalctlBin, "journalctl")
		if err != nil {
			return res
		}
		lbuf := &boundedWriter{limit: maxRawLogBytes}
		jcmd := exec.CommandContext(pctx, journalctlPath, "--unit="+spec.Target, "-n", "15", "--no-pager", "-o", "cat")
		configureSubprocess(jcmd)
		jcmd.Stdout = lbuf
		if err := jcmd.Run(); err == nil && lbuf.buf.Len() > 0 {
			res.Log = sanitizeMonitorLog(lbuf.buf.String())
		}
	}
	return res
}
