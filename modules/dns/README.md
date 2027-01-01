# National DNS module (`dns-arm64.zip`) — MasterDNS + VayDNS + dnstt

Downloadable engine module for Joje VPN2, built by
`.github/workflows/module-dns.yml` and published to the `modules-v1`
GitHub Release. See `ENGINES.md` for the module architecture rules.

## What it is

One gomobile AAR, one Go runtime, three DNS-tunnel clients, SOCKS5 on
`127.0.0.1:10815`, runs in `:engine_dns` only:

- **MasterDNS** — [masterking32/MasterDnsVPN](https://github.com/masterking32/MasterDnsVPN)
  (MIT), pinned commit `f6432df54cbc6f4c3a3ee30591f0ea663c67f7d4`.
  Its Go module is `masterdnsvpn-go` with `internal/` packages, so CI
  clones it pinned, copies our `facade/` into the clone as `joje/facade`,
  adds the VayDNS requirement, and binds from there. No upstream code
  lives in this repo. The facade writes `client_config.toml` +
  `client_resolvers.txt` (mode 0600, key inside) in the app-private
  work dir and runs the real client (MTU tests, resolver balancing,
  ARQ — all upstream).
- **VayDNS** — [net2share/vaydns](https://github.com/net2share/vaydns)
  client library (CC0-1.0), pinned commit
  `b157f5d70f64702fea983001133960f086958331`. Resolver over
  UDP/TCP/DoT/DoH. Our facade adds the local SOCKS5 server; each
  CONNECT opens a tunnel stream and speaks SOCKS5 to the proxy program
  behind the user's server (standard dnstt/VayDNS setup).
- **dnstt** — same VayDNS library with `DnsttCompat=true` (original
  dnstt wire format). Upstream deprecates compat in v0.5; the pin
  keeps it. Honest label in the app: «dnstt (سازگار)».

Slipstream is **not** in this module: it is a Rust executable, and a
downloaded executable cannot run on modern Android (W^X). It ships
bundled in the APK instead (`libslipstream_client.so`, see
`modules/slipstream/README.md`).

## Server required — honestly

Every engine here needs **your own server**: a domain whose NS record
delegates a subdomain to a host with a public IP listening on UDP/53,
running the matching server (MasterDnsVPN server / vaydns-server /
dnstt-server) with a SOCKS5 proxy behind it. No public/free server is
bundled, and the app says so on the setup screen. InstaBox/Botkeep
cannot host this (no public IP / proxy banned); a cheap VPS or the
KmerHosting free VPS (one forwarded port — DNS needs UDP/53 reachable,
check what the forwarded port allows) can.

`start()` returns 10815 **only** after a real SOCKS5 CONNECT through
the tunnel (default `1.1.1.1:443`, up to ~100 s — DNS tunnels are
slow, MasterDNS runs MTU tests first). Failure is an error with the
likely causes, never a fake "connected".

## API

```java
public int start(String configJson) throws Exception; // returns 10815
public void stop();
public String version();
```

Entry class `ir.joje.module.dns.DnsModule`. Config JSON:
`{"engine":"masterdns","workDir":"…","domains":["t.example.com"],
"key":"…","method":1,"resolvers":["8.8.8.8"]}` or
`{"engine":"vaydns"|"dnstt","domain":"t.example.com","pubkey":"<64 hex>",
"resolver":"8.8.8.8:53","resolverType":"udp"}`.

## Honest limits

- Own process only; host excludes its package from the TUN so resolver
  sockets stay outside (same as Xray/WARP/Tor modules).
- DNS tunnels are slow (KB/s–low hundreds KB/s) and resolver-dependent;
  on national-net only resolvers that still answer matter — the setup
  screen takes a resolver list for MasterDNS.
- Untested on Joje's A21s / a real delegated domain until he sets a
  server up; CI proves build, packaging, dex contents, asset hash.
