// Package facade is the gomobile-bindable surface of the AmneziaWG
// downloadable module for Joje VPN2.
//
// It wraps amnezia-vpn/amneziawg-go (MIT), pinned in ../go.mod. The host
// passes a full AmneziaWG .conf text; the facade translates it to the
// WireGuard UAPI configuration protocol (preserving every obfuscation
// field: Jc/Jmin/Jmax, S1-S4, H1-H4, I1-I5 and the 3.x fields the pinned
// upstream understands), runs the device over a gVisor netstack TUN, and
// serves SOCKS5 on 127.0.0.1:10812 for the sing-box TUN handoff.
//
// Start verifies a real handshake (last_handshake_time_sec via IpcGet,
// triggered by a DNS query through the tunnel) before returning the
// port: a filtered UDP path or wrong obfuscation params produce an
// error, never a fake "connected".
//
// The module must run in its own Android process: the gomobile AAR
// carries its own Go runtime and must never share a process with
// sing-box libbox.
package facade

import (
	"context"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/amnezia-vpn/amneziawg-go/v3/conn"
	"github.com/amnezia-vpn/amneziawg-go/v3/device"
	"github.com/amnezia-vpn/amneziawg-go/v3/tun"
	"github.com/amnezia-vpn/amneziawg-go/v3/tun/netstack"
)

const (
	socksPort = 10812
	version   = "amneziawg-1.0.0+amneziawg-go.v3.1.20261221"
)

func init() {
	// Android has no /etc/resolv.conf for the Go resolver; endpoint
	// hostnames need an explicit resolver (same approach as our WARP
	// module facade).
	if runtime.GOOS != "android" {
		return
	}
	net.DefaultResolver = &net.Resolver{
		PreferGo: true,
		Dial: func(ctx context.Context, network, address string) (net.Conn, error) {
			var d net.Dialer
			var lastErr error
			for _, server := range []string{"1.1.1.1:53", "1.0.0.1:53"} {
				dialCtx, cancel := context.WithTimeout(ctx, 3*time.Second)
				conn, err := d.DialContext(dialCtx, "udp", server)
				cancel()
				if err == nil {
					return conn, nil
				}
				lastErr = err
			}
			return nil, lastErr
		},
	}
}

type state struct {
	dev      *device.Device
	listener net.Listener
	tunDev   tun.Device
}

var (
	mu      sync.Mutex
	running *state
)

// Version returns the module version, including the pinned upstream tag.
func Version() string { return version }

// Start parses confText (AmneziaWG .conf), brings the device up, waits
// for a verified handshake, then serves SOCKS5 on 127.0.0.1:10812 and
// returns that port. Calling Start while already running stops the old
// device first (a new config replaces the old one).
func Start(confText string) (int, error) {
	mu.Lock()
	defer mu.Unlock()
	stopLocked()

	cfg, err := parseConf(confText)
	if err != nil {
		return 0, err
	}
	uapi, err := cfg.uapi()
	if err != nil {
		return 0, err
	}

	tunDev, tunNet, err := netstack.CreateNetTUN(cfg.localAddrs, cfg.dnsServers, cfg.mtu)
	if err != nil {
		return 0, fmt.Errorf("create netstack tun: %w", err)
	}
	dev := device.NewDevice(tunDev, conn.NewDefaultBind(),
		device.NewLogger(device.LogLevelError, "(amneziawg) "))
	cleanup := func() {
		dev.Close()
		_ = tunDev.Close()
	}
	if err := dev.IpcSet(uapi); err != nil {
		cleanup()
		return 0, fmt.Errorf("amneziawg config rejected: %w", err)
	}
	if err := dev.Up(); err != nil {
		cleanup()
		return 0, fmt.Errorf("amneziawg device up: %w", err)
	}
	if err := waitHandshake(dev, tunNet, cfg.dnsServers[0], 15*time.Second); err != nil {
		cleanup()
		return 0, err
	}

	listener, err := net.Listen("tcp", net.JoinHostPort("127.0.0.1", strconv.Itoa(socksPort)))
	if err != nil {
		cleanup()
		return 0, fmt.Errorf("listen socks5: %w", err)
	}
	go serveSOCKS5(listener, tunNet, cfg.dnsServers[0])
	running = &state{dev: dev, listener: listener, tunDev: tunDev}
	return socksPort, nil
}

// Stop tears down the SOCKS5 listener and the AmneziaWG device. Safe
// when not running.
func Stop() {
	mu.Lock()
	defer mu.Unlock()
	stopLocked()
}

func stopLocked() {
	if running == nil {
		return
	}
	_ = running.listener.Close()
	running.dev.Close()
	_ = running.tunDev.Close()
	running = nil
}

