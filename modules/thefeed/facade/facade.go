// Package facade is the gomobile-bindable surface of the thefeed
// downloadable feature module for Joje VPN2 (thefeed-arm64.zip).
//
// thefeed (sartoopjj/thefeed, MIT) is NOT a VPN and exposes no SOCKS5:
// it is a DNS-TXT feed reader / messenger (Telegram channels and X
// accounts read over DNS, E2E messenger, Telegram-over-DNS) whose Go
// client serves its own local web UI. Upstream already ships the
// gomobile entry for exactly this (mobile/mobile.go, used by its own
// Android/iOS apps): mobile.NewServer(dataDir, preferredPort) binds
// 127.0.0.1, serves internal/web, and protects the loopback UI with a
// per-launch HTTP Basic secret (Server.Password) because loopback is
// not private on a phone -- any other app could otherwise read the
// messenger seed, feed passphrase and chat history. We keep that
// protection: the host must show the UI in its own WebView and answer
// the auth challenge with Password() (see README.md), never by
// opening the URL in an external browser.
//
// This facade is copied INTO a pinned clone of upstream in CI
// (joje/facade) and bound from there, like modules/dns: the client
// lives in internal/client + internal/web, and only code inside the
// upstream module may import those. No upstream code lives in our
// repo. The public/default configs are upstream's own built-in
// starter profiles (internal/web/defaultconfigs.go, served by the UI
// at GET /api/profiles/defaults): the user picks one in the UI, or
// imports their own thefeed:// config there. Nothing is pre-selected
// here and no config is duplicated in our repo.
//
// The module must run in its own Android process (:engine_thefeed);
// the gomobile AAR carries its own Go runtime and must never share a
// process with sing-box libbox. No TUN is started for this module.
package facade

import (
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"strings"
	"sync"
	"time"

	"github.com/sartoopjj/thefeed/internal/version"
	"github.com/sartoopjj/thefeed/mobile"
)

const (
	// uiPort is the preferred loopback port of the local web UI.
	// A stable port keeps the WebView origin (and its localStorage)
	// stable across launches; if 18080 is taken upstream falls back
	// to a kernel-assigned port and Start returns the actual port.
	uiPort = 18080

	moduleVersion = "thefeed-1.0.0+upstream.97372e4"
)

// Config is the JSON form the host may pass to Start. The current
// host passes a plain app-private data-dir path instead (see
// parseConfig); both are accepted so the module works either way.
type Config struct {
	WorkDir string `json:"workDir"` // app-private dir (profiles/cache/sessions)
	DataDir string `json:"dataDir"` // alias of WorkDir
	// Port overrides the preferred UI port. 0 = 18080 (default),
	// negative = kernel-assigned (tests). The actual bound port is
	// what Start returns.
	Port int `json:"port"`
}

var (
	mu      sync.Mutex
	running *mobile.Server
)

// parseConfig accepts either the JSON form
// ({"workDir":"..."} / {"dataDir":"...","port":18080}) or a plain
// data-dir path, which is what ModuleCore.startFeed passes today.
func parseConfig(arg string) (Config, error) {
	arg = strings.TrimSpace(arg)
	if arg == "" {
		return Config{}, errors.New("thefeed: data dir is required (app-private workDir)")
	}
	var cfg Config
	if strings.HasPrefix(arg, "{") {
		if err := json.Unmarshal([]byte(arg), &cfg); err != nil {
			return Config{}, fmt.Errorf("thefeed config json: %w", err)
		}
		if cfg.WorkDir == "" {
			cfg.WorkDir = cfg.DataDir
		}
	} else {
		cfg.WorkDir = arg
	}
	if cfg.WorkDir == "" {
		return Config{}, errors.New("thefeed: workDir/dataDir is required (app-private dir)")
	}
	if cfg.Port == 0 {
		cfg.Port = uiPort
	}
	if cfg.Port < 0 {
		cfg.Port = 0 // kernel-assigned
	}
	if cfg.Port > 65535 {
		return Config{}, fmt.Errorf("thefeed: invalid port %d", cfg.Port)
	}
	return cfg, nil
}

