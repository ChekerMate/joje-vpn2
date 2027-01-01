// Package facade is the gomobile-bindable surface of the national-DNS
// downloadable module for Joje VPN2 (dns-arm64.zip).
//
// One module, one Go runtime, three DNS-tunnel clients, all exposing
// SOCKS5 on 127.0.0.1:10815 for the sing-box TUN handoff:
//
//   - masterdns: masterking32/MasterDnsVPN client (MIT). Its module is
//     named "masterdnsvpn-go" with internal/ packages, so this facade is
//     copied INTO a pinned clone of that repo in CI (joje/facade) and
//     bound from there; no MasterDnsVPN code lives in our repo.
//   - vaydns: net2share/vaydns client library (CC0-1.0), imported.
//   - dnstt: same VayDNS library with DnsttCompat=true (original dnstt
//     wire format; upstream deprecates it in v0.5 — pinned here).
//
// Every engine needs the user's OWN server: a domain delegated (NS) to a
// server with a public IP listening on UDP/53. There is no free public
// server bundled and no fake connect: Start verifies a real SOCKS5
// CONNECT through the tunnel (default 1.1.1.1:443) before returning.
//
// The module must run in its own Android process (:engine_dns); the
// gomobile AAR carries its own Go runtime and must never share a process
// with sing-box libbox. The host app excludes its own package from the
// TUN (addDisallowedApplication), so resolver sockets stay outside.
package facade

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"

	vayclient "github.com/net2share/vaydns/client"

	mdnsclient "masterdnsvpn-go/internal/client"
	mdnsconfig "masterdnsvpn-go/internal/config"
)

const (
	socksPort = 10815
	version   = "dns-1.0.0+masterdns.f6432df+vaydns.b157f5d"
)

// Config is the JSON the host passes to Start.
type Config struct {
	Engine  string `json:"engine"`  // masterdns | vaydns | dnstt
	WorkDir string `json:"workDir"` // app-private dir for config/logs

	// masterdns
	Domains   []string `json:"domains"`   // tunnel domains delegated to own server
	Key       string   `json:"key"`       // shared encryption key (matches server)
	Method    int      `json:"method"`    // DATA_ENCRYPTION_METHOD 0..5
	Resolvers []string `json:"resolvers"` // resolver IPs, one per line upstream

	// vaydns / dnstt
	Domain       string `json:"domain"`       // tunnel domain
	PubKey       string `json:"pubkey"`       // server public key, 64 hex
	Resolver     string `json:"resolver"`     // e.g. 8.8.8.8:53 or https://…/dns-query
	ResolverType string `json:"resolverType"` // udp | tcp | dot | doh

	// VerifyTarget is host:port for the real CONNECT check.
	VerifyTarget string `json:"verifyTarget"`
}

type state struct {
	cancel  context.CancelFunc
	tunnel  *vayclient.Tunnel
	ln      net.Listener
	runErr  chan error
	engine  string
}

var (
	mu      sync.Mutex
	running *state
)

// Start runs the chosen DNS engine and returns the SOCKS5 port only
// after a real CONNECT through the tunnel succeeds.
func Start(configJSON string) (int, error) {
	mu.Lock()
	defer mu.Unlock()
	if running != nil {
		return socksPort, nil
	}
	var cfg Config
	if err := json.Unmarshal([]byte(configJSON), &cfg); err != nil {
		return 0, fmt.Errorf("dns config json: %w", err)
	}
	if cfg.VerifyTarget == "" {
		cfg.VerifyTarget = "1.1.1.1:443"
	}
	var st *state
	var err error
	switch cfg.Engine {
	case "masterdns":
		st, err = startMasterDNS(cfg)
	case "vaydns":
		st, err = startVay(cfg, false)
	case "dnstt":
		st, err = startVay(cfg, true)
	default:
		return 0, fmt.Errorf("unknown dns engine %q", cfg.Engine)
	}
	if err != nil {
		return 0, err
	}
	if err := verifySocks(cfg.VerifyTarget, 100*time.Second, st); err != nil {
		stopLocked(st)
		return 0, fmt.Errorf("%s tunnel did not carry traffic: %w "+
			"(check domain delegation, server UDP/53, key and resolver)", cfg.Engine, err)
	}
	running = st
	return socksPort, nil
}

// Stop shuts the running engine down. Safe when stopped.
func Stop() {
	mu.Lock()
	defer mu.Unlock()
	if running != nil {
		stopLocked(running)
		running = nil
	}
}

func stopLocked(st *state) {
	if st.cancel != nil {
		st.cancel()
	}
	if st.tunnel != nil {
		_ = st.tunnel.Close()
	}
	if st.ln != nil {
		_ = st.ln.Close()
	}
}

// Version returns the module version with pinned upstream commits.
func Version() string { return version }

// ---- MasterDNS ----

