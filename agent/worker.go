package main

import (
	"context"
	"encoding/json"
	"errors"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"os"
	"strings"
	"sync"
	"syscall"
	"time"
)

func runDemoWorker(ctx context.Context, addr string, parentPID int) error {
	ln, err := net.Listen("tcp", addr)
	if err != nil {
		return err
	}
	defer ln.Close()

	crashCh := make(chan struct{})
	var crashOnce sync.Once
	triggerCrash := func() {
		crashOnce.Do(func() {
			close(crashCh)
		})
	}

	srv := &http.Server{
		Handler:           newDemoWorkerHandler(triggerCrash),
		ReadHeaderTimeout: 2 * time.Second,
		ReadTimeout:       5 * time.Second,
		WriteTimeout:      5 * time.Second,
		IdleTimeout:       10 * time.Second,
	}

	serveErr := make(chan error, 1)
	go func() {
		err := srv.Serve(ln)
		if err != nil && !errors.Is(err, http.ErrServerClosed) {
			serveErr <- err
			return
		}
		serveErr <- nil
	}()

	wctx, cancelWatch := context.WithCancel(ctx)
	defer cancelWatch()

	parentDone := make(chan struct{})
	go watchParentDeath(wctx, parentDone, parentPID)

	select {
	case err := <-serveErr:
		return err
	case <-ctx.Done():
		shutCtx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		defer cancel()
		if err := srv.Shutdown(shutCtx); err != nil {
			_ = srv.Close()
		}
		return <-serveErr
	case <-parentDone:
		_ = srv.Close()
		<-serveErr
		return errors.New("demo worker parent exited")
	case <-crashCh:
		// Allow the HTTP response to flush before terminating.
		time.Sleep(50 * time.Millisecond)
		_ = srv.Close()
		<-serveErr
		return errors.New("demo worker crashed on request")
	}
}

func watchParentDeath(ctx context.Context, done chan struct{}, expectedParent int) {
	if expectedParent <= 0 {
		expectedParent = os.Getppid()
	}
	if expectedParent <= 0 {
		return
	}
	parentAlive := func() bool {
		if os.Getppid() != expectedParent {
			return false
		}
		err := syscall.Kill(expectedParent, 0)
		return err == nil || errors.Is(err, syscall.EPERM)
	}
	if !parentAlive() {
		close(done)
		return
	}
	ticker := time.NewTicker(200 * time.Millisecond)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			if !parentAlive() {
				close(done)
				return
			}
		}
	}
}

func newDemoWorkerHandler(onCrash func()) http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("/health", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodGet {
			w.WriteHeader(http.StatusMethodNotAllowed)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusOK)
		_ = json.NewEncoder(w).Encode(map[string]string{"status": "ok"})
	})
	mux.HandleFunc("/crash", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			w.WriteHeader(http.StatusMethodNotAllowed)
			return
		}
		if !isLoopbackRemote(r.RemoteAddr) {
			http.Error(w, "forbidden", http.StatusForbidden)
			return
		}
		if !isLoopbackHost(r.Host) {
			http.Error(w, "forbidden", http.StatusForbidden)
			return
		}
		if isCrossOriginBrowserRequest(r) {
			http.Error(w, "forbidden", http.StatusForbidden)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusOK)
		_ = json.NewEncoder(w).Encode(map[string]string{"status": "crashing"})
		if flusher, ok := w.(http.Flusher); ok {
			flusher.Flush()
		}
		if onCrash != nil {
			onCrash()
		}
	})
	return mux
}

func isLoopbackRemote(remoteAddr string) bool {
	host, _, err := net.SplitHostPort(remoteAddr)
	if err != nil {
		host = remoteAddr
	}
	addr, err := netip.ParseAddr(strings.Trim(host, "[]"))
	if err != nil {
		return false
	}
	return addr.Unmap().IsLoopback()
}

func isLoopbackHost(hostHeader string) bool {
	if hostHeader == "" {
		return false
	}
	host := hostHeader
	if h, _, err := net.SplitHostPort(hostHeader); err == nil {
		host = h
	}
	host = strings.ToLower(strings.Trim(host, "[]"))
	if host == "localhost" {
		return true
	}
	addr, err := netip.ParseAddr(host)
	if err != nil {
		return false
	}
	return addr.Unmap().IsLoopback()
}

func isCrossOriginBrowserRequest(r *http.Request) bool {
	if site := strings.ToLower(strings.TrimSpace(r.Header.Get("Sec-Fetch-Site"))); site != "" {
		if site != "same-origin" && site != "none" {
			return true
		}
	}
	origin := strings.TrimSpace(r.Header.Get("Origin"))
	if origin == "" {
		return false
	}
	u, err := url.Parse(origin)
	if err != nil {
		return true
	}
	if (u.Scheme != "http" && u.Scheme != "https") || u.Host == "" {
		return true
	}
	if !isLoopbackHost(u.Host) {
		return true
	}
	return !strings.EqualFold(u.Host, r.Host)
}
