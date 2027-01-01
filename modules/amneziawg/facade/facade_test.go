package facade

import (
	"encoding/base64"
	"strings"
	"testing"
)

// Dummy 32-byte keys (all zero / all one) — not real credentials.
var (
	dummyPriv = base64.StdEncoding.EncodeToString(make([]byte, 32))
	dummyPub  = base64.StdEncoding.EncodeToString(func() []byte {
		b := make([]byte, 32)
		for i := range b {
			b[i] = 1
		}
		return b
	}())
)

func TestParseAndUAPIPreservesObfuscation(t *testing.T) {
	conf := "[Interface]\n" +
		"PrivateKey = " + dummyPriv + "\n" +
		"Address = 10.8.0.2/32\n" +
		"DNS = 1.1.1.1\n" +
		"MTU = 1280\n" +
		"Jc = 4\nJmin = 40\nJmax = 70\n" +
		"S1 = 15\nS2 = 18\nS3 = 20\nS4 = 22\n" +
		"H1 = 123456789\nH2 = 987654321\nH3 = 555555555\nH4 = 444444444\n" +
		"I1 = <b 0xc0ffee><r 10>\nI2 = <b 0x1234>\n" +
		"[Peer]\n" +
		"PublicKey = " + dummyPub + "\n" +
		"Endpoint = 203.0.113.7:51820\n" +
		"AllowedIPs = 0.0.0.0/0, ::/0\n" +
		"PersistentKeepalive = 25\n"
	cfg, err := parseConf(conf)
	if err != nil {
		t.Fatal(err)
	}
	if len(cfg.localAddrs) != 1 || cfg.localAddrs[0].String() != "10.8.0.2" {
		t.Fatalf("localAddrs = %v", cfg.localAddrs)
	}
	uapi, err := cfg.uapi()
	if err != nil {
		t.Fatal(err)
	}
	for _, want := range []string{
		"jc=4", "jmin=40", "jmax=70",
		"s1=15", "s2=18", "s3=20", "s4=22",
		"h1=123456789", "h2=987654321", "h3=555555555", "h4=444444444",
		"i1=<b 0xc0ffee><r 10>", "i2=<b 0x1234>",
		"endpoint=203.0.113.7:51820",
		"allowed_ip=0.0.0.0/0", "allowed_ip=::/0",
		"persistent_keepalive_interval=25",
		"replace_peers=true",
	} {
		if !strings.Contains(uapi, want+"\n") {
			t.Errorf("uapi missing %q\n---\n%s", want, uapi)
		}
	}
}

func TestParseRejectsMissingKey(t *testing.T) {
	if _, err := parseConf("[Interface]\nAddress = 10.0.0.2/32\n[Peer]\n"); err == nil {
		t.Fatal("expected error for missing PrivateKey")
	}
}
