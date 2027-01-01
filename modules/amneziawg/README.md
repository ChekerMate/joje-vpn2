# AmneziaWG module (`amneziawg-arm64.zip`)

Downloadable engine module for Joje VPN2, built by
`.github/workflows/module-amneziawg.yml` and published to the
`modules-v1` GitHub Release. See `ENGINES.md` for the module
architecture rules. Stage 3 chose the downloadable-module route over
bundling `com.zaneschepke:amneziawg-android`: the module keeps the base
APK lean, runs in its own process (`:engine_amneziawg`) exposing local
SOCKS5 to the sing-box TUN like Xray/WARP, and tracks upstream
amneziawg-go directly.

## What it is

- Go facade (`facade/`) over
  [amnezia-vpn/amneziawg-go](https://github.com/amnezia-vpn/amneziawg-go)
  (MIT), pinned in `go.mod` to tag `v3.1.20261221`.
- `start(confText)` parses a full AmneziaWG `.conf`, preserving every
  obfuscation field the pinned upstream UAPI accepts — `Jc/Jmin/Jmax`,
  `S1–S4`, `H1–H4`, `I1–I5`, plus 3.x fields
  (`HeaderProtectionKey`, `ContentPaddingAddition`, timing knobs,
  `RandomTrailers`, `DisableCookies`) — translates it to the WireGuard
  UAPI protocol, runs the device over a gVisor netstack TUN, **verifies
  a real handshake** (`last_handshake_time_sec`, triggered by a DNS
  query through the tunnel), and only then serves SOCKS5 (TCP CONNECT +
  UDP ASSOCIATE, DNS resolved inside the tunnel) on `127.0.0.1:10812`.
  No handshake in 15 s = error, never a fake "connected".
- Endpoint hostnames are resolved (IPv4 preferred) before `IpcSet`,
  since amneziawg-go's endpoint parser accepts IP literals only.
- `gomobile bind -target=android/arm64 -androidapi 26` (NDK 28) → AAR;
  the workflow dexes the gomobile classes plus the Java wrapper with d8
  and packages `module.json` + `classes.dex` +
  `lib/arm64-v8a/libgojni.so`. CI also runs the facade unit tests
  (`.conf` → UAPI obfuscation preservation) on the host.

## API

```java
public int start(String confText) throws Exception; // returns 10812
public void stop();
public String version();
```

Entry class `ir.joje.module.amneziawg.AmneziaWgModule`, loaded by
DexClassLoader in `:engine_amneziawg` after SHA-256 verification
against the pin in `Modules.kt`.

## Honest limits

- **Own process only** (own Go runtime; never with libbox). The host
  must keep this process's UDP socket out of its own TUN — the
  sing-box TUN `auto_route` + `auto_detect_interface` in the main
  process is the host's side of that bargain, same as Xray/WARP.
- wg-quick-only fields (`Table`, `PostUp`, …) are ignored; `Address`,
  `DNS`, `MTU` are applied locally (netstack addressing/resolver).
- Untested against a real AmneziaWG server / on Joje's A21s until he
  tries it with his own server config; CI proves build, packaging,
  unit-tested config translation, and the published asset hash.
