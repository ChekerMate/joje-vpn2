# OpenVPN3 module (`openvpn-arm64.zip`) — TUN-owner redesign

Downloadable engine module for Joje VPN2, built by
`.github/workflows/module-openvpn.yml` and published to the `modules-v1`
GitHub Release. Researched/implemented 2027-01-01.

## Verdict: feasible and real, but NOT a SOCKS module

OpenVPN3's ClientAPI (`openvpn::ClientAPI::OpenVPNClient` +
`TunBuilderBase`, SWIG Java binding `net.openvpn.ovpn3.*`) negotiates
the TUN with the app: the core pushes address/routes/DNS/MTU through
TunBuilder callbacks and the app answers with a `VpnService.Builder`
TUN fd. There is no local SOCKS5 to point sing-box at. So for an
OpenVPN session the OpenVPN core **owns the TUN directly and sing-box
is bypassed**. Android allows one active `VpnService` at a time, so
starting OpenVPN replaces a sing-box/WireGuard session and vice versa;
the UI must say so instead of pretending engines stack.

A `VpnService` subclass also cannot come from a downloaded dex (the
system instantiates manifest services from the app class loader). The
split is therefore:

- **Base APK (host, parent integrates):** thin `OpenVpnVpnService :
  VpnService` implementing `ir.joje.vpn2.core.OpenVpnTunHost`
  (stub/source in `hoststub/` — copy it into the app). It accumulates
  Builder state from callbacks, `establish()`s, `protect()`s the
  transport socket, shows state/log, and loads the module dex with a
  `DexClassLoader` (parent = app class loader,
  librarySearchPath = extracted `lib/arm64-v8a`).
- **Downloaded module (this directory):** `OpenVpnModule` wrapper +
  tim06 classes + arm64 `libovpn3.so`. It adapts tim06's
  `IOpenVPNService` callbacks onto `OpenVpnTunHost` and drives
  `OpenVPNThreadv3` (subclassed to forward log/event). The host stub
  interface is compiled against but **excluded from the dex** (CI
  asserts this), so host and module share one class identity.

`ModuleLoader.start(String)` deliberately throws for this engine —
there is no SOCKS port to return (`socksPort: 0` in module.json).

## Upstream reality (checked 2027-01-01)

- Official OpenVPN3 is a C++20 class library; Android Java bindings are
  SWIG-generated (`client/ovpncli.i`), used by OpenVPN Connect. No
  official Maven AAR. Building it ourselves (CMake + mbedTLS/OpenSSL +
  asio + SWIG) is possible but a large CI surface to maintain.
- Community Maven `io.github.tim06:openvpn:1.1.3` (latest, 2024-09-27)
  is an ics-openvpn fork carrying exactly that SWIG binding +
  `libovpn3.so` for 4 ABIs (arm64: 7,195,280 bytes). Verified by
  downloading the AAR and inspecting classes:
  `OpenVPNThreadv3(IOpenVPNService, String config)`, `run()`,
  `stopVPN()`, TunBuilder overrides, `System.loadLibrary("ovpn3")` in
  its static init. Transitive `basevpnprotocols:1.1.0` +
  `vpnprotocolsnotification:1.1.0`. All three AARs are pinned by
  SHA-256 in the workflow.
- **License caution (real):** the tim06 POM claims Apache-2.0, but
  OpenVPN3 core is **AGPL-3.0-or-MPL-2.0** (OpenVPN Inc., with an
  OpenSSL linking permission under AGPL §7) and the ics-openvpn lineage
  is GPL-2.0. The Apache claim cannot cover the core. We ship under the
  stricter reading — AGPL-3.0 notices + corresponding-source offer in
  `module.json` and NOTICE — which fits this GPL-3.0 app. Never label
  it Apache-2.0 in UI/NOTICE.
- tim06's own `OpenVPNService` (manifest-declared in its AAR,
  `android:process=":openvpn"`, exported) is **not used**: as a
  downloaded dex it could not be a manifest service anyway, and its
  VpnConnection/notification machinery is dead weight here. Only
  `OpenVPNThreadv3` + `IOpenVPNService` + model/state classes matter.
- `pie_openvpn.*` assets (OpenVPN2 exec) are not shipped.

## Honest limits

- Credentials must be inline `<auth-user-pass>`: tim06 never calls
  `provide_creds()`. The wrapper inlines host-supplied username/password
  in memory only when the profile has no such block. External-PKI,
  SSO (`trigger_sso` → state `SSO_REQUIRED`) and dynamic-challenge
  profiles fail honestly, never fake-connect.
- OpenVPN3 rejects legacy data-channel ciphers (e.g. `AES-128-CBC` →
  "bad cipher for data channel use") and reconnect-loops; surface the
  log and let the user stop. Many free `.ovpn` files hit this.
- `libovpn3.so` 1.1.3 is 4 KB page-aligned only (PT_LOAD `0x1000`,
  checked from the AAR; CI reports it). 16 KB-page devices may refuse
  to load it. Galaxy A21s-class 4 KB devices are fine.
- `excludeRoute` needs API 33+ (`Builder.excludeRoute`); minSdk is 26,
  so the host must emulate or honestly log dropped exclusions on
  API 26–32 (see integration snippet).
- Untested on a real device/server until Joje tries a real `.ovpn`.
  CI proves: pinned hashes, wrapper compiles against the real AAR API,
  dex contains entry + `OpenVPNThreadv3` + SWIG classes and not the
  host stub, zip is exactly module.json + classes.dex + arm64 .so.

## API

```java
public String version();                    // "openvpn-1.0.0+tim06-1.1.3+openvpn3"
public int start(String arg) throws Exception; // always throws: TUN owner, no SOCKS
public void startTun(Object host, String ovpnText, String username, String password) throws Exception;
public boolean awaitConnected(long timeoutMs) throws InterruptedException;
public void stop();
public boolean isConnected();               // lastState == CONNECTED
public String lastState();                  // RESOLVE/WAIT/CONNECTING/GET_CONFIG/ASSIGN_IP/CONNECTED/...
public String lastError();
```

## Host integration (parent; FA snippets in the report)

1. Copy `hoststub/ir/joje/vpn2/core/OpenVpnTunHost.java` into the app.
2. Add `OpenVpnVpnService` (manifest: `BIND_VPN_SERVICE`, exported
   false, foreground service type `specialUse`/`vpn` on targetSdk 34
   plus `FOREGROUND_SERVICE_SPECIAL_USE` permission — check against
   the existing JojeVpnService handling) implementing the host
   interface with stored Builder state; `establish()` rebuilds a fresh
   Builder each call (reconnect may re-establish).
3. Load module like ModuleLoader does (hash-verify zip, unzip,
   read-only dex, DexClassLoader with lib dir), then reflectively
   `startTun(this, profileText, user, pass)`. Do not route through
   `ModuleCore`/`EngineService` SOCKS flow.
4. Stop sing-box/WireGuard before starting OpenVPN and vice versa;
   only `CONNECTED` state may show «وصل شد».
5. Catalog: OpenVPN CONFIG → REAL once the service lands; module
   catalog entry gets the CI size/SHA-256 after first publish.
