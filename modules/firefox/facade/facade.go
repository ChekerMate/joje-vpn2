// Package facade is the gomobile-bindable surface of the Firefox / Arman
// downloadable module for Joje VPN2.
//
// It is a thin wrapper over armanlife/arman-vpn-client's own gomobile
// entry point (core/mobile, GPL-3.0), pinned in
// .github/workflows/module-firefox.yml to commit
// 31d8524871cafcd61b8f0843f71a8244f54d578b (2026-12-31). The workflow
// clones that exact commit and copies this file into the clone at
// core/joje/facade/ so it can import core/mobile (whose internal/
// packages are not importable from outside the upstream module). No
// upstream code is copied into the Joje VPN2 repo.
//
// Upstream shape at the pin (core/mobile/mobile.go):
//
//	Start(dataDir string, on bool) error  // daemon + private dashboard
//	Stop() / SetOn(on bool) / Connect() / IsOn() bool
//	DashboardAddress() string  // 127.0.0.1:<random port>, "" until ready
//	ProxyAddress() string      // e.g. 127.0.0.1:10810, "" when not listening
//	LastError() string / ExitCountry() string / Speed() string
//
// The dashboard is private: it binds 127.0.0.1:0 (OS-chosen port) and
// its API answers only requests carrying the per-run local token from
// <dataDir>/local-api.token in the X-Local-Token header. Sign-in is the
// user's own Mozilla account, done in that dashboard (see LoginLink);
// this facade never sees the password.
//
// The module must run in its own Android process: the gomobile AAR
// carries its own Go runtime and must never share a process with
// sing-box libbox.
package facade

import (
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"github.com/armanlife/arman-vpn-client/core/mobile"
)

const (
	// socksPort is upstream's default proxy listen port
	// (config.DefaultProxyListen = "127.0.0.1:10810"). Start enforces
	// it in config.json so the host can chain sing-box to a fixed
	// port. (10816 was considered and rejected: Slipstream owns
	// 10816/10817 in the host app.)
	socksPort = 10810

	version = "firefox-1.0.0+arman.31d8524871ca"

	// tokenFile is upstream's per-run local API token inside dataDir
	// (service/localtoken.go). Never log or return its contents.
	tokenFile = "local-api.token"

	// dashboardWait bounds how long Start waits for the private
	// dashboard to bind before giving up.
	dashboardWait = 15 * time.Second
)

var (
	mu      sync.Mutex
	dataDir string
)

// Start runs the Arman core daemon with its data (config.json, account
// tokens, logs) in configDir, turns the proxy on, and returns the
// SOCKS5 port (10810).
//
// A returned port does NOT mean the tunnel is up: with no Mozilla
// account signed in, upstream deliberately does not start the proxy
// engine at all (no SOCKS listener) and waits for an account to be
// added in the dashboard. The host must open LoginLink() for first
// sign-in and check IsOn()/ProxyAddress() (or the dashboard status
// API) before chaining sing-box TUN traffic to the port.
func Start(configDir string) (int, error) {
	dir := strings.TrimSpace(configDir)
	if dir == "" {
		return 0, errors.New("firefox: empty configDir")
	}
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return 0, fmt.Errorf("firefox: create configDir: %w", err)
	}
	if err := enforceProxyConfig(dir); err != nil {
		return 0, err
	}

	mu.Lock()
	dataDir = dir
	mu.Unlock()

	if mobile.Running() {
		mobile.Connect()
		return socksPort, nil
	}
	if err := mobile.Start(dir, true); err != nil {
		return 0, fmt.Errorf("firefox: start core: %w", err)
	}
	deadline := time.Now().Add(dashboardWait)
	for mobile.DashboardAddress() == "" {
		if !mobile.Running() {
			if msg := mobile.LastError(); msg != "" {
				return 0, fmt.Errorf("firefox: core stopped: %s", msg)
			}
			return 0, errors.New("firefox: core stopped during start")
		}
		if time.Now().After(deadline) {
			mobile.Stop()
			return 0, errors.New("firefox: dashboard did not come up in time")
		}
		time.Sleep(100 * time.Millisecond)
	}
	mobile.Connect()
	return socksPort, nil
}

// Stop shuts the daemon down (proxy + dashboard) and waits for it.
// Safe when already stopped. The host may also just kill the dedicated
// engine process; account state persists in configDir either way.
func Stop() {
	mobile.Stop()
}

// Version is the module version, including the pinned upstream commit.
func Version() string { return version }

// Dashboard is the private dashboard/API address ("127.0.0.1:<port>"),
// or "" while the core is not running or not ready yet. The port is
// OS-chosen per run; never hard-code it.
func Dashboard() string { return mobile.DashboardAddress() }

