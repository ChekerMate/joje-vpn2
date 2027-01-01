package facade

// Minimal SOCKS5 server (RFC 1928) fronting the AmneziaWG netstack tunnel:
// CONNECT (TCP) and UDP ASSOCIATE, no authentication (localhost only).
// Domain names are resolved through DNS inside the tunnel, never locally.
//
// Adapted from our WARP module's SOCKS5 server (same GPL-3.0 codebase);
// the DNS server queried inside the tunnel comes from the .conf.

import (
	"context"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"net/netip"
	"strconv"
	"sync"
	"time"

	"github.com/amnezia-vpn/amneziawg-go/v3/tun/netstack"
)

const (
	socksVersion  = 0x05
	cmdConnect    = 0x01
	cmdUDPAssoc   = 0x03
	atypIPv4      = 0x01
	atypDomain    = 0x03
	atypIPv6      = 0x04
	repSuccess    = 0x00
	repGeneral    = 0x01
	repHostUnreach = 0x04
	repCmdNotSup  = 0x07
	repAtypNotSup = 0x08
)

func serveSOCKS5(listener net.Listener, tunNet *netstack.Net, dnsServer netip.Addr) {
	for {
		conn, err := listener.Accept()
		if err != nil {
			return // listener closed by Stop
		}
		go handleSOCKS5(conn, tunNet, dnsServer)
	}
}

func handleSOCKS5(conn net.Conn, tunNet *netstack.Net, dnsServer netip.Addr) {
	defer func() { _ = conn.Close() }()
	_ = conn.SetDeadline(time.Now().Add(30 * time.Second))

	// Greeting: VER, NMETHODS, METHODS...
	header := make([]byte, 2)
	if _, err := io.ReadFull(conn, header); err != nil || header[0] != socksVersion {
		return
	}
	methods := make([]byte, int(header[1]))
	if _, err := io.ReadFull(conn, methods); err != nil {
		return
	}
	// No authentication: bound to 127.0.0.1 only.
	if _, err := conn.Write([]byte{socksVersion, 0x00}); err != nil {
		return
	}

	// Request: VER, CMD, RSV, ATYP, DST.ADDR, DST.PORT
	req := make([]byte, 4)
	if _, err := io.ReadFull(conn, req); err != nil || req[0] != socksVersion {
		return
	}
	host, port, err := readAddr(conn, req[3])
	if err != nil {
		writeReply(conn, repAtypNotSup, nil)
		return
	}
	_ = conn.SetDeadline(time.Time{})

	switch req[1] {
	case cmdConnect:
		handleConnect(conn, tunNet, dnsServer, host, port)
	case cmdUDPAssoc:
		handleUDPAssociate(conn, tunNet, dnsServer)
	default:
		writeReply(conn, repCmdNotSup, nil)
	}
}

// readAddr reads DST.ADDR+DST.PORT for the given address type and returns
// host (IP literal or domain) and port.
func readAddr(r io.Reader, atyp byte) (string, int, error) {
	var host string
	switch atyp {
	case atypIPv4:
		buf := make([]byte, 4)
		if _, err := io.ReadFull(r, buf); err != nil {
			return "", 0, err
		}
		host = net.IP(buf).String()
	case atypIPv6:
		buf := make([]byte, 16)
		if _, err := io.ReadFull(r, buf); err != nil {
			return "", 0, err
		}
		host = net.IP(buf).String()
	case atypDomain:
		lenBuf := make([]byte, 1)
		if _, err := io.ReadFull(r, lenBuf); err != nil {
			return "", 0, err
		}
		buf := make([]byte, int(lenBuf[0]))
		if _, err := io.ReadFull(r, buf); err != nil {
			return "", 0, err
		}
		host = string(buf)
	default:
		return "", 0, errors.New("unsupported address type")
	}
	portBuf := make([]byte, 2)
	if _, err := io.ReadFull(r, portBuf); err != nil {
		return "", 0, err
	}
	return host, int(binary.BigEndian.Uint16(portBuf)), nil
}

func writeReply(conn net.Conn, rep byte, bound *net.UDPAddr) {
	reply := []byte{socksVersion, rep, 0x00, atypIPv4, 127, 0, 0, 1, 0, 0}
	if bound != nil {
		binary.BigEndian.PutUint16(reply[8:10], uint16(bound.Port))
	}
	_, _ = conn.Write(reply)
}