// Start runs the thefeed client web UI on 127.0.0.1 (preferred port
// 18080) and returns the actual bound port, only after the UI answers
// an authenticated GET /api/status. That proves the local UI is up;
// it does not prove DNS feed traffic flows -- the user still picks a
// public profile (or imports a thefeed:// config) and a working
// resolver in the UI itself. Idempotent while running.
func Start(configJSON string) (int, error) {
	mu.Lock()
	defer mu.Unlock()
	if running != nil {
		return running.Port(), nil
	}
	cfg, err := parseConfig(configJSON)
	if err != nil {
		return 0, err
	}
	if err := os.MkdirAll(cfg.WorkDir, 0o700); err != nil {
		return 0, fmt.Errorf("thefeed data dir: %w", err)
	}
	// Module updates ship as a new thefeed-arm64.zip from Joje VPN2,
	// not as the upstream APK: THEFEED_STORE_BUILD=1 is upstream's
	// own switch that disables its in-app updater end to end (the
	// Play-build route in mobile.NewAndroidPlayServer). Deliberately
	// NOT mobile.NewAndroidServer, which points that updater at the
	// upstream GitHub APK asset.
	_ = os.Setenv("THEFEED_STORE_BUILD", "1")

	srv, err := mobile.NewServer(cfg.WorkDir, cfg.Port)
	if err != nil {
		return 0, fmt.Errorf("thefeed start: %w", err)
	}
	if err := verifyUI(srv.Port(), srv.Password()); err != nil {
		srv.Stop()
		return 0, fmt.Errorf("thefeed UI did not come up: %w", err)
	}
	running = srv
	return srv.Port(), nil
}

// verifyUI polls the loopback UI with the per-launch Basic secret
// until /api/status answers 200 (any username; only the password is
// checked upstream).
func verifyUI(port int, password string) error {
	client := &http.Client{Timeout: 2 * time.Second}
	url := fmt.Sprintf("http://127.0.0.1:%d/api/status", port)
	deadline := time.Now().Add(10 * time.Second)
	var lastErr error
	for {
		req, err := http.NewRequest(http.MethodGet, url, nil)
		if err != nil {
			return err
		}
		req.SetBasicAuth("thefeed", password)
		resp, err := client.Do(req)
		if err == nil {
			_, _ = io.Copy(io.Discard, resp.Body)
			_ = resp.Body.Close()
			if resp.StatusCode == http.StatusOK {
				return nil
			}
			lastErr = fmt.Errorf("GET /api/status: HTTP %d", resp.StatusCode)
		} else {
			lastErr = err
		}
		if time.Now().After(deadline) {
			return lastErr
		}
		time.Sleep(200 * time.Millisecond)
	}
}

// Stop shuts the client down (listener, fetcher/checker/chat
// goroutines upstream). Safe when stopped. The per-launch password
// dies with the server; the next Start mints a fresh one.
func Stop() {
	mu.Lock()
	defer mu.Unlock()
	if running != nil {
		running.Stop()
		running = nil
	}
}

// Password returns the per-launch HTTP Basic secret of the running
// UI ("" when stopped). The host WebView answers the auth challenge
// with it (username "thefeed"); it must stay in-process /
// app-private, never in a URL, intent, log or status file -- that is
// the whole point of upstream generating it per launch.
func Password() string {
	mu.Lock()
	defer mu.Unlock()
	if running == nil {
		return ""
	}
	return running.Password()
}

// Port returns the bound UI port (0 when stopped).
func Port() int {
	mu.Lock()
	defer mu.Unlock()
	if running == nil {
		return 0
	}
	return running.Port()
}

// Version returns the module version with the pinned upstream commit.
func Version() string {
	if version.Commit != "" && version.Commit != "unknown" {
		return moduleVersion + " (" + version.Version + ", " + version.Commit + ")"
	}
	return moduleVersion
}
