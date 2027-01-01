# Xray module (downloadable)

Official [XTLS/libXray](https://github.com/XTLS/libXray) Android AAR,
pinned in `.github/workflows/module-xray.yml` (tag + SHA-256 verified in CI),
stripped to arm64-v8a and repackaged as `xray-arm64.zip`:

```
module.json
classes.dex                  wrapper + libXray AAR classes (d8)
lib/arm64-v8a/libgojni.so    Xray-core Go runtime (only arm64 kept)
```

Published to the `modules-v1` GitHub Release; the app downloads it on user
tap, verifies SHA-256, and loads it in a dedicated `:engine_xray` process
(libXray embeds its own Go runtime — never load it in the libbox process).
`DexClassLoader` librarySearchPath must include the extracted
`lib/arm64-v8a` directory so `go.Seq` can load `libgojni.so`.

Entry class `ir.joje.module.xray.XrayModule`:

- `int start(String configJson)` — full Xray JSON built by the app,
  including socks inbound `127.0.0.1:10808` and PattNG anti-DPI parameters
  (fm fragment/FinalMask, cs cipherSuites, fp fingerprint) in the outbound
  `streamSettings`. Returns the SOCKS port, or -1 (`lastError()`).
- `void stop()`
- `String version()` — Xray-core version
- `String convertShareLinks(String text)` — raw libXray response JSON
  (`data.outbounds` only; app adds inbounds/routing/PattNG params)
- `void setDialerController(Object)` — `libXray.DialerController`
  (VpnService.protect) from the module class loader, before `start()`

Upstream API (verified at the pinned tag): `libXray.LibXray.invoke(String)`
JSON RPC, `apiVersion: 3`, methods `runXray` (payload `{"xrayJson": ...}`;
the old `runXrayFromJson` no longer exists), `stopXray`, `xrayVersion`,
`convertShareLinksToXrayJson` (payload `{"text": ...}`). Response:
`{"success":bool,"data":{...},"error":""}`. Upstream does not guarantee API
stability — bump the pin deliberately and re-check `invoke_model.go`.

Licenses: libXray MIT, Xray-core MPL-2.0.