// resolveInTunnel resolves a domain via DNS servers inside the tunnel.
// IP literals pass through. IPv4 results are preferred (the IPv4 path is
// the reliable one); all results are returned for connect fallback.
func resolveInTunnel(ctx context.Context, tunNet *netstack.Net, dnsServer netip.Addr, host string) ([]net.IP, error) {
	if ip := net.ParseIP(host); ip != nil {
		return []net.IP{ip}, nil
	}
	resolver := &net.Resolver{
		PreferGo: true,
		Dial: func(ctx context.Context, network, address string) (net.Conn, error) {
			// Query the first tunnel DNS server; netstack dials it
			// through the MASQUE tunnel.
			return tunNet.DialContext(ctx, "udp", net.JoinHostPort(dnsServer.String(), "53"))
		},
	}
	ips, err := resolver.LookupIP(ctx, "ip", host)
	if err != nil {
		return nil, err
	}
	if len(ips) == 0 {
		return nil, errors.New("no addresses for " + host)
	}
	// Stable partition: IPv4 first.
	var v4, v6 []net.IP
	for _, ip := range ips {
		if ip.To4() != nil {
			v4 = append(v4, ip)
		} else {
			v6 = append(v6, ip)
		}
	}
	return append(v4, v6...), nil
}

func handleConnect(client net.Conn, tunNet *netstack.Net, dnsServer netip.Addr, host string, port int) {
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	ips, err := resolveInTunnel(ctx, tunNet, dnsServer, host)
	if err != nil {
		writeReply(client, repHostUnreach, nil)
		return
	}
	var upstream net.Conn
	var lastErr error
	for _, ip := range ips {
		upstream, lastErr = tunNet.DialContext(ctx, "tcp",
			net.JoinHostPort(ip.String(), strconv.Itoa(port)))
		if lastErr == nil {
			break
		}
	}
	if upstream == nil {
		writeReply(client, repHostUnreach, nil)
		return
	}
	defer func() { _ = upstream.Close() }()
	writeReply(client, repSuccess, nil)
	relay(client, upstream)
}

type closeWriter interface{ CloseWrite() error }

func relay(a, b net.Conn) {
	var wg sync.WaitGroup
	wg.Add(2)
	copyOne := func(dst, src net.Conn) {
		defer wg.Done()
		_, _ = io.Copy(dst, src)
		if cw, ok := dst.(closeWriter); ok {
			_ = cw.CloseWrite()
		} else {
			_ = dst.Close()
		}
	}
	go copyOne(a, b)
	go copyOne(b, a)
	wg.Wait()
	_ = a.Close()
	_ = b.Close()
}

