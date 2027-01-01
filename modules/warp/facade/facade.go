// Package facade is the gomobile-bindable surface of the WARP/MASQUE
// downloadable module for Joje VPN2.
//
// It wraps Diniboy1123/usque (MIT), pinned in ../go.mod to commit
// 671805cc9fd54748ace416710c886d556fb33bd0. Only usque's public packages
// (api, config, models) are imported: usque's internal/ package (key
// generation, cert generation, its SOCKS5 server) cannot be imported from
// outside the usque module, so those small pieces are reimplemented here
// (see socks5.go) rather than copied.
//
// The module must run in its own Android process: the gomobile AAR carries
// its own Go runtime and must never share a process with sing-box libbox.
package facade

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"encoding/base64"
	"errors"
	"fmt"
	"math/big"
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"time"

	"github.com/Diniboy1123/usque/api"
	"github.com/Diniboy1123/usque/config"
	"golang.zx2c4.com/wireguard/tun"
	"golang.zx2c4.com/wireguard/tun/netstack"
)

const (
	// SocksPort is the fixed localhost SOCKS5 port the host app chains
	// sing-box (or hev-socks5-tunnel) to.
	socksPort = 10811

	version = "warp-1.0.0+usque.671805cc9fd5"

	// MASQUE endpoint SNI used by the official WARP client
	// (usque internal.ConnectSNI; internal is not importable).
	connectSNI = "consumer-masque.cloudflareclient.com"

	masquePort = 443
	mtu        = 1280
)

// DNS servers queried *inside* the tunnel for SOCKS domain requests
// (same defaults as `usque socks`).
var tunnelDNS = []netip.Addr{
	netip.MustParseAddr("9.9.9.9"),
	netip.MustParseAddr("149.112.112.112"),
	netip.MustParseAddr("2620:fe::fe"),
	netip.MustParseAddr("2620:fe::9"),
}

func init() {
	// On Android the Go resolver has no /etc/resolv.conf to read and the
	// cgo resolver is unavailable under gomobile, so registration
	// (api.cloudflareclient.com) needs an explicit resolver. This mirrors
	// usque's own dns_android.go, IPv4-only for simplicity.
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
	cancel   context.CancelFunc
	listener net.Listener
	tunDev   tun.Device
}

var (
	mu      sync.Mutex
	running *state
)

// Version returns the module version, including the pinned usque commit.
func Version() string { return version }

// Start registers a free WARP device if configDir/config.json does not
// exist yet (persisting the device keys there, mode 0600 — never log that
// file), then starts the MASQUE tunnel and a SOCKS5 proxy on
// 127.0.0.1:10811. It returns the SOCKS port.
//
// Start does not wait for the MASQUE tunnel itself to connect: usque's
// MaintainTunnel reconnects in the background (AlwaysReconnect), so the
// SOCKS port accepts immediately and proxied dials start succeeding once
// the tunnel is up. Registration, however, is synchronous and needs
// api.cloudflareclient.com reachable; calling Start implies the user
// accepted Cloudflare's terms (https://www.cloudflare.com/application/terms/).
//
// Calling Start while already running is a no-op returning the port.
func Start(configDir string) (int, error) {
	mu.Lock()
	defer mu.Unlock()
	if running != nil {
		return socksPort, nil
	}
	if configDir == "" {
		return 0, errors.New("configDir is empty")
	}
	if err := os.MkdirAll(configDir, 0o700); err != nil {
		return 0, fmt.Errorf("create config dir: %w", err)
	}
	configPath := filepath.Join(configDir, "config.json")
	if _, err := os.Stat(configPath); errors.Is(err, os.ErrNotExist) {
		if err := register(configPath); err != nil {
			return 0, err
		}
	} else if err != nil {
		return 0, fmt.Errorf("stat config: %w", err)
	} else if err := config.LoadConfig(configPath); err != nil {
		// A corrupt existing config is an error, never silently
		// overwritten: it holds the enrolled device identity.
		return 0, fmt.Errorf("load config: %w", err)
	}

	cfg := config.AppConfig
	if cfg.PrivateKey == "" || cfg.EndpointV4 == "" || cfg.EndpointPubKey == "" || cfg.IPv4 == "" {
		return 0, errors.New("config.json is missing required fields (private_key/endpoint_v4/endpoint_pub_key/ipv4)")
	}
	privKey, err := cfg.GetEcPrivateKey()
	if err != nil {
		return 0, fmt.Errorf("private key: %w", err)
	}
	peerPubKey, err := cfg.GetEcEndpointPublicKey()
	if err != nil {
		return 0, fmt.Errorf("endpoint public key: %w", err)
	}
	cert, err := generateCert(privKey)
	if err != nil {
		return 0, fmt.Errorf("generate cert: %w", err)
	}
	tlsConfig, err := api.PrepareTlsConfig(privKey, peerPubKey, cert, connectSNI, false)
	if err != nil {
		return 0, fmt.Errorf("tls config: %w", err)
	}
	// HTTP/3 (QUIC/UDP) to the enrolled endpoint, port 443. No endpoint
	// scanning and no country selection: WARP picks the nearest colo.
	endpoint, err := config.SelectEndpointFromConfig(false, false, masquePort)
	if err != nil {
		return 0, fmt.Errorf("select endpoint: %w", err)
	}

	var localAddresses []netip.Addr
	v4, err := netip.ParseAddr(cfg.IPv4)
	if err != nil {
		return 0, fmt.Errorf("parse tunnel ipv4: %w", err)
	}
	localAddresses = append(localAddresses, v4)
	if cfg.IPv6 != "" {
		if v6, err := netip.ParseAddr(cfg.IPv6); err == nil {
			localAddresses = append(localAddresses, v6)
		}
	}

	tunDev, tunNet, err := netstack.CreateNetTUN(localAddresses, tunnelDNS, mtu)
	if err != nil {
		return 0, fmt.Errorf("create netstack tun: %w", err)
	}

	ctx, cancel := context.WithCancel(context.Background())
	go api.MaintainTunnel(ctx, api.MaintainTunnelConfig{
		TLSConfig:       tlsConfig,
		KeepalivePeriod: 30 * time.Second,
		Endpoint:        endpoint,
		Device:          api.NewNetstackAdapter(tunDev),
		MTU:             mtu,
		ReconnectDelay:  2 * time.Second,
		AlwaysReconnect: true,
	})

	listener, err := net.Listen("tcp", net.JoinHostPort("127.0.0.1", fmt.Sprint(socksPort)))
	if err != nil {
		cancel()
		_ = tunDev.Close()
		return 0, fmt.Errorf("listen socks5: %w", err)
	}
	go serveSOCKS5(listener, tunNet)

	running = &state{cancel: cancel, listener: listener, tunDev: tunDev}
	return socksPort, nil
}

