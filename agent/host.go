package main

import (
	"context"
	"errors"
	"math"
	"os"
	"runtime"
	"sort"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
)

const (
	hostSampleTTL = 10 * time.Second
	maxTopProcs   = 5
	linuxClkTck   = 100.0
)

type procSummary struct {
	Name  string  `json:"name"`
	CPU   float64 `json:"cpu"`
	MemMB float64 `json:"mem_mb"`
}

type hostSummary struct {
	CPUPct  float64       `json:"cpu_pct"`
	MemPct  float64       `json:"mem_pct"`
	MemGB   float64       `json:"mem_gb"`
	TotalGB float64       `json:"total_gb"`
	DiskPct float64       `json:"disk_pct"`
	Load1   float64       `json:"load_1"`
	Load5   float64       `json:"load_5"`
	TopCPU  []procSummary `json:"top_cpu"`
	TopMem  []procSummary `json:"top_mem"`
}

type procKey struct {
	pid       int
	startTime uint64
}

type procSample struct {
	name  string
	ticks uint64
	rssMB float64
}

// hostCollector scans /proc directly with zero subprocesses and never reads cmdline or environ.
type hostCollector struct {
	mu       sync.Mutex
	lastScan time.Time
	prev     map[procKey]uint64
	cached   *hostSummary
}

func newHostCollector() *hostCollector {
	return &hostCollector{prev: make(map[procKey]uint64)}
}

func sanitizeComm(raw string) string {
	var b strings.Builder
	for i := 0; i < len(raw) && b.Len() < 24; i++ {
		c := raw[i]
		if c < 32 || c >= 127 {
			continue
		}
		switch c {
		case '"', '\'', '`', '$', '\\':
			continue
		}
		b.WriteByte(c)
	}
	name := strings.TrimSpace(b.String())
	if name == "" {
		return "unknown"
	}
	return name
}

func readMemInfo() (totalKB, availKB uint64, err error) {
	data, err := os.ReadFile("/proc/meminfo")
	if err != nil {
		return 0, 0, err
	}
	var hasTotal, hasAvail bool
	for _, line := range strings.Split(string(data), "\n") {
		fields := strings.Fields(line)
		if len(fields) < 2 {
			continue
		}
		switch fields[0] {
		case "MemTotal:":
			if v, err := strconv.ParseUint(fields[1], 10, 64); err == nil {
				totalKB = v
				hasTotal = true
			}
		case "MemAvailable:":
			if v, err := strconv.ParseUint(fields[1], 10, 64); err == nil {
				availKB = v
				hasAvail = true
			}
		}
	}
	if !hasTotal || totalKB == 0 {
		return 0, 0, errors.New("MemTotal missing")
	}
	if !hasAvail {
		return 0, 0, errors.New("MemAvailable missing")
	}
	return totalKB, availKB, nil
}

func readMemDetailed() (pct, usedGB, totalGB float64, err error) {
	totalKB, availKB, err := readMemInfo()
	if err != nil {
		return 0, 0, 0, err
	}
	usedKB := totalKB - min(availKB, totalKB)
	const kbPerGB = 1024.0 * 1024.0
	return round1(100 * float64(usedKB) / float64(totalKB)),
		round1(float64(usedKB) / kbPerGB),
		round1(float64(totalKB) / kbPerGB),
		nil
}

func readLoadAvg() (load1, load5 float64) {
	data, err := os.ReadFile("/proc/loadavg")
	if err != nil {
		return 0, 0
	}
	fields := strings.Fields(string(data))
	if len(fields) >= 2 {
		load1, _ = strconv.ParseFloat(fields[0], 64)
		load5, _ = strconv.ParseFloat(fields[1], 64)
	}
	return round1(load1), round1(load5)
}

