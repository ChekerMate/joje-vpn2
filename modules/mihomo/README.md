# mihomo / Clash.Meta module (`mihomo-arm64.zip`)

Downloadable engine module for Joje VPN2, built by
`.github/workflows/module-mihomo.yml` and published to the `modules-v1`
GitHub Release. See `ENGINES.md` (mihomo section) for the module
architecture rules.

## What it is

- The signed AAR from
  [flint-proxy/libmihomo-android](https://github.com/flint-proxy/libmihomo-android)
  (formerly `oviron/libmihomo-android`), pinned to release
  **`v1.19.36-flint.5`** (2026-12-31, GPL-3.0, bridgeABI 4). CI
  downloads that exact AAR, verifies its pinned SHA-256
  (`4c1bc6d1…e3c1`) **and** its detached OpenPGP signature against the
  pinned key fingerprint `1139 C91B 6525 883E 6783 DCF0 4A94 DA48
  8A4C 5033`, strips it to arm64-v8a, dexes the Kotlin facade plus
  the Java wrapper with d8, and packages:

  ```text
  mihomo-arm64.zip
  ├── module.json
  ├── classes.dex          (ir.joje.module.mihomo.MihomoModule + io.github.oviron.libmihomo.*)
  └── lib/arm64-v8a/
      ├── libclash.so        (mihomo core, c-shared Go, ~47.7 MB)
      └── libmihomo-jni.so   (JNI shim, ~14 KB)
  ```

- **Fork disclosure:** the core is the **flint-proxy fork of
  MetaCubeX/mihomo** (`v1.19.36-flint.5` on upstream `v1.19.36`), with
  current browser TLS fingerprints and Xray-core interop fixes
  (upstream `FORK.md`); a profile written for upstream mihomo works
  unchanged. It is not a vanilla MetaCubeX build, and there is no
  official MetaCubeX Android AAR — building our own gomobile facade
  over MetaCubeX/mihomo was rejected: mihomo has no gomobile entry
  point, so that route means maintaining a cgo bridge (config apply,
  providers, geo data, TUN/protect hooks) ourselves. No upstream code
  is copied into this repo.
- **Size: ~16.6 MB download** (zip; `libclash.so` deflates from
  47.7 MB), ~47.7 MB extracted. That is why it is a downloadable
  module, not bundled in the APK. The upstream AAR is ~52 MB because
  it also carries armeabi-v7a and x86_64; those never enter the
  package.
- The facade is Kotlin: `classes.dex` references `kotlin.*`, resolved
  at runtime from the host APK's kotlin-stdlib via the DexClassLoader
  parent. The stdlib is a pinned compile-classpath input in CI only
  (2.2.10, matching the host) and is **not** packaged. If the host
  ever stops being a Kotlin app, this module breaks at class load.

## API

Java entry class `ir.joje.module.mihomo.MihomoModule`
(process `:engine_mihomo`):

```java
public int start(String yamlConfig) throws Exception; // returns 10820
public void stop();
public String version(); // "mihomo-1.0.0+libmihomo-android.v1.19.36-flint.5"
```

Upstream facade used (`io.github.oviron.libmihomo.Clash`, bridgeABI 4):
`load(nativeLibDir)`, `quickSetup(initJson, setupJson, cb)` (init +
apply `home-dir/config.yaml` with listeners open; empty callback
result = success), `stopTun()` (also closes all inbounds when no TUN
runs). `startTUN` is deliberately never called — sing-box owns the
TUN and chains to SOCKS 10820.

Native loading: the host contract passes no library directory, so the
wrapper `System.loadLibrary("clash"/"mihomo-jni")` via the
DexClassLoader search path, reads the real path back from
`/proc/self/maps`, then calls `Clash.load(dir)` (a no-op reload plus
upstream's bridgeABI checks). The mihomo home dir is derived from the
extracted layout (`modules/mihomo/lib/arm64-v8a` →
`modules/mihomo/home`) and persists across restarts, so geo databases
and the provider cache survive; it holds `config.yaml` with proxy
credentials — app-private only, never log or share.

## YAML contract

`start(yamlConfig)` takes a full Clash/mihomo profile. It must define
top-level `proxies:` and/or `proxy-providers:` — a proxy-less profile
would route DIRECT and is refused. Before applying, the wrapper
rewrites the profile line-wise (no YAML parser in the module):

- **Stripped top-level keys** (with their blocks): `port`,
  `socks-port`, `mixed-port`, `redir-port`, `tproxy-port`,
  `allow-lan`, `bind-address`, `listeners`, `tunnels`, `tun`,
  `external-controller*`, `secret`, `authentication`,
  `skip-auth-prefixes`.
- **`dns.listen` is blanked** (`listen: ""`): mihomo's resolver still
  answers its own lookups (fake-ip etc. keep working for SOCKS
  clients), it just does not serve DNS to the LAN.
- **Appended enforced block:** `port: 0`, `socks-port: 10820`,
  `mixed-port: 0`, `redir-port: 0`, `tproxy-port: 0`,
  `allow-lan: false`, `bind-address: 127.0.0.1`,
  `tun: {enable: false}`.
- Everything else — proxies, proxy-groups, rules, rule-providers,
  dns resolver settings, `mode`, sniffing — passes through unchanged.
  Group selection is whatever the profile defaults to (first member /
  persisted selection in home); there is no group-picker API in this
  module yet.

Anything the line rewrite misses (e.g. quoted top-level keys like
`"tun":`) collides with the appended keys and mihomo's yaml.v3 parser
refuses duplicate keys — a loud `start()` failure, never a silently
exposed inbound or a second TUN.

**Ports: SOCKS5 `127.0.0.1:10820` only** (TCP CONNECT + UDP
ASSOCIATE, no auth). 10820 was unused in the host (10808 Xray, 10810
Firefox, 10811 WARP, 10812 AmneziaWG, 10813/10814 Tor, 10815 DNS,
10816/10817 Slipstream, 18080 thefeed).

`start()` returns 10820 only after `quickSetup` succeeded **and** the
SOCKS inbound answers a no-auth greeting. That proves the inbound is
open, not that the selected upstream proxy works — the host should
still verify exit IP / delay itself.

## Honest limits

- **First apply can be slow:** profiles with GEOIP/GEOSITE rules
  download a geo database into the home dir, and `proxy-providers`
  are fetched, during apply. The wrapper waits up to ~110 s; on
  timeout it throws and the **host must kill `:engine_mihomo`** (the
  apply may still land afterwards and open the inbound). On a clean
  refusal the wrapper closes all inbounds before throwing
  (fail-closed; a previously running profile does not keep serving).
- **Own process only** (`:engine_mihomo`). `libclash.so` carries a Go
  runtime; loading it in the libbox process will clash. The host must
  also keep this process's sockets out of its own TUN (VpnService
  protect / per-process routing is the host's job; in SOCKS-only mode
  there is no protect callback into mihomo). If the host routes the
  engine process through the TUN, mihomo's upstream dials loop.
- **`stop()` closes inbounds but does not unload the core:** the Go
  runtime and applied config stay in-process. `start()` re-applies a
  new profile in the same process; kill the process for a full reset.
- **Upstream trust:** a single-maintainer fork that renamed orgs
  (oviron → flint-proxy) with five `flint.*` releases in two days
  (2026-12-30/31). The pin + SHA-256 + GPG check make what we ship
  exactly what was reviewed, but a bump must be deliberate: re-check
  `CHANGELOG.md`/`FORK.md`, bridgeABI, and the signing key.
- Rules that send traffic DIRECT (e.g. `GEOIP,IR,DIRECT`,
  `MATCH,DIRECT`) do exactly that — that is the profile author's
  choice, and the wrapper does not second-guess it beyond refusing
  proxy-less profiles.
- Untested on a real device until Joje tries it; CI only proves the
  AAR verifies, the wrapper compiles/dexes, and the published asset
  hash matches.

## Attribution

libmihomo-android and the mihomo core © flint-proxy / MetaCubeX,
GPL-3.0 (see upstream LICENSE). This module's own code is part of
Joje VPN2 (GPL-3.0). Corresponding source for the shipped binary:
this repo's `modules/mihomo/` plus the pinned upstream release named
in `module.json`.