// LoginLink returns a one-time, 15-minute URL that opens the dashboard
// already signed in (upstream POST /api/session/link, authorized with
// the local token this facade reads from configDir). The host opens it
// in a WebView; the user then signs in with their own Mozilla account
// inside the dashboard (email/password form, or the browser sign-in
// flow upstream offers there). The URL contains a single-use code:
// do not log it.
func LoginLink() (string, error) {
	addr := mobile.DashboardAddress()
	if addr == "" {
		return "", errors.New("firefox: dashboard is not up; call start first")
	}
	mu.Lock()
	dir := dataDir
	mu.Unlock()
	if dir == "" {
		return "", errors.New("firefox: start has not been called")
	}
	token, err := os.ReadFile(filepath.Join(dir, tokenFile))
	if err != nil {
		return "", fmt.Errorf("firefox: read local token: %w", err)
	}
	req, err := http.NewRequest(http.MethodPost,
		"http://"+addr+"/api/session/link", strings.NewReader("{}"))
	if err != nil {
		return "", err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("X-Local-Token", strings.TrimSpace(string(token)))
	client := &http.Client{Timeout: 5 * time.Second}
	resp, err := client.Do(req)
	if err != nil {
		return "", fmt.Errorf("firefox: request login link: %w", err)
	}
	defer resp.Body.Close()
	body, err := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if err != nil {
		return "", err
	}
	if resp.StatusCode != http.StatusOK {
		return "", fmt.Errorf("firefox: login link: HTTP %d", resp.StatusCode)
	}
	var out struct {
		Path string `json:"path"`
	}
	if err := json.Unmarshal(body, &out); err != nil || out.Path == "" {
		return "", errors.New("firefox: login link: unexpected response")
	}
	return "http://" + addr + out.Path, nil
}

// ProxyAddress is where the SOCKS5 proxy actually listens
// ("127.0.0.1:10810"), or "" while it does not (off, no account,
// waiting, failed). This, not Start's return value, says whether the
// host may chain traffic to the port.
func ProxyAddress() string { return mobile.ProxyAddress() }

// IsOn reports whether the proxy is on; false once the core gave up a
// connect attempt.
func IsOn() bool { return mobile.IsOn() }

// IsRunning reports whether the daemon was started and not stopped.
func IsRunning() bool { return mobile.Running() }

// Connect turns the proxy on and tries to reach Mozilla within a minute.
func Connect() { mobile.Connect() }

// SetOn turns the proxy on or off; the daemon and dashboard keep running.
func SetOn(on bool) { mobile.SetOn(on) }

// LastError is why the core last stopped by itself, or "".
func LastError() string { return mobile.LastError() }

// ExitCountry is the country code traffic leaves from, or "" while unknown.
func ExitCountry() string { return mobile.ExitCountry() }

// Speed is the proxy's current speed in bytes per second, "down,up".
func Speed() string { return mobile.Speed() }

// SetTimeZone tells the core the phone's time zone (IANA name plus the
// current UTC offset in seconds); Go on Android otherwise keeps UTC,
// which would roll the daily usage counter over at UTC midnight.
// Call before Start; the Java wrapper does this from TimeZone.
func SetTimeZone(name string, offsetSeconds int32) {
	mobile.SetTimeZone(name, offsetSeconds)
}

// enforceProxyConfig pins proxy.listen to 127.0.0.1:10810 with no
// SOCKS username/password in an existing config.json, so the host's
// fixed sing-box socks outbound always matches. A fresh configDir
// needs nothing: upstream's defaults are already exactly that. Other
// settings (accounts order, location, transport) are left untouched,
// and an unparseable config is an error, never clobbered.
func enforceProxyConfig(dir string) error {
	path := filepath.Join(dir, "config.json")
	raw, err := os.ReadFile(path)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err != nil {
		return fmt.Errorf("firefox: read config.json: %w", err)
	}
	var cfg map[string]any
	if err := json.Unmarshal(raw, &cfg); err != nil {
		return fmt.Errorf("firefox: parse config.json: %w", err)
	}
	proxy, _ := cfg["proxy"].(map[string]any)
	if proxy == nil {
		proxy = map[string]any{}
		cfg["proxy"] = proxy
	}
	want := fmt.Sprintf("127.0.0.1:%d", socksPort)
	changed := false
	if proxy["listen"] != want {
		proxy["listen"] = want
		changed = true
	}
	for _, key := range []string{"username", "password"} {
		if _, ok := proxy[key]; ok {
			delete(proxy, key)
			changed = true
		}
	}
	if !changed {
		return nil
	}
	out, err := json.MarshalIndent(cfg, "", "  ")
	if err != nil {
		return err
	}
	// config.json sits next to account tokens; keep it private.
	if err := os.WriteFile(path, append(out, '\n'), 0o600); err != nil {
		return fmt.Errorf("firefox: write config.json: %w", err)
	}
	return nil
}
