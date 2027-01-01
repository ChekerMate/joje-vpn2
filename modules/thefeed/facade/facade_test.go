package facade

import (
	"encoding/json"
	"fmt"
	"net/http"
	"testing"
	"time"
)

// These tests run in CI inside the pinned upstream clone (the facade
// is copied to joje/facade there): they prove the real client UI
// comes up on loopback, that it is auth-protected, and that the
// built-in public profiles are served. They do not prove DNS feed
// traffic on a real line -- that needs a chosen profile + resolver.

func TestParseConfig(t *testing.T) {
	// Plain path: what ModuleCore.startFeed passes today.
	cfg, err := parseConfig("/data/thefeed")
	if err != nil || cfg.WorkDir != "/data/thefeed" || cfg.Port != uiPort {
		t.Fatalf("plain path: %+v, %v", cfg, err)
	}
	// JSON form.
	cfg, err = parseConfig(`{"workDir":"/data/x","port":18081}`)
	if err != nil || cfg.WorkDir != "/data/x" || cfg.Port != 18081 {
		t.Fatalf("json workDir: %+v, %v", cfg, err)
	}
	cfg, err = parseConfig(`{"dataDir":"/data/y"}`)
	if err != nil || cfg.WorkDir != "/data/y" || cfg.Port != uiPort {
		t.Fatalf("json dataDir: %+v, %v", cfg, err)
	}
	if _, err := parseConfig(""); err == nil {
		t.Fatal("empty arg accepted")
	}
	if _, err := parseConfig(`{"port":18080}`); err == nil {
		t.Fatal("json without workDir accepted")
	}
	if _, err := parseConfig(`{bad`); err == nil {
		t.Fatal("malformed json accepted")
	}
}

func TestStartServesAuthProtectedUIWithPublicProfiles(t *testing.T) {
	dir := t.TempDir()
	// port -1 = kernel-assigned, so CI never collides on 18080.
	arg := fmt.Sprintf(`{"workDir":%q,"port":-1}`, dir)
	port, err := Start(arg)
	if err != nil {
		t.Fatalf("Start: %v", err)
	}
	defer Stop()
	if port <= 0 || Port() != port {
		t.Fatalf("port = %d, Port() = %d", port, Port())
	}
	// Idempotent while running.
	if again, err := Start(arg); err != nil || again != port {
		t.Fatalf("second Start = %d, %v; want %d", again, err, port)
	}
	pw := Password()
	if len(pw) < 40 {
		t.Fatalf("per-launch password too short: %d chars", len(pw))
	}

	client := &http.Client{Timeout: 5 * time.Second}
	base := fmt.Sprintf("http://127.0.0.1:%d", port)

	// No credentials: loopback must not be readable by other apps.
	resp, err := client.Get(base + "/api/profiles/defaults")
	if err != nil {
		t.Fatalf("unauthenticated GET: %v", err)
	}
	_ = resp.Body.Close()
	if resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("unauthenticated GET = HTTP %d, want 401", resp.StatusCode)
	}

	// With the per-launch secret: the built-in public profiles.
	req, _ := http.NewRequest(http.MethodGet, base+"/api/profiles/defaults", nil)
	req.SetBasicAuth("thefeed", pw)
	resp, err = client.Do(req)
	if err != nil {
		t.Fatalf("authenticated GET: %v", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("authenticated GET = HTTP %d, want 200", resp.StatusCode)
	}
	var body struct {
		Profiles []struct {
			Nickname string `json:"nickname"`
			Domain   string `json:"domain"`
		} `json:"profiles"`
		Resolvers []string `json:"resolvers"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&body); err != nil {
		t.Fatalf("decode defaults: %v", err)
	}
	if len(body.Profiles) == 0 {
		t.Fatal("no built-in public profiles served")
	}
	for _, p := range body.Profiles {
		if p.Nickname == "" || p.Domain == "" {
			t.Fatalf("public profile missing nickname/domain: %+v", p)
		}
		// Names only in logs; domains/keys stay out of CI output.
		t.Logf("public profile: %s", p.Nickname)
	}
	if len(body.Resolvers) == 0 {
		t.Fatal("no shared resolver preset served with public profiles")
	}
	t.Logf("public profiles: %d, resolver preset: %d", len(body.Profiles), len(body.Resolvers))
	if Version() == "" {
		t.Fatal("empty Version()")
	}
}
