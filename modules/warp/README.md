# WARP / MASQUE module (`warp-arm64.zip`)

Downloadable engine module for Joje VPN2, built by
`.github/workflows/module-warp.yml` and published to the `modules-v1`
GitHub Release. See `ENGINES.md` (WARP/usque section) for the module
architecture rules.

## What it is

- Go facade (`facade/`) over [Diniboy1123/usque](https://github.com/Diniboy1123/usque)
  (MIT), pinned in `go.mod` to commit `671805cc9fd54748ace416710c886d556fb33bd0`
  (2026-12-13). usque's `api/` is unstable upstream — the pin is deliberate.
- Only usque's public packages (`api`, `config`) are imported. Its
  `internal/` package (key/cert generation, SOCKS5 server) is not
  importable from outside the usque module, so the facade reimplements
  those small pieces itself (`facade/socks5.go`); no usque code is copied.
- `gomobile bind -target=android/arm64 -androidapi 26` (NDK 28) → AAR;
  the workflow strips any non-arm64 ABI, dexes the gomobile classes plus
  the Java wrapper with d8, and packages:

  ```
  warp-arm64.zip
  ├── module.json
  ├── classes.dex          (ir.joje.module.warp.WarpModule + gomobile facade/go.*)
  └── lib/arm64-v8a/libgojni.so
  ```

## API

Go (gomobile-bindable, package `facade`):

```go
func Start(configDir string) (socksPort int, err error)
func Stop()
func Version() string
```

Java entry class `ir.joje.module.warp.WarpModule`:

```java
public int start(String configDir) throws Exception; // returns 10811
public void stop();
public String version();
```

`start()` registers a free WARP device if `configDir/config.json` does not
exist (account register + P-256 MASQUE key enroll, exactly usque's
`register` flow; config format is usque-compatible), persists it there
(mode 0600 — it contains device keys, never log or share it), then runs
the MASQUE (CONNECT-IP over QUIC/HTTP3, endpoint :443, cert pinned to the
enrolled endpoint key) tunnel with a SOCKS5 proxy (TCP CONNECT + UDP
ASSOCIATE, domain DNS resolved inside the tunnel) on `127.0.0.1:10811`.
The host chains sing-box/hev to that SOCKS5 port.

Calling `start()` implies the user accepted Cloudflare's terms
(https://www.cloudflare.com/application/terms/) — surface that in the UI
before first start.

## Honest limits

- **Own process only.** The module carries a Go runtime; loading it in the
  libbox process will clash. Host must also keep this process's sockets
  out of its own TUN (VpnService protect / per-process routing is the
  host's job; the facade API has no protect callback).
- **No endpoint scanning, no country selection.** It dials the single
  enrolled endpoint (IPv4, QUIC/UDP :443) and WARP picks the nearest
  colo. If that endpoint/UDP is blocked on the user's line, the tunnel
  retries every 2 s and SOCKS dials fail until it connects — `start()`
  returning 10811 does **not** mean the tunnel is up. (Aether is the
  scanning engine; see ENGINES.md.) No HTTP/2 fallback in v1.
- **Registration needs the clearnet**: `api.cloudflareclient.com` plus
  DNS (facade sets a 1.1.1.1/1.0.0.1 resolver on Android). If those are
  filtered, first start fails with an error; later starts reuse
  `config.json`.
- Free WARP account only — no WARP+ license key support in v1.
- Untested on a real device until Joje tries it; CI only proves it
  builds, packages, and the asset hash matches.

## Attribution

usque © Diniboy1123, MIT (see upstream LICENSE.md). This module's own
code is part of Joje VPN2 (GPL-3.0).
