# OpenConnect module (`openconnect-arm64.zip`) — TUN-owner, experimental

Downloadable engine module for Joje VPN2, built by
`.github/workflows/module-openconnect.yml` and published to the
`modules-v1` GitHub Release. See `ENGINES.md` for the module rules.

## What it is

- **libopenconnect 9.21** (2026-06-16, LGPL-2.1-or-later; some
  BSD-3-Clause parts), the maintained upstream library for Cisco
  AnyConnect / Palo Alto GlobalProtect / Pulse / Fortinet / F5 /
  Array SSL VPNs. No AAR exists; the embedding route is upstream's
  own: `android/Makefile` cross-builds static deps (GnuTLS 3.7.11,
  Nettle 3.10, GMP 6.3.0, libxml2 2.14.5, stoken 0.93, lz4 1.10.0 —
  versions **and SHA-256 pins are upstream's**, verified by its
  `fetch.sh`) and libopenconnect with `--enable-jni-standalone`, so
  the JNI stubs are inside `libopenconnect.so`. CI dexes upstream's
  single-file Java binding
  (`org.infradead.libopenconnect.LibOpenConnect`) from the pinned
  tarball together with our wrapper. **No upstream code is copied
  into this repo.**
- `cernekee/ics-openconnect` (GPL-2.0) is the historical Android app;
  last pushed 2021-11-05, effectively unmaintained. It is only the
  architectural reference for the `VpnService` callbacks — none of
  its code is used, and its old bundled OpenConnect is not shipped.
- `ca-bundle.pem` (Mozilla roots via curl.se, SHA-256 pinned in CI)
  ships in the zip: Android has no GnuTLS system trust store, so the
  host passes its extracted path as `caFile`.

## TUN ownership — this module breaks the SOCKS contract, on purpose

OpenConnect is L3: libopenconnect decrypts raw IP packets and needs
a TUN fd (`openconnect_setup_tun_fd` + `onSetupTun` /
`onProtectSocket` callbacks). It has no SOCKS mode; `ocproxy`
(cernekee, lwIP userspace stack, `--script-tun`) could provide one
but is a separate unmaintained C program that cannot be `exec`'d
from a downloaded module (W^X) and would need its own JNI port —
not shipped, not faked.

So `start(String)` **throws** (Persian, explicit) and the real entry
point is:

```java
public String startVpn(VpnService svc, String argJson) throws Exception;
public void stop();            // cancel from any thread
public String version();       // libopenconnect version + module
public String state();         // idle|connecting|auth|tun-up|disconnected|error
public boolean isTunUp();
public String lastError();
public String log();
```

Entry class `ir.joje.module.openconnect.OpenConnectModule`, loaded
by DexClassLoader in `:engine_openconnect` after SHA-256
verification against the pin in `Modules.kt`. The host must declare
its own `VpnService` subclass in that process (a downloaded dex
cannot declare manifest services), pass it to `startVpn` on a
dedicated thread, and poll `isTunUp()`/`state()`. **sing-box must
not own a TUN at the same time** — Android allows one active VPN;
this engine replaces it for the session.

`argJson`: `server`, `protocol`
(`anyconnect|gp|pulse|nc|fortinet|f5|array`), `username`,
`password`, optional `group`, `otp`, `caFile`, `serverCertPin`,
`clientCert`/`clientKey`/`keyPassword`, `reportedOS`.

## Honest limits

- **Untested on a real gateway and on Joje's A21s.** There is no
  free public OpenConnect server; this is for a server/account the
  user already has. CI proves: pinned tarball + CA bundle hashes,
  arm64 build via upstream's Android Makefile, JNI symbols in
  `libopenconnect.so`, dex contents, published asset hash. It does
  not prove a connection.
- Auth is headless form-filling (username/password/group/OTP,
  client cert). **SAML/SSO web login is not supported** (the Java
  binding has no WebView callback) and fails explicitly. CSD/host-
  scan (trojan scripts) is not run.
- Certificate policy: GnuTLS validates against `caFile`;
  `onValidatePeerCert` (called only after validation failure, and
  accept-all by default upstream) is overridden to **reject unless
  `serverCertPin` matches**. The rejected cert hash is reported in
  `lastError()` so the user can pin it deliberately.
- Split-include routes are honoured; split-exclude needs API 33+
  (`Builder.excludeRoute`) and is logged+ignored below that. A
  family the server assigns no address for is blackholed with a
  dummy address+default route so it cannot leak outside the TUN
  (`blockUnassignedFamily:false` opts out).
- DTLS failure falls back to CSTP/TCP. Reconnect re-runs
  `onSetupTun` and re-establishes the TUN.
- Own process (`:engine_openconnect`) still recommended: native
  crash isolation and clean stop, even though there is no Go
  runtime clash with libbox.
