# Slipstream (bundled executable `libslipstream_client.so`)

DNS-tunnel engine for Joje VPN2 (stage 5), built in CI by the
"Build slipstream-client arm64" step in `.github/workflows/build.yml`.
Unlike Xray/WARP/AmneziaWG/Tor this is **not a downloadable module**:
it is bundled in the APK. See `ENGINES.md` for the architecture rules.

## What it is

- **Slipstream** — QUIC packets carried inside DNS queries/responses
  (Mygod/slipstream-rust, Apache-2.0; picoquic fork submodule +
  picotls, static vendored OpenSSL). Pinned commit
  `7de506b222c83ae97a19a618e33fe26899af1bd5`.
- ⚠️ **Upstream is deprecated.** That pinned commit is literally
  "Add deprecation notice to README" (2026-08-27, pointing at
  upstream discussion #111). Expect no fixes; we pin and carry it
  as-is, and should drop it if it stops building or a maintained
  DNS engine covers the same ground.
- Built for `aarch64-linux-android` (API 26, NDK 28) with
  `cargo-ndk`, features `openssl-vendored,picoquic-minimal-build`,
  and installed as
  `android/app/src/main/jniLibs/arm64-v8a/libslipstream_client.so`.
  It is a PIE **executable** with a `.so` name, not a JNI library:
  nothing `dlopen`s it and it exports no JNI symbols.
- Why bundled: a downloaded executable cannot be `exec`'d from
  app-writable storage on modern Android (W^X / SELinux,
  targetSdk 29+), so the downloadable-module route used by the
  other engines is impossible for an exec-pattern engine. Bundled
  in `jniLibs`, Android extracts it to `nativeLibraryDir`
  (`useLegacyPackaging = true` in `android/app/build.gradle.kts`),
  which is executable. Cost: every APK carries it (size measured
  in CI; estimate was ~5–10 MB) whether or not the user ever
  opens Slipstream.
- CI verifies the artifact before packaging: `file` reports an
  aarch64 PIE, size is between 1 MB and 40 MB, `llvm-readelf`
  shows `Machine: AArch64`, and there is **no** dynamic
  `libssl`/`libcrypto` dependency (OpenSSL is static; Android
  exposes no linkable OpenSSL to apps). The APK step also checks
  `lib/arm64-v8a/libslipstream_client.so` is inside the APK.

## How the host runs it (contract for the app side)

```kotlin
val exe = File(applicationInfo.nativeLibraryDir, "libslipstream_client.so")
val proc = ProcessBuilder(
    exe.absolutePath,
    "--tcp-listen-host", "127.0.0.1",
    "--tcp-listen-port", "<port>",
    "--resolver", "<resolver IP>:53",   // repeatable
    "--domain", "<tunnel domain>",
    // "--cert", "<filesDir>/slipstream-cert.pem",  // optional pin
).redirectErrorStream(true).start()
```

- Always pass `--tcp-listen-host 127.0.0.1` explicitly. The
  upstream default is `::` (all interfaces) — never expose this
  port to the LAN.
- Required: `--domain` plus at least one `--resolver IP:53`
  (or `--authoritative IP:53`, see warnings). Resolver addresses
  are IP literals (IPv6 bracketed), not hostnames.
- Optional: `--cert <path>` — PEM file with the server's exact
  leaf certificate for strict pinning (CA bundles unsupported).
  Without it the client does **no** server authentication and
  logs a MITM warning; the UI should say so, not hide it.
  `--keep-alive-interval <ms>` (default 400),
  `--congestion-control bbr|dcubic`.
- Readiness = process alive **and** the TCP listen port accepts.
  That only proves the local listener is up, not that DNS
  queries reach the server; a real end-to-end check (a request
  through the tunnel) is the only honest "connected".
- Stop = destroy the process. There is no control channel.
  Drain stdout/stderr into the diagnostics log; upstream logs
  via `tracing` (env-filter), useful when a resolver blackholes.
- The local TCP port is a **raw TCP forward** to the server's
  single `--target-address`, not a SOCKS5 server by itself.
  For VPN use the server's target must be a SOCKS5 server, in
  which case the local port effectively speaks SOCKS5 end-to-end
  and sing-box can use it as a SOCKS outbound. Pointing it at
  anything else forwards raw TCP to that one destination only.

## Server required — no free/public endpoint

Slipstream is useless without a server the user (or someone they
trust) operates. Nothing is bundled or provided by the app:

- A host running `slipstream-server` reachable on public UDP/53
  (directly, or via recursive resolvers that forward to it).
- A domain delegated to it (NS records for e.g.
  `s.example.com` pointing at the server), matching `--domain`.
- A reachable recursive resolver IP for `--resolver` that will
  actually forward queries for that domain (many ISP resolvers
  rate-limit, truncate, or block tunnel-shaped DNS).
- A SOCKS5 server as the server's `--target-address` for VPN use.
- The server cert PEM if the user wants `--cert` pinning.

The UI must collect domain + resolver (and optional cert) from
the user and label the engine "needs your own server" — never
present it as a one-tap free VPN.

## Honest limits

- **Deprecated upstream** (above); pinned, unmaintained.
- **Not yet proven**: upstream CI has no Android job. The Android
  support in `scripts/build_picoquic.sh` (NDK CMake toolchain,
  `ANDROID_ABI`/`ANDROID_PLATFORM`, picotls fusion off) and
  `crates/slipstream-ffi/build/` (`RUST_ANDROID_GRADLE_CC/AR`,
  clang builtins, vendored-OpenSSL plumbing into picoquic's
  CMake) shows it is an intended target, but our CI step is the
  first real build test, and running on Joje's A21s / Iran line
  is untested until he tries it. Do not claim it works before
  both pass.
- DNS tunnels are slow and fragile: throughput is bounded by
  resolver QPS/rate limits, response-size limits and loss;
  expect high latency. `--authoritative` mode polls aggressively
  (higher CPU, detectability, and it can overload the resolver/
  server) — only for paths the user controls, never a default.
- No `--cert` = no server authentication (MITM possible by
  anyone who can answer the DNS queries).
- Bundled size is paid by every install (see above); if the
  engine proves unused, removing it shrinks the APK for everyone.
- The host must keep this process's UDP/53 traffic out of its
  own TUN (same sing-box `auto_route`/`auto_detect_interface`
  responsibility as the other engines), or queries loop into
  the tunnel they are trying to create.