func startMasterDNS(cfg Config) (*state, error) {
	if len(cfg.Domains) == 0 {
		return nil, errors.New("masterdns: tunnel domain is required (your own delegated domain)")
	}
	if cfg.Method < 0 || cfg.Method > 5 {
		return nil, errors.New("masterdns: encryption method must be 0..5")
	}
	if cfg.Method != 0 && cfg.Key == "" {
		return nil, errors.New("masterdns: encryption key is required unless method is 0")
	}
	if len(cfg.Resolvers) == 0 {
		cfg.Resolvers = []string{"8.8.8.8", "1.1.1.1", "9.9.9.9"}
	}
	if cfg.WorkDir == "" {
		return nil, errors.New("masterdns: workDir is required")
	}
	if err := os.MkdirAll(cfg.WorkDir, 0o700); err != nil {
		return nil, err
	}
	domains := make([]string, len(cfg.Domains))
	for i, d := range cfg.Domains {
		domains[i] = strconv.Quote(strings.TrimSpace(d))
	}
	toml := fmt.Sprintf(`DOMAINS = [%s]
DATA_ENCRYPTION_METHOD = %d
ENCRYPTION_KEY = %s
PROTOCOL_TYPE = "SOCKS5"
LISTEN_IP = "127.0.0.1"
LISTEN_PORT = %d
SOCKS5_AUTH = false
LOCAL_DNS_ENABLED = false
LOG_LEVEL = "WARN"
`, strings.Join(domains, ", "), cfg.Method, strconv.Quote(cfg.Key), socksPort)
	cfgPath := filepath.Join(cfg.WorkDir, "client_config.toml")
	if err := os.WriteFile(cfgPath, []byte(toml), 0o600); err != nil {
		return nil, err
	}
	resPath := filepath.Join(cfg.WorkDir, "client_resolvers.txt")
	if err := os.WriteFile(resPath,
		[]byte(strings.Join(cfg.Resolvers, "\n")+"\n"), 0o600); err != nil {
		return nil, err
	}
	app, err := mdnsclient.Bootstrap(cfgPath, filepath.Join(cfg.WorkDir, "masterdns.log"),
		mdnsconfig.ClientConfigOverrides{ResolversFilePath: &resPath})
	if err != nil {
		return nil, fmt.Errorf("masterdns bootstrap: %w", err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	st := &state{cancel: cancel, runErr: make(chan error, 1), engine: "masterdns"}
	go func() { st.runErr <- app.Run(ctx) }()
	return st, nil
}

// ---- VayDNS / dnstt ----

func startVay(cfg Config, dnsttCompat bool) (*state, error) {
	if cfg.Domain == "" || cfg.PubKey == "" {
		return nil, errors.New("vaydns/dnstt: domain and server public key are required (your own server)")
	}
	if cfg.Resolver == "" {
		cfg.Resolver = "8.8.8.8:53"
	}
	if cfg.ResolverType == "" {
		cfg.ResolverType = "udp"
	}
	server, err := vayclient.NewTunnelServer(cfg.Domain, cfg.PubKey)
	if err != nil {
		return nil, err
	}
	server.DnsttCompat = dnsttCompat
	resolver, err := vayclient.NewResolver(
		vayclient.ResolverType(cfg.ResolverType), cfg.Resolver)
	if err != nil {
		return nil, err
	}
	tunnel := &vayclient.Tunnel{Resolver: resolver, TunnelServer: server}
	ln, err := net.Listen("tcp", net.JoinHostPort("127.0.0.1", strconv.Itoa(socksPort)))
	if err != nil {
		_ = tunnel.Close()
		return nil, err
	}
	engine := "vaydns"
	if dnsttCompat {
		engine = "dnstt"
	}
	st := &state{tunnel: tunnel, ln: ln, engine: engine}
	go serveSocks(ln, tunnel)
	return st, nil
}

// serveSocks is a minimal SOCKS5 server (TCP CONNECT, no auth). Each
// CONNECT opens a tunnel stream and speaks SOCKS5 to the proxy program
// behind the user's DNS server (the standard dnstt/VayDNS setup:
// server forwards streams to a local SOCKS5, e.g. 127.0.0.1:1080).
func serveSocks(ln net.Listener, tunnel *vayclient.Tunnel) {
	for {
		c, err := ln.Accept()
		if err != nil {
			return
		}
		go handleSocks(c, tunnel)
	}
}

func handleSocks(c net.Conn, tunnel *vayclient.Tunnel) {
	defer c.Close()
	_ = c.SetDeadline(time.Now().Add(60 * time.Second))
	buf := make([]byte, 512)
	if _, err := io.ReadFull(c, buf[:2]); err != nil || buf[0] != 5 {
		return
	}
	if _, err := io.ReadFull(c, buf[:int(buf[1])]); err != nil {
		return
	}
	if _, err := c.Write([]byte{5, 0}); err != nil {
		return
	}
	if _, err := io.ReadFull(c, buf[:4]); err != nil || buf[1] != 1 {
		_, _ = c.Write([]byte{5, 7, 0, 1, 0, 0, 0, 0, 0, 0})
		return
	}
	var host string
	switch buf[3] {
	case 1:
		if _, err := io.ReadFull(c, buf[:4]); err != nil {
			return
		}
		host = net.IP(buf[:4]).String()
	case 3:
		if _, err := io.ReadFull(c, buf[:1]); err != nil {
			return
		}
		if _, err := io.ReadFull(c, buf[:int(buf[0])]); err != nil {
			return
		}
		host = string(buf[:int(buf[0])])
	case 4:
		if _, err := io.ReadFull(c, buf[:16]); err != nil {
			return
		}
		host = net.IP(buf[:16]).String()
	default:
		_, _ = c.Write([]byte{5, 8, 0, 1, 0, 0, 0, 0, 0, 0})
		return
	}
	if _, err := io.ReadFull(c, buf[:2]); err != nil {
		return
	}
	port := int(buf[0])<<8 | int(buf[1])

	ctx, cancel := context.WithTimeout(context.Background(), 90*time.Second)
	defer cancel()
	up, err := tunnel.Dial(ctx)
	if err != nil {
		_, _ = c.Write([]byte{5, 5, 0, 1, 0, 0, 0, 0, 0, 0})
		return
	}
	defer up.Close()
	if err := socksClientConnect(up, host, port); err != nil {
		_, _ = c.Write([]byte{5, 5, 0, 1, 0, 0, 0, 0, 0, 0})
		return
	}
	if _, err := c.Write([]byte{5, 0, 0, 1, 0, 0, 0, 0, 0, 0}); err != nil {
		return
	}
	_ = c.SetDeadline(time.Time{})
	done := make(chan struct{}, 2)
	go func() { _, _ = io.Copy(up, c); done <- struct{}{} }()
	go func() { _, _ = io.Copy(c, up); done <- struct{}{} }()
	<-done
}

// socksClientConnect speaks SOCKS5 (no auth) to the proxy behind the
// DNS server over an open tunnel stream.
func socksClientConnect(up net.Conn, host string, port int) error {
	_ = up.SetDeadline(time.Now().Add(60 * time.Second))
	defer up.SetDeadline(time.Time{})
	if _, err := up.Write([]byte{5, 1, 0}); err != nil {
		return err
	}
	buf := make([]byte, 512)
	if _, err := io.ReadFull(up, buf[:2]); err != nil {
		return err
	}
	if buf[0] != 5 || buf[1] != 0 {
		return errors.New("proxy behind DNS server refused SOCKS5 no-auth")
	}
	req := []byte{5, 1, 0}
	if ip := net.ParseIP(host); ip != nil && ip.To4() != nil {
		req = append(req, 1)
		req = append(req, ip.To4()...)
	} else if ip != nil {
		req = append(req, 4)
		req = append(req, ip.To16()...)
	} else {
		if len(host) > 255 {
			return errors.New("hostname too long")
		}
		req = append(req, 3, byte(len(host)))
		req = append(req, host...)
	}
	req = append(req, byte(port>>8), byte(port))
	if _, err := up.Write(req); err != nil {
		return err
	}
	if _, err := io.ReadFull(up, buf[:4]); err != nil {
		return err
	}
	if buf[1] != 0 {
		return fmt.Errorf("proxy behind DNS server CONNECT failed, code %d", buf[1])
	}
	var skip int
	switch buf[3] {
	case 1:
		skip = 4
	case 3:
		if _, err := io.ReadFull(up, buf[:1]); err != nil {
			return err
		}
		skip = int(buf[0])
	case 4:
		skip = 16
	}
	if _, err := io.ReadFull(up, buf[:skip+2]); err != nil {
		return err
	}
	return nil
}

// verifySocks waits for the local SOCKS5 port, then proves the tunnel
// carries traffic with a real CONNECT. MasterDNS may still be running
// MTU tests, so this retries until the deadline.
func verifySocks(target string, timeout time.Duration, st *state) error {
	deadline := time.Now().Add(timeout)
	var lastErr error
	for time.Now().Before(deadline) {
		if st.runErr != nil {
			select {
			case err := <-st.runErr:
				if err != nil {
					return err
				}
				return errors.New("engine exited before connecting")
			default:
			}
		}
		host, portStr, err := net.SplitHostPort(target)
		if err != nil {
			return err
		}
		port, _ := strconv.Atoi(portStr)
		d := net.Dialer{Timeout: 10 * time.Second}
		c, err := d.Dial("tcp", net.JoinHostPort("127.0.0.1", strconv.Itoa(socksPort)))
		if err == nil {
			err = socksClientConnect(c, host, port)
			_ = c.Close()
			if err == nil {
				return nil
			}
		}
		lastErr = err
		time.Sleep(3 * time.Second)
	}
	if lastErr == nil {
		lastErr = errors.New("timeout")
	}
	return lastErr
}
