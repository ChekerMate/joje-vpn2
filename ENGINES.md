# Joje VPN2 — Engine embedding research

Target: Android arm64-v8a only, Kotlin/Compose, minSdk 26, compileSdk 34,
GitHub Actions CI, repo `ChekerMate/joje-vpn2`. Existing core: sing-box
`libbox.aar` built in CI with gomobile (see `.github/workflows/build.yml`),
WireGuard via `com.wireguard.android:tunnel` Maven, hev-socks5-tunnel planned.

Researched 2027-01-01 from upstream repos/docs (links per engine). Sizes are
arm64-v8a, stripped, **estimates unless marked (sourced)** — measure the real
artifact in CI (`unzip -l`, `du -h`) before committing to a bundle decision.
No cloned code was executed for this document.

## ⚠️ The one constraint that decides everything: one Go runtime per process

libbox is a gomobile AAR. Almost every other engine below is also Go
(Xray, mihomo, dnstt, VayDNS, MasterDNS, usque, Psiphon, Lantern, Snowflake,
Arman, thefeed). Two independently built gomobile AARs in one process
**do not work**: duplicate `go.Seq`/`go.Universe` classes fail the Gradle
build, and even c-shared Go `.so`s embed a second Go runtime (libXray's own
README warns: "Use only one Go runtime per process"). IPtProxy exists
precisely because of this clash.

Three workable architectures, in order of preference for Joje VPN2:

1. **Merge into one gomobile bind (best long-term).** One Go facade module of
   ours imports the Go engines we want (dnstt/VayDNS/MasterDNS/usque/Xray…)
   and exposes a single AAR. Hard for sing-box itself (libbox is its own
   bind), so realistically: libbox stays, and *all other Go engines share one
   second AAR* — but that still collides with libbox in-process. So merging
   only helps if the merged AAR runs in its own process (option 2), or if we
   one day drop libbox.
2. **Separate process per engine family (recommended).** Declare engine
   services with `android:process=":engine_xray"` etc. Each process loads
   exactly one Go AAR, exposes a local SOCKS5 (127.0.0.1:port) + a tiny
   control channel (Binder/AIDL or localhost socket), and the main process
   keeps owning the TUN via sing-box/hev tun2socks pointing at that SOCKS5.
   This is also what makes **downloadable modules** feasible (below).
3. **Executable disguised as `.so` (proven pattern).** Cross-compile the
   engine as a PIE executable named `lib<engine>.so` in `jniLibs/arm64-v8a/`;
   Android extracts it to `nativeLibraryDir` (executable) and we
   `ProcessBuilder` it. Used by Slipstream clients, Tor Browser
   (lyrebird/snowflake), Orbot historically. No JNI, no Go-runtime clash,
   config via argv/files, SOCKS5 out. Downside: must be bundled at install
   time (see downloadable-module limits).

Non-Go engines (OpenVPN3 C++, OpenConnect C, strongSwan C, Tor C, Arti/Aether/
Slipstream Rust, JSch Java) do **not** clash with libbox and can live
in-process, subject to their own TUN-ownership conflicts (strongSwan,
OpenConnect and OpenVPN3 want to own the `VpnService` TUN themselves; run
them as the TUN owner for that session, or in SOCKS mode where supported).

## Downloadable modules (.so / AAR-dex) — feasibility rules

For a GitHub/sideload-distributed app (not Play — Play policy forbids
downloading executable code outside Play delivery):

- ✅ **`.so` via `System.load(absolutePath)`** from app-private storage:
  works. File must be arm64, 16 KB page-aligned (NDK 28 default), and we
  must verify SHA-256 + our own signature before loading, then mark it
  read-only.
- ✅ **Dex via `DexClassLoader`**: works; on Android 14+ dynamically loaded
  dex must be read-only before loading. An AAR is just a zip — unzip
  `classes.jar`→dex (pre-dex in CI, ship `.dex`+`.so` in the module zip)
  plus `jni/arm64-v8a/*.so`.
- ❌ **Downloaded executable** (option 3 pattern): cannot `exec` from
  app-writable storage on modern Android (W^X / SELinux, targetSdk 29+).
  Executable-`.so` engines must be bundled, or refactored to a JNI library.
- ⚠️ A downloaded gomobile AAR still brings its own Go runtime → it must be
  loaded in a **dedicated process** (option 2), never the libbox process.
