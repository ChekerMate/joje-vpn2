# Lantern — EXTERNAL only (no module, deliberately)

Researched 2027-01-01. There is no `lantern-arm64.zip`, no workflow,
and no wrapper in this directory, because building one from public
source would produce a core that cannot connect — shipping it as a
downloadable engine would be a fake.

## Upstream reality

- `getlantern/lantern-client` (GPL-3.0, Flutter app + Go
  `internalsdk`) builds a gomobile AAR: `make android
  ANDROID_ARCH=arm64` → `liblantern-arm64.aar`. The code path exists.
- But a working Lantern needs Lantern's backend: account/proxy
  infrastructure, embedded endpoints and keys. The repo README setup
  requires an `app.env` file taken from Lantern's own 1Password
  (Frontend vault) in the repo root, plus their keystore/gradle
  properties for release builds. Those are not public and there is no
  self-serve embedding program or sponsor-style issuance we could find.
- The source-dump section says it plainly: *"All embedded URL literals
  in the getlantern.org Go code are elided to make it harder for clones
  to build a working version of Lantern."* A clone-built core is
  designed not to reach the real backend.
- Staging is not a workaround: the README warns building the
  internalsdk with `STAGING=true` "is not gonna work" (staging
  `fallback-*` proxies dead).
- Extracting endpoints/keys from the official APK would be the same
  impersonation problem as Psiphon sponsor IDs, plus fragile. Not done.

So embedding is partnership-gated in practice: it would require the
Lantern team to supply backend credentials (`app.env` equivalents) and
permission. That is Joje's call to pursue with Lantern directly; there
is no config file a user can supply that activates a module, unlike
Psiphon. Do not add a catalog module entry with a size and no hash —
it implies a download that cannot work.

## Honest handling: EXTERNAL

Catalog entry stays `EXTERNAL` with install links and clear labeling
that Lantern is a separate app (its own VpnService; cannot run inside
Joje VPN2, and Android allows one VPN at a time):

- Package: `org.getlantern.lantern`
- Google Play: https://play.google.com/store/apps/details?id=org.getlantern.lantern
- Official site / direct APK: https://lantern.io
- GitHub releases: https://github.com/getlantern/lantern/releases

Caution to surface in UI/report (Dec 2026): Lantern disclosed via its
public repos that its Android release signing key and other secrets
were exposed in a December 2026 breach; Play uploads moved to a new
upload key while direct-download APKs kept the exposed release key
(installed copies reject differently-signed updates). Prefer Google
Play where reachable, verify downloads come from lantern.io/GitHub
only, and never install a Lantern APK someone sends in chat. Re-check
Lantern's own announcements before repeating this in the app.

Suggested catalog text (FA):

> Lantern — اپ جدا؛ داخل جوجه VPN اجرا نمی‌شود (کلیدهای بک‌اندش عمومی
> نیست). از گوگل‌پلی یا lantern.io نصبش کن؛ APK ارسالی از چت را نصب نکن.

## If Lantern ever partners

Then it becomes a gomobile module like the others: own process
(`:engine_lantern`, Go runtime), internalsdk SOCKS/HTTP proxy out,
sing-box TUN in front, credentials supplied by Lantern and treated as
secrets (never in the public module zip). Until that day: external.
