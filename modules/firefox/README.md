# Firefox / Arman module (`firefox-arm64.zip`)

Downloadable engine module for Joje VPN2, built by
`.github/workflows/module-firefox.yml` and published to the `modules-v1`
GitHub Release. See `ENGINES.md` (Firefox VPN / Arman section) for the
module architecture rules.

> **Unofficial.** This wraps [armanlife/arman-vpn-client](https://github.com/armanlife/arman-vpn-client),
> an independent client for Mozilla's free Firefox-account VPN (IP
> Protection). It is **not made, sponsored, or endorsed by Mozilla**.
> Using an unofficial client may violate Mozilla's terms and risks the
> account being limited or banned. User's own Mozilla account only,
> labeled clearly in the UI, never a shared/borrowed account.

## What it is

- Thin Go facade (`facade/`) over upstream's own gomobile entry point
  `core/mobile`, pinned to commit
  `31d8524871cafcd61b8f0843f71a8244f54d578b` (2026-12-31, GPL-3.0).
  CI clones that exact commit, copies the facade into the clone at
  `core/joje/facade/` (upstream's `internal/` packages are not
  importable from outside its module), and binds it. No upstream code
  is copied into this repo; upstream `go.mod` pins stay untouched.
- `gomobile bind -target=android/arm64 -androidapi 26` (NDK 28) → AAR;
  the workflow strips any non-arm64 ABI, dexes the gomobile classes plus
  the Java wrapper with d8, and packages:

  ```text
  firefox-arm64.zip
  ├── module.json
  ├── classes.dex          (ir.joje.module.firefox.FirefoxModule + gomobile facade/go.*)
  └── lib/arm64-v8a/libgojni.so
  ```

- Expect a large module (gVisor + QUIC + uTLS in the core; upstream
  estimate ~15–25 MB arm64). That is why it is a downloadable module,
  not bundled in the APK.

## API

Java entry class `ir.joje.module.firefox.FirefoxModule`
(process `:engine_firefox`):

```java
public int start(String configDir) throws Exception; // returns 10810
public void stop();
public String version();          // "firefox-1.0.0+arman.31d8524871ca"
public String dashboard();        // "127.0.0.1:<random port>" or ""
public String dashboardUrl() throws Exception; // one-time login link
public String proxyAddress();     // "127.0.0.1:10810" or "" if not listening
public boolean isOn();
public void connect();
public void setOn(boolean on);
public String lastError();
public String exitCountry();
public String speed();            // "down,up" bytes/sec
```

Upstream `core/mobile` at the pin (what the facade wraps):
`Start(dataDir string, on bool) error`, `Stop()`, `SetOn(bool)`,
`Connect()`, `IsOn() bool`, `Running() bool`,
`DashboardAddress() string`, `ProxyAddress() string`,
`LastError() string`, `ExitCountry() string`, `Speed() string`,
`SetTimeZone(name string, offsetSeconds int32)`. The facade adds the
fixed-port contract, dashboard readiness wait, and the login link.

## Ports and sign-in flow

- **SOCKS5: `127.0.0.1:10810`** — upstream's default
  (`config.DefaultProxyListen`), no username/password. The facade
  enforces `proxy.listen=127.0.0.1:10810` (and clears any SOCKS
  credentials) in an existing `config.json` so the host's fixed
  sing-box socks outbound always matches; a fresh `configDir` already
  defaults to exactly that. (10816 was rejected: Slipstream owns
  10816/10817 in the host app.)
- **Dashboard: `127.0.0.1:<OS-chosen random port>`** — upstream's
  private dashboard (`UsePrivateDashboard`): binds `127.0.0.1:0`, and
  its HTTP API answers only requests carrying the per-run local token
  from `<configDir>/local-api.token` in the `X-Local-Token` header.
  Never hard-code the port; read it from `dashboard()`.
- **Sign-in:** `start(configDir)` → `dashboardUrl()` mints a one-time,
  15-minute, single-use login link (`POST /api/session/link` with the
  local token → `http://127.0.0.1:<port>/app/login/<code>`) → host
  opens it in a WebView → user signs in with **their own** Mozilla
  account inside the dashboard (email/password form with
  captcha/unblock/TOTP steps, or upstream's browser sign-in against
  accounts.firefox.com). The core exchanges the session for Guardian
  ProxyPass tokens and stores them in `configDir`. The host app never
  sees or copies the Firefox password. Do not log the login-link URL.
- **Ready check:** `start()` returning 10810 does **not** mean the
  tunnel is up. With no account signed in, upstream does not start the
  proxy engine at all (no SOCKS listener) and waits for an account.
  Wait for `proxyAddress()` non-empty (and/or `isOn()`, or
  `GET /api/status` with `X-Local-Token`) before chaining sing-box TUN
  traffic to 10810.

`configDir` holds `config.json`, account tokens, `local-api.token`,
`dashboard.key`, logs — app-private storage only, never log or share.

## Honest limits

- **Unofficial + Mozilla ToS/account risk** (see banner). Mozilla can
  change endpoints or block unofficial clients at any time; expect
  breakage, and the pin must then be bumped deliberately.
- **TCP ports 80, 443, 8080, 8443 only** (upstream README): mail
  (25/465/587/993), SSH (22), etc. are refused through the tunnel
  (Git-over-SSH is rerouted to 443 by the core). UDP only on
  80/443/3478/8080/8443 and 49152–65534.
- **50 GB/month per Firefox account** — Mozilla's free-tier limit,
  not ours; multiple accounts/rotation is upstream's feature, not
  something the host should automate around the limit.
- **Own process only** (`:engine_firefox`). The module carries a Go
  runtime; loading it in the libbox process will clash. The host must
  also keep this process's sockets out of its own TUN (VpnService
  protect / per-process routing is the host's job; the facade has no
  protect callback). Upstream's own TUN mode (hev-socks5-tunnel via
  `TunConfig`) is deliberately not used — sing-box owns the TUN and
  chains to SOCKS 10810.
- **No WARP relay:** upstream can carry its Mozilla connection over a
  separate WARP engine binary (`SetWarpEngine`); this module does not
  ship one, so that path stays unavailable. Sign-in and the Fastly
  H2/H3 tunnel need the clearnet to Mozilla/Fastly endpoints; if those
  are filtered on the user's line, sign-in/connect will fail honestly
  in the dashboard status.
- Changing the SOCKS port or adding SOCKS credentials in the dashboard
  settings will be reverted by the facade on next `start()` (fixed
  host contract above).
- Untested on a real device until Joje tries it; CI only proves it
  builds, packages, and the asset hash matches.

## Attribution

arman-vpn-client © armanlife, GPL-3.0 (see upstream LICENSE). This
module's own code is part of Joje VPN2 (GPL-3.0). Corresponding source
for the shipped binary: this repo's `modules/firefox/` plus the pinned
upstream commit named in `module.json`.
