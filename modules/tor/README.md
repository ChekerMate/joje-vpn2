# Tor + Snowflake module (`tor-arm64.zip`)

Downloadable engine module for Joje VPN2, built by
`.github/workflows/module-tor.yml` and published to the `modules-v1`
GitHub Release. See `ENGINES.md` for the module architecture rules.

## What it is

- **Tor** from Maven Central `info.guardianproject:tor-android:0.4.9.18.1`
  (BSD-3-Clause), arm64 `libtor.so` only. A downloaded `.so` cannot be
  exec'd (W^X), so Tor runs **in-process**: our tiny JNI shim
  (`jni/jojetor.c` → `libjojetor.so`, compiled in CI with NDK 28)
  `dlopen()`s `libtor.so` by absolute path and calls its exported
  `tor_main(argc, argv)` on a dedicated thread.
- **Snowflake / obfs4** from Maven Central
  `com.netzarchitekten:IPtProxy:5.11.0` (MIT; lyrebird + snowflake),
  arm64 `libgojni.so` + its Java classes. `Controller.start(name, "")`
  starts a transport (second arg is an optional outgoing proxy URL,
  which Snowflake rejects); `port(name)` gives the local SOCKS5 port
  Tor's `ClientTransportPlugin <name> socks5 127.0.0.1:<port>` points
  at; `stop(name)` stops it.
- Both AARs are pinned by version **and SHA-256** in the workflow.
  Non-arm64 ABIs are stripped. **GeoIP databases are not shipped**
  (~27 MB raw for geoip+geoip6): Tor bootstraps and routes fine
  without them; only country statistics / exit-country selection are
  unavailable.
- Default Snowflake bridges are the Tor Browser built-ins
  (tor-browser-build `pt_config.json`, updated 2025-10-06); broker,
  fronts and ICE servers travel in the bridge line and Tor passes them
  to IPtProxy as PT SOCKS args.

## API

```java
public int start(String arg) throws Exception; // returns 10813
public void stop();
public String version();
```

Entry class `ir.joje.module.tor.TorModule`, loaded by DexClassLoader in
`:engine_tor` after SHA-256 verification against the pin in
`Modules.kt`. `arg` is the Tor working directory
(`File(filesDir, "tor")`), optionally `|snowflake` (default),
`|direct` (no bridges), or `|obfs4:<bridge line>`.

`start()` writes `torrc` (SOCKS 127.0.0.1:10813, control
127.0.0.1:10814 + cookie auth, `UseBridges` + transport plugin when a
bridge mode is selected), starts IPtProxy first, then Tor, and returns
10813 **only** when the control port reports bootstrap
`PROGRESS=100` and the SOCKS port accepts. On timeout (~110 s) it
throws with the last bootstrap percentage — never a fake success. Tor
keeps retrying in the background, so a later `start()` re-waits on the
same instance.

## Honest limits

- **Own process only** (IPtProxy's Go runtime; never with libbox).
  `tor_main()` cannot run twice in one process: the host kills the
  `:engine_tor` process on stop (`EngineService` does
  `SIGNAL SHUTDOWN` via the module, then `killProcess`).
- Tor is slow and Snowflake depends on volunteer proxies + WebRTC
  reachability on the user's line; bootstrap on Joje's A21s / Iran
  line is untested until he tries it. CI proves build, packaging,
  `tor_main` export, dex contents, and the published asset hash.
- The host must keep this process's sockets out of its own TUN —
  sing-box `auto_route` + `auto_detect_interface` in the main process
  is the host's side, same as Xray/WARP/AmneziaWG.