// waitHandshake triggers traffic through the tunnel (a DNS query to the
// configured resolver) and polls IpcGet until the peer reports a
// completed handshake. No handshake in time = error, honestly.
func waitHandshake(dev *device.Device, tunNet *netstack.Net, dnsServer netip.Addr, timeout time.Duration) error {
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		// One DNS query packet through the tunnel forces handshake
		// initiation even without PersistentKeepalive.
		if c, err := tunNet.DialContext(context.Background(), "udp",
			net.JoinHostPort(dnsServer.String(), "53")); err == nil {
			// Minimal DNS A query for "." — content does not matter,
			// the packet existing does.
			_, _ = c.Write([]byte{0x12, 0x34, 0x01, 0x00, 0x00, 0x01, 0x00, 0x00,
				0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x01})
			_ = c.Close()
		}
		if got, err := dev.IpcGet(); err == nil {
			for _, line := range strings.Split(got, "\n") {
				if v, ok := strings.CutPrefix(line, "last_handshake_time_sec="); ok {
					if sec, err := strconv.ParseInt(strings.TrimSpace(v), 10, 64); err == nil && sec > 0 {
						return nil
					}
				}
			}
		}
		time.Sleep(500 * time.Millisecond)
	}
	return errors.New("handshake انجام نشد؛ سرور AmneziaWG جواب نداد (UDP فیلتر است یا پارامترهای Jc/S/H/I با سرور یکی نیست)")
}

// ---- .conf parsing ----

type awgConf struct {
	iface      map[string]string // lower-cased keys, raw values
	peers      []map[string]string
	localAddrs []netip.Addr
	dnsServers []netip.Addr
	mtu        int
}

// Interface fields passed through to UAPI (conf name -> uapi name).
// Only fields the pinned amneziawg-go UAPI accepts; unknown conf keys
// (Address/DNS/MTU handled locally, Table/PostUp/... wg-quick-only) are
// ignored, never silently mangled into the device config.
var ifaceUAPI = map[string]string{
	"jc": "jc", "jmin": "jmin", "jmax": "jmax",
	"s1": "s1", "s2": "s2", "s3": "s3", "s4": "s4",
	"h1": "h1", "h2": "h2", "h3": "h3", "h4": "h4",
	"i1": "i1", "i2": "i2", "i3": "i3", "i4": "i4", "i5": "i5",
	"contentpaddingaddition": "content_padding_addition",
	"rekeyaftertime":         "rekey_after_time",
	"rekeytimeout":           "rekey_timeout",
	"rejectaftertime":        "reject_after_time",
	"keepalivetimeout":       "keepalive_timeout",
	"maxhandshakeattempts":   "max_handshake_attempts",
	"randomtrailers":         "random_trailers",
	"disablecookies":         "disable_cookies",
	"protocolversion":        "protocol_version",
}

func parseConf(text string) (*awgConf, error) {
	cfg := &awgConf{iface: map[string]string{}, mtu: 1280}
	section := ""
	var peer map[string]string
	for _, rawLine := range strings.Split(text, "\n") {
		line := strings.TrimSpace(rawLine)
		if line == "" || strings.HasPrefix(line, "#") || strings.HasPrefix(line, ";") {
			continue
		}
		if strings.HasPrefix(line, "[") && strings.HasSuffix(line, "]") {
			section = strings.ToLower(strings.TrimSpace(line[1 : len(line)-1]))
			if section == "peer" {
				peer = map[string]string{}
				cfg.peers = append(cfg.peers, peer)
			}
			continue
		}
		key, value, ok := strings.Cut(line, "=")
		if !ok {
			continue
		}
		key = strings.ToLower(strings.TrimSpace(key))
		value = strings.TrimSpace(value)
		switch section {
		case "interface":
			cfg.iface[key] = value
		case "peer":
			if peer != nil {
				peer[key] = value
			}
		}
	}
	if cfg.iface["privatekey"] == "" {
		return nil, errors.New("کانفیگ AmneziaWG کلید خصوصی (PrivateKey) ندارد")
	}
	if len(cfg.peers) == 0 {
		return nil, errors.New("کانفیگ AmneziaWG بخش [Peer] ندارد")
	}
	for _, a := range splitList(cfg.iface["address"]) {
		addr, err := parseAddrLoose(a)
		if err != nil {
			return nil, fmt.Errorf("Address خراب است (%s)", a)
		}
		cfg.localAddrs = append(cfg.localAddrs, addr)
	}
	if len(cfg.localAddrs) == 0 {
		return nil, errors.New("کانفیگ AmneziaWG آدرس (Address) ندارد")
	}
	for _, d := range splitList(cfg.iface["dns"]) {
		if addr, err := netip.ParseAddr(d); err == nil {
			cfg.dnsServers = append(cfg.dnsServers, addr)
		}
		// Non-IP DNS entries (search domains) are ignored.
	}
	if len(cfg.dnsServers) == 0 {
		cfg.dnsServers = []netip.Addr{netip.MustParseAddr("1.1.1.1")}
	}
	if m, err := strconv.Atoi(cfg.iface["mtu"]); err == nil && m >= 576 && m <= 1500 {
		cfg.mtu = m
	}
	return cfg, nil
}

func splitList(v string) []string {
	var out []string
	for _, p := range strings.Split(v, ",") {
		if p = strings.TrimSpace(p); p != "" {
			out = append(out, p)
		}
	}
	return out
}