- Module manifest we should ship per module: `{engine, version, abi,
  minSdk, sha256, size, entryClass, socksPort}`; download only on user tap,
  show size first (Joje's users are on slow/filtered links), keep last-good
  version for rollback.

Verdict column below uses: **Bundle** (small / must-exec / core),
**Module** (downloadable into own process), **External** (don't embed;
link/intent to the real app), **Skip** (not worth it vs. what we have).

## Summary table

| Engine | Official embedding route | License | arm64 size (est.) | Config format | Downloadable module? | Verdict |
|---|---|---|---|---|---|---|
| Xray (libXray) | Official AAR in GitHub releases (`libxray-android.zip`) or build: `python3 build/main.py android` (gomobile). Alt: 2dust/AndroidLibXrayLite | libXray MIT; Xray-core MPL-2.0 | ~15–25 MB `.so` | Xray JSON; share links (vless/trojan/…) converted by libXray; PattNG `fm/cs/fp` params | ✅ own process | **Module** (needed for PattNG params sing-box lacks) |
| mihomo (Clash.Meta) | No official AAR. Community signed AAR: oviron/libmihomo-android (`libclash.so` c-shared + Kotlin facade); or fork ClashMetaForAndroid's in-tree cgo bridge | GPL-3.0 | ~40 MB/ABI (sourced, libclash.so) | Clash YAML | ✅ own process, but huge download | **Skip** for now (sing-box covers protocols; revisit if Clash subs demanded) |
| AmneziaWG | Maven Central `com.zaneschepke:amneziawg-android` (embeddable tunnel lib, WG-Tunnel author); upstream amnezia-vpn/amneziawg-android is a full app | Apache-2.0 (lib); amneziawg-go MIT | ~2–4 MB | WireGuard `.conf` + `Jc/Jmin/Jmax/S1/S2/H1–H4/I1–I5` | ✅ but small enough to bundle | **Bundle** (replaces/complements wireguard tunnel lib; no gomobile clash) |
| OpenConnect | No AAR. `libopenconnect` C library + own JNI; reference app cernekee/ics-openconnect (fork it) | lib LGPL-2.1; ics-openconnect GPL-2.0 | ~3–6 MB (with GnuTLS/OpenSSL) | Server URL + user/pass/cert; protocol anyconnect/gp/pulse/f5/array | ✅ `.so`+dex | **Module**, low priority (own-account servers only) |
| strongSwan IKEv2 | No AAR. Fork `src/frontends/android` from strongswan/strongswan; ndk-build `Android.mk` + OpenSSL build script | GPL-2.0-or-later | ~4–8 MB | Profile fields / `.sswan` import; server must be in cert SAN | ⚠️ dex+so yes, but wants TUN ownership | **Module**, low priority; or External (official app) |
| Tor (C) | Maven Central `info.guardianproject:tor-android` (`libtor.so` + `TorService`) | BSD-3-Clause | ~6–10 MB + geoip | `torrc`, bridge lines (obfs4/snowflake/webtunnel) | ✅ | **Module** |
| Tor (Arti, Rust) | No official AAR. Own JNI/UniFFI over `arti-client` (cargo-ndk); young community Maven wrappers exist (ArtiTor, tor-kmp) — audit before use | MIT/Apache-2.0 | AAR 13.7 MB all-ABI (sourced, ArtiTor 0.1.1) | `arti.toml`-style; bridge support still maturing vs C Tor | ✅ | **Later** — C Tor first (bridges mature) |
| SSH | Pure Java: Maven `com.github.mwiede:jsch` (+ own SOCKS5 dynamic-forward code). Alt sshj (Apache-2.0, heavier) | JSch BSD-style | ~1 MB dex | host/port/user/password-or-key | ✅ trivially; just bundle | **Bundle** (cheapest engine we can add) |
| NaiveProxy | **Already in sing-box**: libbox standard AAR (API 23+) built `with_naive_outbound` via SagerNet cronet-go. Standalone: klzgrad/naiveproxy plugin APK / `libcronet.so` | BSD-3-Clause (Chromium/naive) | +~8–15 MB cronet in libbox (est.) | sing-box `naive` outbound JSON; `naive+https://user:pass@host` | n/a (in libbox) | **Bundle via libbox** — verify our CI libbox build includes the tag |
| OpenVPN3 | Official core is C++ + SWIG (`javacli/build-android` → `libovpncli.so` + Java API). Community Maven `io.github.tim06:openvpn` exists — **license caution**: wrapper claims Apache-2.0 but OpenVPN3 core is AGPL-3.0; verify before shipping | AGPL-3.0 (core) | ~3–5 MB | `.ovpn` profile text | ✅ | **Module** (AGPL fits our GPL-3.0 app; keep notices) |
| dnstt | Go, no AAR; own gomobile facade (proven by dnstt-xyz app: `gomobile bind ./mobile`) | CC0-1.0 (public domain) | ~5–8 MB | domain + server pubkey + resolver (DoH/DoT/UDP); `dnst://` URL spec exists | ✅ own process / merged DNS AAR | **Module** (merge with VayDNS/MasterDNS, below) |
| Slipstream | Rust (+picoquic C). No library API; proven pattern: cargo-ndk executable `libslipstream_client.so` run as subprocess | Apache-2.0 | ~5–10 MB | `--resolver IP:53 --domain s.example.com [--cert pin]`, TCP listen port | ❌ exec-only → bundle, or refactor to JNI lib | **Bundle** (exec pattern) or skip until JNI refactor |
| VayDNS | Go fork of dnstt (net2share/vaydns), no AAR; own gomobile facade (SlipNet does this via vaydns-mobile) | CC0-1.0 | ~5–8 MB | like dnstt + wire-format options; `-dnstt-compat` interop; `dnst://` | ✅ merged DNS AAR | **Module** (with dnstt) |
| MasterDNS / StormDNS / CottenDNS | Go (masterking32/MasterDnsVPN; StormDNS by NullRoute1970; CottenDNS by tajirax — note spelling "Cotten"). Community Android clients build `masterdnsvpn.aar` via gomobile + gVisor TUN bridge. Avoid WhiteDNS app code (source-available proprietary) | MIT (all three engines) | ~6–10 MB | `client_config.toml` + resolvers file; `masterdns://`/`stormdns://`/`cottendns://` base64-JSON links; SOCKS5 :18000 default | ✅ merged DNS AAR | **Module** — best DNS-tunnel family for national-net; one engine (Cotten, compat with older) may cover all three |
| WARP/MASQUE — usque | Go (Diniboy1123/usque), CLI-first; `api/` package unstable, upstream recommends forking. Own gomobile facade | MIT | ~8–12 MB | `register`/`enroll` → config JSON (device keys); SOCKS5/HTTP modes | ✅ own process | **Module** |
| WARP/MASQUE — Aether | Rust + quiche (CluvexStudio/Aether), CLI/Termux; Android apps embed it as `libaether.so` via JNI (Aethery etc., AGPL apps — take core, not their code, unless AGPL ok) | verify in repo before use | 7–10 MB static binary (sourced, OpenWrt) | CLI flags / TOML; auto endpoint scan; SOCKS5 :1819, HTTP :1820 | ✅ if JNI `.so`; ❌ if exec binary | **Module** (JNI route) — strong anti-DPI scanning, Iran-proven |
| Lantern | getlantern/lantern-client: `make android ANDROID_ARCH=arm64` → `liblantern-arm64.aar` (gomobile internalsdk) | GPL-3.0 | ~15–30 MB (est.) | No user config — Lantern backend/account; source dumps elide embedded URLs, needs `app.env` keys | ⚠️ technically, practically no | **External** — embedding without Lantern's backend credentials likely won't connect; link to Lantern app |
| Psiphon | Official: Maven-style repo `ca.psiphon:psiphontunnel` (raw GitHub) or build `ca.psiphon.aar` via `MobileLibrary/Android` Docker/`make.bash` | GPL-3.0 | ~10–20 MB (est.) | Embedded config JSON: `PropagationChannelId`, `SponsorId`, server list — **issued by Psiphon team** (sponsor@psiphon.ca) | ✅ own process, once sponsored | **External until sponsored** — code is embeddable, service access is not self-serve |
| Snowflake | Maven Central `com.netzarchitekten:IPtProxy` (lyrebird/obfs4 + snowflake + dnstt in one gomobile AAR); or exec `libsnowflake.so` PT subprocess like Tor Browser | BSD-3-Clause | lyrebird 15–19 MB/ABI (sourced); snowflake similar order | Bridge line: `snowflake 192.0.2.3:80 <fingerprint> url=… fronts=… ice=…` | ✅ own process (IPtProxy) / ❌ exec pattern bundle-only | **Module with Tor** (IPtProxy in Tor's process) |
| Firefox VPN / Arman core | armanlife/arman-vpn-client: Go `core/` + apps, **no library AAR**; fork core + own gomobile facade. Unofficial client for Mozilla's free Firefox-account VPN (Fastly HTTP/1.1–3 tunnels, uTLS Firefox fingerprint) | GPL-3.0 | ~8–15 MB (est.) | Mozilla account OAuth login; no share-link config; TCP ports limited (80/443/8080/8443) | ✅ own process | **Module, with caution** — unofficial, Mozilla ToS/account-risk; user's own account only, label clearly |
| thefeed client | sartoopjj/thefeed: Go client + Android app, no AAR/Maven. **Not a VPN** — DNS-TXT feed reader/messenger (Telegram channels/X, E2E messages, Telegram-over-DNS beta) | verify in repo (not confirmed in research) | ~8–15 MB (est.) | Config: domain + passphrase + `sk=` server key + resolver bank; public configs exist | ✅ own process/feature module | **Module as feature**, not engine — national-net backup screen, own UI |

## Per-engine CI notes & snippets

Common CI base already exists (JDK 17, Go stable, NDK 28.0.13004108,
Gradle 8.13). Pin every upstream ref (tag/SHA) and record SHA-256 of every
downloaded/built artifact; never `latest` in release builds. Snippets are
the engine-specific step only, to drop into a per-engine workflow that
publishes a module zip (`module.json` + `classes.dex` + `lib/arm64-v8a/*.so`)
as a GitHub Release asset.

### Xray (libXray)
Prefer the official release AAR over building (saves ~20 min CI); verify hash.
```yaml
- run: |
    gh release download "$LIBXRAY_TAG" -R XTLS/libXray -p 'libxray-android.zip'
    echo "$LIBXRAY_SHA256  libxray-android.zip" | sha256sum -c -
    unzip -o libxray-android.zip '*/libXray.aar' && mv */libXray.aar module/
# or from source: git clone XTLS/libXray && python3 build/main.py android
#   (LIBXRAY_ANDROID_API=26 to match minSdk; output build/output/libXray.aar)
```
API: JSON-in/JSON-out RPC (`LibXray.invoke(...)`: convertShareLinksToXrayJson,
runXrayFromJson, stopXray). API stability explicitly not guaranteed — pin tag.
Strip non-arm64 ABIs from the AAR before packaging the module.

### mihomo
```yaml
- run: |
    gh release download "$LIBMIHOMO_TAG" -R oviron/libmihomo-android -p '*.aar*'
    sha256sum -c libmihomo-android-*.aar.sha256   # + verify .asc/.sig
```
Builds with tags `with_gvisor,cmfa,no_tailscale,...`, NDK 28, Go 1.27 (their
CI). ~40 MB/ABI makes it a poor download on filtered links; only if demanded.

### AmneziaWG
No CI build needed — Maven. Check latest version on Maven Central at
integration time (1.4.0 POM seen; newer 2.x in use downstream) and whether
its package/classes clash with `com.wireguard.android:tunnel` (likely replace
the WG lib with this one — it is a fork of the same tunnel library).
```kotlin
implementation("com.zaneschepke:amneziawg-android:<pin>")
```
Config parser must accept AWG fields (`Jc…I5`) in `[Interface]`; plain WG
configs keep working. AWG protocol versions move fast (2.0 → 3.1) — track
upstream releases.

### OpenConnect
```yaml
- run: |
    git clone --recurse-submodules https://github.com/cernekee/ics-openconnect
    make -C ics-openconnect/external   # builds libopenconnect + deps (old toolchain; expect patching for NDK 28)
```
Realistically: fork ics-openconnect, modernize its `external/` build
(GnuTLS/OpenSSL, libxml2, lz4…) to NDK 28/CMake, extract a library module.
Budget real time; lowest priority. SOCKS mode via ocproxy (lwIP) exists if
we don't want it owning TUN.

### strongSwan
```yaml
- run: |
    git clone https://github.com/strongswan/strongswan && cd strongswan
    ./autogen.sh && ./configure && make dist   # or use release tarball
    ANDROID_NDK_ROOT=$ANDROID_HOME/ndk/28.0.13004108 OPENSSL_SRC=/tmp/openssl \
      src/frontends/android/openssl/build.sh    # static libcrypto per ABI (ABIS=arm64-v8a)
    cd src/frontends/android && ./gradlew assembleRelease  # ndk-build Android.mk
```
Extract `libandroidbridge` + CharonVpnService logic into our module; it owns
TUN for the session. GPL-2.0 — fine for our GPL-3.0 app, keep notices.

### Tor (C) + Snowflake (IPtProxy)
Both Maven — no native CI build. Pin versions; strip other ABIs if using AARs
directly in a module zip.
```kotlin
implementation("info.guardianproject:tor-android:<pin>")   // libtor.so + TorService, API 24+
implementation("com.netzarchitekten:IPtProxy:<pin>")       // snowflake+lyrebird+dnstt, one gomobile runtime
```
IPtProxy must be the only gomobile AAR in its process → Tor module process
hosts IPtProxy; C Tor (`libtor.so`, not Go) can share that process. torrc
points `ClientTransportPlugin snowflake exec …` equivalent via IPtProxy's
local SOCKS port. Note tor-android is migrating Guardian Project → Tor
Project GitLab; watch coordinates.

### Arti (later)
```yaml
- run: |
    rustup target add aarch64-linux-android && cargo install cargo-ndk
    cargo ndk -t arm64-v8a -o module/jniLibs build --release -p <our-arti-jni-crate>
```
Own thin JNI over `arti-client`; don't ship a young community wrapper
unaudited. Revisit when Arti bridge support matches C Tor.

### SSH
```kotlin
implementation("com.github.mwiede:jsch:<pin>")  // maintained JSch fork
```
Bundle in main APK (~1 MB). Implement SOCKS5 dynamic forwarding ourselves
(mwiede removed `setPortForwardingL`); `setServerAliveInterval(30000)`.
Host-key verification UI is mandatory — no silent `StrictHostKeyChecking=no`.

### NaiveProxy
Check our libbox CI build actually enables it (standard AAR API 23+ includes
`with_naive_outbound`; legacy API 21 AAR excludes it). In sing-box's
`build_libbox`, ensure the tag + cronet-go toolchain step is present; then
it's just a `naive` outbound in sing-box JSON. No separate module.

### OpenVPN3
Build official core ourselves rather than trusting a relabeled Maven fork:
```yaml
- run: |
    git clone https://codeberg.org/OpenVPN/openvpn3  # + deps: asio, mbedtls/openssl, lz4
    # javacli/build-android: swig -c++ -java -package net.openvpn.ovpn3 ovpncli.i
    # -> libovpncli.so (arm64) + ClientAPI_*.java; package as module
```
AGPL-3.0: ship source offer/notices; compatible with our GPL-3.0 distribution
(AGPL §13). `.ovpn` text in, TunBuilder callbacks out — we own VpnService.

### dnstt + VayDNS + MasterDNS/Storm/Cotten (one merged DNS module)
All Go, all small, all SOCKS-out: merge into **one** gomobile facade so the
DNS module has a single Go runtime. This is the national-net pack.
```yaml
- run: |
    go install golang.org/x/mobile/cmd/gomobile@<pin> && gomobile init
    gomobile bind -target=android/arm64 -androidapi 26 \
      -o dns-module.aar ./engines/dnsfacade   # imports dnstt, vaydns, masterdns client pkgs
```
Facade API: `start(configJson) -> socksPort`, `stop()`, log callback.
Config: accept `dnst://` URLs (net2share spec covers dnstt/VayDNS/
Slipstream/MasterDNS) + `masterdns://`/`stormdns://`/`cottendns://` links +
raw TOML/fields. Prefer CottenDNS engine for Master/Storm compat; verify
compat claims against a real server before promising it. Resolver scanning
(Scout-style) belongs in the facade or Kotlin — DNS modules are useless
without working resolvers on the user's line.

### Slipstream
```yaml
- run: |
    rustup target add aarch64-linux-android && cargo install cargo-ndk
    git clone https://github.com/Mygod/slipstream-rust && cd slipstream-rust
    git submodule update --init   # picoquic; needs cmake + OpenSSL for Android
    cargo ndk -t arm64-v8a build --release -p slipstream-client
    cp target/aarch64-linux-android/release/slipstream-client \
       android/app/src/main/jniLibs/arm64-v8a/libslipstream_client.so
```
Exec-subprocess pattern (proven by dnstt-xyz/SlipNet) → **bundled only**.
For a downloadable module, first refactor to a JNI cdylib. Config via argv:
`--tcp-listen-port --resolver --domain [--cert]`.

### WARP/MASQUE — usque
```yaml
- run: |
    git clone https://github.com/Diniboy1123/usque   # fork: api/ unstable
    gomobile bind -target=android/arm64 -androidapi 26 -o usque.aar ./mobilefacade
```
Facade wraps register/enroll + SOCKS5 mode; persist config JSON in
app-private storage (contains device keys — never log). Only linux/amd64 is
upstream-tested; Android arm64 binary is published but untested — we test.

### WARP/MASQUE — Aether
```yaml
- run: |
    git clone https://github.com/CluvexStudio/Aether
    git clone https://github.com/cloudflare/quiche   # sibling dir, per upstream build
    cargo ndk -t arm64-v8a build --release   # + our JNI shim crate -> libaether.so
```
Upstream is CLI-first (Termux on Android); JNI embedding is proven by
third-party Android apps but is our shim to write/maintain. Verify core
license in-repo before shipping. Endpoint scanning is the killer feature —
expose scan progress to UI via callback.

### Lantern / Psiphon (external for now)
Lantern: `make android ANDROID_ARCH=arm64` in getlantern/lantern-client
produces `liblantern-arm64.aar`, but backend endpoints/keys are elided from
public source — embedding likely yields a non-connecting core. Psiphon:
```yaml
# only after Psiphon issues PropagationChannelId/SponsorId + server list
- run: |
    git clone https://github.com/Psiphon-Labs/psiphon-tunnel-core
    cd psiphon-tunnel-core/MobileLibrary/Android
    docker build --platform=linux/amd64 -t psiandroid -f Dockerfile ..
    docker run --rm -v "$PWD:/out" psiandroid \
      /bin/bash -c 'cd /go/src/github.com/Psiphon-Labs/psiphon-tunnel-core/MobileLibrary/Android && ./make.bash'
    # -> ca.psiphon.aar ; or Maven: ca.psiphon:psiphontunnel:<pin> (raw-github repo)
```
Until then: catalog entries stay EXTERNAL with install links, honestly labeled.

### Firefox VPN / Arman core
```yaml
- run: |
    git clone https://github.com/armanlife/arman-vpn-client
    gomobile bind -target=android/arm64 -androidapi 26 -o arman.aar ./core/<facade-pkg>
```
Fork `core/`, add facade (login OAuth flow stays in Kotlin/WebView, token to
core). Label unofficial; user's own Mozilla account; expect breakage when
Mozilla changes endpoints. GPL-3.0.

### thefeed
```yaml
- run: |
    git clone https://github.com/sartoopjj/thefeed
    gomobile bind -target=android/arm64 -androidapi 26 -o thefeed.aar ./mobile
    # check upstream mobile/ package shape + LICENSE first
```
Feature module with its own screen (feed/messenger), not a TUN engine.
Resolver bank + scanner shared with DNS module if possible.

## Recommended order

1. **Bundle now (cheap, no clash):** SSH (JSch), AmneziaWG (Maven),
   NaiveProxy (verify libbox tag).
2. **Module infrastructure + first modules:** process-isolated module loader
   (verify hash/signature, DexClassLoader + System.load, SOCKS handoff),
   then Xray module (PattNG) and merged DNS module (dnstt+VayDNS+Cotten).
3. **WARP/MASQUE module:** Aether (JNI) or usque — pick one after a
   head-to-head on Joje's line; don't ship both initially.
4. **Tor+Snowflake module** (Maven AARs), **OpenVPN3 module** (own SWIG build).
5. **Feature module:** thefeed. **Arman module** if Joje accepts ToS risk.
6. **External/skip:** Lantern, Psiphon (until sponsored), mihomo (size),
   OpenConnect/strongSwan (low demand, high build cost), Arti (wait),
   Slipstream (bundle-exec only if DNS module proves insufficient).

## License ledger (for NOTICE.md when each lands)

GPL-3.0: sing-box (existing), mihomo, Lantern, Psiphon, Arman.
GPL-2.0(-or-later): strongSwan, ics-openconnect. AGPL-3.0: OpenVPN3.
LGPL-2.1: libopenconnect. MPL-2.0: Xray-core. MIT: libXray, Master/Storm/
Cotten, usque, Arti (dual MIT/Apache). Apache-2.0: AmneziaWG lib, Slipstream,
sshj. BSD-3: Tor, Snowflake/IPtProxy, NaiveProxy/Chromium. CC0: dnstt, VayDNS.
BSD-style: JSch. **Unverified — check before shipping:** Aether core,
thefeed, tim06 OpenVPN wrapper claims, community Arti wrappers.
Our app is GPL-3.0, which accommodates the copyleft engines above; keep
per-engine notices + source links in NOTICE.md and in the module manifest.

## Stage status (2027-01-01)

- **Stage 4 Tor+Snowflake: DONE** — downloadable `tor-arm64.zip` module
  (`modules/tor/`, `.github/workflows/module-tor.yml`, release
  `modules-v1`): tor-android 0.4.9.18.1 `libtor.so` run in-process via
  a JNI shim (`dlopen` + `tor_main`, downloaded `.so` cannot be
  exec'd) + IPtProxy 5.11.0 Snowflake/obfs4, both AARs pinned by
  SHA-256, arm64 only, GeoIP not shipped (size). Runs in `:engine_tor`,
  SOCKS 127.0.0.1:10813, returns only at bootstrap 100%; host kills
  the process on stop (`tor_main` is one-shot). Real bootstrap on
  Joje's A21s / Iran line still untested.
- **OpenVPN3: assessed, NOT shipped (no fake).** Community Maven
  `io.github.tim06:openvpn` 1.1.3 exists, but OpenVPN3's client API
  wants to own the `VpnService` TUN through TunBuilder callbacks
  (routes/DNS/TUN fd negotiation with the app), which conflicts with
  our SOCKS-module pattern where sing-box owns the TUN and engines
  expose local SOCKS5. A clean design would need OpenVPN3 as the TUN
  owner for that session (separate VpnService flow, bypassing
  sing-box) or a TUN-fd-passing bridge into sing-box — neither fits
  the current module contract, and the wrapper's license claim
  (Apache-2.0 over AGPL-3.0 core) still needs verification. The app
  keeps honest `.ovpn` profile validation only. Revisit as its own
  TUN-owning stage if Joje demands real OpenVPN.
- **Stage 5 national DNS: DONE** — downloadable `dns-arm64.zip`
  (`modules/dns/`, `.github/workflows/module-dns.yml`, release
  `modules-v1`): MasterDNS (pinned clone + injected facade, internal/
  packages) + VayDNS + dnstt-compat in one gomobile AAR, `:engine_dns`,
  SOCKS 127.0.0.1:10815, returns only after a real CONNECT through the
  tunnel. Slipstream bundled in APK as `libslipstream_client.so`
  exec (downloaded exec cannot run), SOCKS front 10817. All four need
  the user's own delegated domain + server UDP/53 — setup screen says
  so; no public server bundled. Real-server test on A21s pending.
- **Remaining engines:** Firefox/Arman + thefeed, mihomo /
  OpenConnect / strongSwan, Psiphon (needs sponsor ID) / Lantern
  (external), OpenVPN3 (TUN-owner redesign, above).

- **Remaining engines pass (2027-01-01):** mihomo module built
  (flint-proxy/libmihomo-android v1.19.36-flint.5 signed AAR, arm64
  ~16.5 MB zip, :engine_mihomo, SOCKS 10820, YAML contract enforced);
  OpenConnect 9.21 TUN-owner module (upstream android/Makefile + JNI
  standalone, cert pinning, experimental/untested, own server);
  strongSwan SKELETON module (native libs CI-built, Java frontend not
  wired — not connecting, labeled in UI); OpenVPN3 TUN-owner module
  (tim06 AAR pinned, AGPL-3.0 reading, host OpenVpnVpnService in base
  APK, sing-box bypassed, untested on real profile); Psiphon module
  sponsor-gated (no identifiers shipped; needs config issued by
  Psiphon team via sponsor@psiphon.ca); Lantern EXTERNAL only
  (backend credentials elided from public source — embedding would
  not connect). Device tests pending for all.