// Stop tears down the SOCKS5 listener and the MASQUE tunnel. It is safe to
// call when not running. The tunnel goroutine may take a moment to exit
// after Stop returns (usque gives its pumps a short shutdown grace).
func Stop() {
	mu.Lock()
	defer mu.Unlock()
	if running == nil {
		return
	}
	running.cancel()
	_ = running.listener.Close()
	_ = running.tunDev.Close()
	running = nil
}

// register creates a new free WARP account and enrolls a fresh P-256
// MASQUE device key, mirroring `usque register` (cmd/register.go), then
// persists the config exactly in usque's config.json format so the file
// stays interchangeable with the usque CLI.
func register(configPath string) error {
	account, err := api.Register("PC", "en_US", "", true)
	if err != nil {
		return fmt.Errorf("register warp device: %w", err)
	}

	privKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return fmt.Errorf("generate device key: %w", err)
	}
	privDER, err := x509.MarshalECPrivateKey(privKey)
	if err != nil {
		return fmt.Errorf("marshal device key: %w", err)
	}
	pubDER, err := x509.MarshalPKIXPublicKey(&privKey.PublicKey)
	if err != nil {
		return fmt.Errorf("marshal device public key: %w", err)
	}

	updated, err := api.EnrollKey(account.ID, account.Token, pubDER, "Joje VPN2")
	if err != nil {
		return fmt.Errorf("enroll device key: %w", err)
	}
	if len(updated.Config.Peers) == 0 {
		return errors.New("enroll response has no peers")
	}
	peer := updated.Config.Peers[0]

	cfg := config.Config{
		PrivateKey: base64.StdEncoding.EncodeToString(privDER),
		// Enrolled endpoints arrive as "162.159.x.x:0" / "[2606:...]:0".
		EndpointV4:     strings.TrimSuffix(peer.Endpoint.V4, ":0"),
		EndpointV6:     strings.TrimSuffix(strings.TrimPrefix(peer.Endpoint.V6, "["), "]:0"),
		EndpointH2V4:   config.DefaultEndpointH2V4,
		EndpointH2V6:   config.DefaultEndpointH2V6,
		EndpointPubKey: peer.PublicKey,
		ID:             updated.ID,
		AccessToken:    account.Token,
		IPv4:           updated.Config.Interface.Addresses.V4,
		IPv6:           updated.Config.Interface.Addresses.V6,
	}
	if err := cfg.SaveConfig(configPath); err != nil {
		return fmt.Errorf("save config: %w", err)
	}
	_ = os.Chmod(configPath, 0o600)
	config.AppConfig = cfg
	config.ConfigLoaded = true
	return nil
}

// generateCert makes the short-lived self-signed client certificate the
// MASQUE endpoint expects (same shape as usque's internal.GenerateCert).
func generateCert(privKey *ecdsa.PrivateKey) ([][]byte, error) {
	cert, err := x509.CreateCertificate(rand.Reader, &x509.Certificate{
		SerialNumber: big.NewInt(0),
		NotBefore:    time.Now(),
		NotAfter:     time.Now().Add(24 * time.Hour),
	}, &x509.Certificate{}, &privKey.PublicKey, privKey)
	if err != nil {
		return nil, err
	}
	return [][]byte{cert}, nil
}