func parseAddrLoose(v string) (netip.Addr, error) {
	if p, err := netip.ParsePrefix(v); err == nil {
		return p.Addr(), nil
	}
	return netip.ParseAddr(v)
}

// keyHex converts a base64 WireGuard key to the hex UAPI wants.
func keyHex(b64 string) (string, error) {
	raw, err := base64.StdEncoding.DecodeString(strings.TrimSpace(b64))
	if err != nil || len(raw) != 32 {
		return "", errors.New("کلید WireGuard نامعتبر است (باید base64 سی‌ودو بایتی باشد)")
	}
	return hex.EncodeToString(raw), nil
}

// resolveEndpoint turns host:port (hostname or IP) into ip:port, which
// is all amneziawg-go's ParseEndpoint accepts. IPv4 preferred.
func resolveEndpoint(ep string) (string, error) {
	host, port, err := net.SplitHostPort(strings.TrimSpace(ep))
	if err != nil {
		return "", fmt.Errorf("Endpoint خراب است: %s", ep)
	}
	if ip := net.ParseIP(host); ip != nil {
		return net.JoinHostPort(ip.String(), port), nil
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	ips, err := net.DefaultResolver.LookupIP(ctx, "ip", host)
	if err != nil || len(ips) == 0 {
		return "", fmt.Errorf("دامنه Endpoint پیدا نشد: %s", host)
	}
	for _, ip := range ips {
		if ip.To4() != nil {
			return net.JoinHostPort(ip.String(), port), nil
		}
	}
	return net.JoinHostPort(ips[0].String(), port), nil
}

// uapi renders the WireGuard configuration-protocol text for IpcSet.
// Every obfuscation field present in the .conf is preserved verbatim.
func (cfg *awgConf) uapi() (string, error) {
	var b strings.Builder
	priv, err := keyHex(cfg.iface["privatekey"])
	if err != nil {
		return "", err
	}
	fmt.Fprintf(&b, "private_key=%s\n", priv)
	if lp := cfg.iface["listenport"]; lp != "" {
		fmt.Fprintf(&b, "listen_port=%s\n", lp)
	}
	// Deterministic order for the obfuscation fields.
	for _, confKey := range []string{
		"jc", "jmin", "jmax", "s1", "s2", "s3", "s4",
		"h1", "h2", "h3", "h4", "i1", "i2", "i3", "i4", "i5",
		"contentpaddingaddition", "rekeyaftertime", "rekeytimeout",
		"rejectaftertime", "keepalivetimeout", "maxhandshakeattempts",
		"randomtrailers", "disablecookies", "protocolversion",
	} {
		if v, ok := cfg.iface[confKey]; ok && v != "" {
			fmt.Fprintf(&b, "%s=%s\n", ifaceUAPI[confKey], v)
		}
	}
	if v := cfg.iface["headerprotectionkey"]; v != "" {
		// UAPI wants hex; .conf files carry base64 (or hex already).
		if len(v) == 64 {
			if _, err := hex.DecodeString(v); err == nil {
				fmt.Fprintf(&b, "header_protection_key=%s\n", strings.ToLower(v))
			} else {
				return "", errors.New("HeaderProtectionKey نامعتبر است")
			}
		} else if h, err := keyHex(v); err == nil {
			fmt.Fprintf(&b, "header_protection_key=%s\n", h)
		} else {
			return "", errors.New("HeaderProtectionKey نامعتبر است")
		}
	}
	b.WriteString("replace_peers=true\n")
	for _, peer := range cfg.peers {
		pub, err := keyHex(peer["publickey"])
		if err != nil {
			return "", err
		}
		fmt.Fprintf(&b, "public_key=%s\n", pub)
		if psk := peer["presharedkey"]; psk != "" {
			h, err := keyHex(psk)
			if err != nil {
				return "", err
			}
			fmt.Fprintf(&b, "preshared_key=%s\n", h)
		}
		if ep := peer["endpoint"]; ep != "" {
			resolved, err := resolveEndpoint(ep)
			if err != nil {
				return "", err
			}
			fmt.Fprintf(&b, "endpoint=%s\n", resolved)
		}
		allowed := splitList(peer["allowedips"])
		if len(allowed) == 0 {
			allowed = []string{"0.0.0.0/0"}
		}
		for _, a := range allowed {
			if _, err := netip.ParsePrefix(a); err != nil {
				if addr, err2 := netip.ParseAddr(a); err2 == nil {
					a = addr.String() + map[bool]string{true: "/32", false: "/128"}[addr.Is4()]
				} else {
					return "", fmt.Errorf("AllowedIPs خراب است: %s", a)
				}
			}
			fmt.Fprintf(&b, "allowed_ip=%s\n", a)
		}
		if ka := peer["persistentkeepalive"]; ka != "" && ka != "0" {
			fmt.Fprintf(&b, "persistent_keepalive_interval=%s\n", ka)
		}
	}
	return b.String(), nil
}
