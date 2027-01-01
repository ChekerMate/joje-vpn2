# Psiphon module (`psiphon-arm64.zip`) — sponsor-gated

Downloadable engine module for Joje VPN2, built by
`.github/workflows/module-psiphon.yml` and published to the
`modules-v1` GitHub Release. Researched/implemented 2027-01-01.

## Verdict: code embeddable, network access sponsor-issued only

The embedding route is official and real: `Psiphon-Labs/psiphon-tunnel-core`
`MobileLibrary/Android` (gomobile `ca.psiphon.aar`) or its Maven-style
binary distribution `ca.psiphon:psiphontunnel` from
`raw.githubusercontent.com/Psiphon-Labs/psiphon-tunnel-core-Android-library`.
Latest checked 2027-01-01: **2.0.44** (metadata updated 2026-12-03),
AAR SHA-256 pinned in the workflow. Verified by downloading the AAR:
`ca.psiphon.PsiphonTunnel.newPsiphonTunnel(HostService)`,
`setVpnMode(boolean)`, `startTunneling(String)`, `stop()`, callbacks
`onConnected` / `onListeningSocksProxyPort(int)` / `onConnecting` /
`onExiting`; only `getContext()` and `getPsiphonConfig()` are abstract
in `HostService`. arm64 `libgojni.so` is 31,524,144 bytes (16 KB
page-aligned), so the module zip will be large (~15 MB class) — another
reason it is downloadable, not bundled. License GPL-3.0, fits this app.

**The blocker is not code, it is issuance.** Tunnel-core config
requires `PropagationChannelId` and `SponsorId`, both documented as
"required… supplied by and depends on the Psiphon Network, typically
embedded in the client binary". Each integrator gets its own config
from the Psiphon team — **sponsor@psiphon.ca** — including the
server-entry distribution parameters (remote server list URL +
signature public key and/or embedded/obfuscated server entries).
There is no self-serve signup and no public config to copy.

Therefore this module:

- ships **no** PropagationChannelId, SponsorId, or server entries;
- activates only with a sponsor config JSON file the user/host
  supplies (imported into app-private storage), passed as
  `start("<path>|10816|110")`;
- refuses missing fields and placeholder/sample values, and refuses a
  config with no server-entry source;
- never logs identifiers; sponsor fields pass through untouched, only
  `LocalSocksProxyPort`, `DataRootDirectory`, `TunnelWholeDevice` are
  set locally;
- returns the SOCKS port only after `onConnected` +
  `onListeningSocksProxyPort` + a real TCP connect to the listener.

Extracting another app's sponsor/channel IDs or server entries is
impersonation of that sponsor's channel and is explicitly not done.
Sample/placeholder IDs from tunnel-core examples are not a channel
issued to this app and must not be shipped as if they were.

## Runtime shape

Fits the SOCKS-module pattern: own process `:engine_psiphon` (gomobile
Go runtime — never with libbox), local SOCKS5 `127.0.0.1:10816`,
sing-box owns the TUN. Two host obligations:

1. Call `setContext(Context)` reflectively before `start()` —
   `PsiphonTunnel` needs a Context (network monitoring, DNS) and the
   generic `start(String)` contract cannot supply one.
2. Keep `:engine_psiphon` egress out of the sing-box TUN, same as
   Tor/Xray. `bindToDevice(fd)` can only `protect()` from a
   `VpnService`, which this process is not; the wrapper protects if
   the context ever is one, otherwise this is the host's routing side.

Manifest permissions in the upstream AAR (`ACCESS_NETWORK_STATE`,
`CHANGE_NETWORK_STATE`, `ACCESS_WIFI_STATE`) do not merge from a
downloaded module; the host must declare what it wants the core to
use. `ACCESS_NETWORK_STATE` at minimum.

## What Joje must supply

An email to **sponsor@psiphon.ca** asking to embed Psiphon in Joje
VPN2 (GPL-3.0, sideload/GitHub distribution, Persian anti-censorship
audience), and whatever they issue back: the config JSON
(PropagationChannelId, SponsorId, server-list parameters). Until then
the honest catalog state is **EXTERNAL** — link to the official
Psiphon app — and the downloadable module must not be presented as
ready to connect. If/when a config is issued, treat it as a credential:
app-private storage, never committed to the repo, never in the module
zip (which is public on GitHub Releases).

## API

```java
public String version();              // "psiphon-1.0.0+tunnel-core-2.0.44"
public void setContext(Context ctx);  // host calls first, reflectively
public int start(String arg) throws Exception; // sponsorConfigPath[|port[|timeoutSec]] -> 10816
public void stop();
public String lastError();
public String lastNotice();
public int socksPort();
```

Untested against the real Psiphon network — impossible without a
sponsor config. CI proves pinned hash, wrapper compiles against the
real 2.0.44 API, dex contents, arm64-only zip.