// handleUDPAssociate relays SOCKS5 UDP datagrams through one upstream
// packet socket inside the tunnel until the TCP control connection closes.
func handleUDPAssociate(client net.Conn, tunNet *netstack.Net, dnsServer netip.Addr) {
	udpListener, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.ParseIP("127.0.0.1"), Port: 0})
	if err != nil {
		writeReply(client, repGeneral, nil)
		return
	}
	defer func() { _ = udpListener.Close() }()

	// One upstream packet socket per address family inside the tunnel,
	// created lazily (netstack has no ListenPacket; ListenUDPAddrPort is
	// the packet-socket entry point).
	var clientAddrMu sync.Mutex
	var clientAddr *net.UDPAddr

	// Upstream -> client, wrapping in a SOCKS5 UDP header.
	readUpstream := func(pc net.PacketConn) {
		buf := make([]byte, 65535)
		for {
			n, addr, err := pc.ReadFrom(buf)
			if err != nil {
				return
			}
			clientAddrMu.Lock()
			dst := clientAddr
			clientAddrMu.Unlock()
			if dst == nil {
				continue
			}
			udpAddr, ok := addr.(*net.UDPAddr)
			if !ok {
				continue
			}
			packet := make([]byte, 0, 22+n)
			packet = append(packet, 0, 0, 0) // RSV + FRAG
			if ip4 := udpAddr.IP.To4(); ip4 != nil {
				packet = append(packet, atypIPv4)
				packet = append(packet, ip4...)
			} else {
				packet = append(packet, atypIPv6)
				packet = append(packet, udpAddr.IP.To16()...)
			}
			var portBuf [2]byte
			binary.BigEndian.PutUint16(portBuf[:], uint16(udpAddr.Port))
			packet = append(packet, portBuf[:]...)
			packet = append(packet, buf[:n]...)
			_, _ = udpListener.WriteToUDP(packet, dst)
		}
	}

	var upMu sync.Mutex
	upstreams := map[bool]net.PacketConn{}
	getUpstream := func(v6 bool) (net.PacketConn, error) {
		upMu.Lock()
		defer upMu.Unlock()
		if pc, ok := upstreams[v6]; ok {
			return pc, nil
		}
		unspec := netip.IPv4Unspecified()
		if v6 {
			unspec = netip.IPv6Unspecified()
		}
		pc, err := tunNet.ListenUDPAddrPort(netip.AddrPortFrom(unspec, 0))
		if err != nil {
			return nil, err
		}
		upstreams[v6] = pc
		go readUpstream(pc)
		return pc, nil
	}
	defer func() {
		upMu.Lock()
		defer upMu.Unlock()
		for _, pc := range upstreams {
			_ = pc.Close()
		}
	}()

	writeReply(client, repSuccess, udpListener.LocalAddr().(*net.UDPAddr))

	done := make(chan struct{})
	var once sync.Once
	closeAll := func() {
		once.Do(func() {
			close(done)
			_ = udpListener.Close()
			upMu.Lock()
			for _, pc := range upstreams {
				_ = pc.Close()
			}
			upMu.Unlock()
		})
	}
	// Association lives as long as the TCP control connection.
	go func() {
		buf := make([]byte, 1)
		_, _ = client.Read(buf)
		closeAll()
	}()

	// Client -> upstream.
	buf := make([]byte, 65535)
	for {
		n, addr, err := udpListener.ReadFromUDP(buf)
		if err != nil {
			return
		}
		clientAddrMu.Lock()
		if clientAddr == nil {
			clientAddr = addr
		}
		known := clientAddr
		clientAddrMu.Unlock()
		if !addr.IP.Equal(known.IP) || addr.Port != known.Port {
			continue // only the associated client
		}
		if n < 4 || buf[2] != 0 {
			continue // fragmented datagrams are not supported
		}
		host, port, headerLen, err := parseUDPHeader(buf[:n])
		if err != nil {
			continue
		}
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		ips, err := resolveInTunnel(ctx, tunNet, dnsServer, host)
		cancel()
		if err != nil || len(ips) == 0 {
			continue
		}
		dst := &net.UDPAddr{IP: ips[0], Port: port}
		if pc, err := getUpstream(ips[0].To4() == nil); err == nil {
			_, _ = pc.WriteTo(buf[headerLen:n], dst)
		}
		select {
		case <-done:
			return
		default:
		}
	}
}

// parseUDPHeader parses RSV(2)+FRAG(1)+ATYP+ADDR+PORT from a SOCKS5 UDP
// datagram and returns host, port and total header length.
func parseUDPHeader(packet []byte) (string, int, int, error) {
	if len(packet) < 4 {
		return "", 0, 0, errors.New("short datagram")
	}
	rest := packet[3:]
	atyp := rest[0]
	rest = rest[1:]
	var host string
	switch atyp {
	case atypIPv4:
		if len(rest) < 4+2 {
			return "", 0, 0, errors.New("short ipv4 datagram")
		}
		host = net.IP(rest[:4]).String()
		rest = rest[4:]
	case atypIPv6:
		if len(rest) < 16+2 {
			return "", 0, 0, errors.New("short ipv6 datagram")
		}
		host = net.IP(rest[:16]).String()
		rest = rest[16:]
	case atypDomain:
		if len(rest) < 1 {
			return "", 0, 0, errors.New("short domain datagram")
		}
		nameLen := int(rest[0])
		if len(rest) < 1+nameLen+2 {
			return "", 0, 0, errors.New("short domain datagram")
		}
		host = string(rest[1 : 1+nameLen])
		rest = rest[1+nameLen:]
	default:
		return "", 0, 0, errors.New("unsupported address type")
	}
	port := int(binary.BigEndian.Uint16(rest[:2]))
	return host, port, len(packet) - len(rest) + 2, nil
}
