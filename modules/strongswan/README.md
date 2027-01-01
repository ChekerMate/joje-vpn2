# strongSwan IKEv2 module (`strongswan-arm64.zip`) — SKELETON, not connecting

Downloadable module for Joje VPN2, built by
`.github/workflows/module-strongswan.yml` and published to the
`modules-v1` GitHub Release. **It does not connect.** The catalog
entry must say so in Persian until the Java frontend is wired (see
"What's missing"); `start()`/`startVpn()` throw an explicit error,
never a fake success.

## What CI builds (real upstream native libs)

- **strongSwan tag `android-2.7.0`** (commit
  `228782df3a1f6bace4fb3f1fa691fa88cec404ab`; strongSwan 6.2.0 tree,
  app versionName 2.7.0), **GPL-2.0-or-later** (with the OpenSSL
  linking exception in its `LICENSE`). No AAR / embeddable library
  exists; the official route is the in-tree Android frontend
  `src/frontends/android`.
- CI follows upstream's `README.ndk` exactly: clone pinned commit →
  `./autogen.sh && ./configure && make && make distclean` (generates
  `Android.common.mk` etc.) → `openssl/build.sh` with `NO_DOCKER=1`,
  `ABIS=arm64-v8a` against **OpenSSL 3.5.10** (SHA-256 pinned in the
  workflow; Apache-2.0) for static `libcrypto` → `ndk-build`
  (NDK 27.3.13750724, upstream's `ndkVersion`) over
  `app/src/main/jni/Android.mk`.
- Shipped `.so`s: `libstrongswan.so`, `libcharon.so`, `libipsec.so`,
  `libandroidbridge.so` (+ BYOD `libtnccs/libtncif/libimcv/libtpmtss`
  when produced), arm64-v8a only, plus our skeleton dex. CI verifies
  the `CharonVpnService.initializeCharon` JNI symbol, `DT_NEEDED`,
  dex contents and the published asset hash. **No upstream code is
  copied into this repo.**

## What's missing (why it cannot connect yet)

The native bridge is JNI-bound to the upstream app's own Java
frontend: `org.strongswan.android.logic.CharonVpnService`
(1,421 lines) and its `BuilderAdapter`. `JNI_OnLoad` in
`libandroidbridge` `FindClass`es those exact classes;
`initializeCharon(BuilderAdapter, logfile, appdir, byod, ipv6)` and
`initiate(config)` are native methods of that class, fed by the
app's `VpnProfile`/certificate-store machinery (97 Java files,
AndroidX, profile DB, trusted-cert management). The skeleton
wrapper therefore deliberately does **not** `loadLibrary` anything.

A real module needs one of:

1. Vendor/adapt the upstream Java frontend (GPL-2.0-or-later,
   compatible with this GPL-3.0 app) behind a host `VpnService`
   subclass in `:engine_strongswan`, host UI supplying profile
   fields (server, EAP username/password or client certificate, CA
   certificate; the server identity must be in the cert SAN), or
2. Write a minimal `CharonVpnService` + `BuilderAdapter` with the
   exact package/class/method signatures the JNI layer expects,
   plus the config-string generation `initiate()` consumes.

## TUN ownership

Either way strongSwan is an L3 IKEv2/IPsec client (userspace
`libipsec` + TUN fd via `BuilderAdapter.establish()`): it **owns
the TUN**, has no SOCKS mode, and cannot run behind sing-box's TUN
(Android: one active VPN). Same integration shape as OpenConnect:
host-declared `VpnService` subclass in its own process, sing-box
TUN off for the session, `protect()` for charon's own sockets
(handled inside the upstream frontend).

Until that work lands, the honest user-facing route for IKEv2 is
the official strongSwan app (F-Droid/Play) or Android's built-in
IKEv2 where available. This module exists so the native build is
proven in CI and ready to wire, not as a working engine.