func readProcSnapshot() map[procKey]procSample {
	entries, err := os.ReadDir("/proc")
	if err != nil {
		return nil
	}
	pageMB := float64(syscall.Getpagesize()) / (1024.0 * 1024.0)
	out := make(map[procKey]procSample, 128)
	for _, e := range entries {
		if !e.IsDir() {
			continue
		}
		pid, err := strconv.Atoi(e.Name())
		if err != nil || pid <= 0 {
			continue
		}
		statBytes, err := os.ReadFile("/proc/" + e.Name() + "/stat")
		if err != nil || len(statBytes) == 0 {
			continue
		}
		raw := string(statBytes)
		open := strings.IndexByte(raw, '(')
		close := strings.LastIndexByte(raw, ')')
		if open < 0 || close <= open || close+2 >= len(raw) {
			continue
		}
		name := sanitizeComm(raw[open+1 : close])
		fields := strings.Fields(raw[close+2:])
		// After ") ": field 0=state, 11=utime, 12=stime, 19=starttime, 21=rss (pages).
		if len(fields) < 22 {
			continue
		}
		utime, err1 := strconv.ParseUint(fields[11], 10, 64)
		stime, err2 := strconv.ParseUint(fields[12], 10, 64)
		startTime, err3 := strconv.ParseUint(fields[19], 10, 64)
		rssPages, err4 := strconv.ParseInt(fields[21], 10, 64)
		if err1 != nil || err2 != nil || err3 != nil || err4 != nil || rssPages < 0 {
			continue
		}
		out[procKey{pid: pid, startTime: startTime}] = procSample{
			name:  name,
			ticks: utime + stime,
			rssMB: float64(rssPages) * pageMB,
		}
	}
	return out
}

func (c *hostCollector) sample(ctx context.Context, sampler *metricSampler) *hostSummary {
	c.mu.Lock()
	defer c.mu.Unlock()

	now := time.Now()
	if c.cached != nil && now.Sub(c.lastScan) < hostSampleTTL {
		return c.cached
	}
	elapsed := now.Sub(c.lastScan).Seconds()
	hasPrev := !c.lastScan.IsZero() && elapsed >= 1.0
	cpus := float64(max(1, runtime.NumCPU()))

	cpuPct, _ := sampler.sample(ctx, "cpu_percent", "/")
	if ctx.Err() != nil {
		return c.cached
	}
	memPct, memGB, totalGB, _ := readMemDetailed()
	diskPct, _ := readDiskPercent("/")
	load1, load5 := readLoadAvg()

	procs := readProcSnapshot()
	nextPrev := make(map[procKey]uint64, len(procs))
	aggCPU := make(map[string]*procSummary, 64)
	for key, p := range procs {
		nextPrev[key] = p.ticks
		var pct float64
		if hasPrev {
			if prevTicks, ok := c.prev[key]; ok && p.ticks >= prevTicks {
				pct = 100.0 * float64(p.ticks-prevTicks) / (linuxClkTck * elapsed * cpus)
				if pct < 0 || math.IsNaN(pct) || math.IsInf(pct, 0) {
					pct = 0
				} else if pct > 100 {
					pct = 100
				}
			}
		}
		item := aggCPU[p.name]
		if item == nil {
			item = &procSummary{Name: p.name}
			aggCPU[p.name] = item
		}
		item.CPU += pct
		item.MemMB += p.rssMB
	}
	c.prev = nextPrev
	c.lastScan = now

	list := make([]procSummary, 0, len(aggCPU))
	for _, item := range aggCPU {
		if item.CPU > 100 {
			item.CPU = 100
		}
		item.CPU = round1(item.CPU)
		item.MemMB = round1(item.MemMB)
		list = append(list, *item)
	}
	byCPU := make([]procSummary, len(list))
	copy(byCPU, list)
	sort.Slice(byCPU, func(i, j int) bool {
		if byCPU[i].CPU != byCPU[j].CPU {
			return byCPU[i].CPU > byCPU[j].CPU
		}
		return byCPU[i].MemMB > byCPU[j].MemMB
	})
	if len(byCPU) > maxTopProcs {
		byCPU = byCPU[:maxTopProcs]
	}

	byMem := make([]procSummary, len(list))
	copy(byMem, list)
	sort.Slice(byMem, func(i, j int) bool {
		return byMem[i].MemMB > byMem[j].MemMB
	})
	if len(byMem) > maxTopProcs {
		byMem = byMem[:maxTopProcs]
	}

	c.cached = &hostSummary{
		CPUPct:  cpuPct,
		MemPct:  memPct,
		MemGB:   memGB,
		TotalGB: totalGB,
		DiskPct: diskPct,
		Load1:   load1,
		Load5:   load5,
		TopCPU:  byCPU,
		TopMem:  byMem,
	}
	return c.cached
}
