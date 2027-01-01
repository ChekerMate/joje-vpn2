package ir.joje.module.psiphon;

import android.content.Context;
import android.net.VpnService;

import ca.psiphon.PsiphonTunnel;

import org.json.JSONObject;

import java.io.File;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Joje VPN2 downloadable Psiphon module entry point (psiphon-arm64.zip).
 *
 * SPONSOR-GATED, by upstream design. The code is embeddable
 * (Psiphon-Labs/psiphon-tunnel-core MobileLibrary, official Maven-style
 * distribution ca.psiphon:psiphontunnel, GPL-3.0, pinned + SHA-256 in
 * .github/workflows/module-psiphon.yml), but access to the Psiphon
 * network is not self-serve: PropagationChannelId and SponsorId are
 * required config values "supplied by and depends on the Psiphon
 * Network" (tunnel-core Config docs), issued per integrator by the
 * Psiphon team (sponsor@psiphon.ca) together with the server-entry
 * distribution parameters (remote server list URL + signature key and/or
 * embedded server entries).
 *
 * This module therefore ships NO config and NO identifiers. It activates
 * only when the user/host supplies a sponsor config JSON file that was
 * issued to them, and it refuses placeholder/sample values. Extracting
 * another app's PropagationChannelId/SponsorId (or server entries) is
 * not done here and must not be added: that impersonates another
 * sponsor's channel. Without a sponsor config the honest UI state is
 * EXTERNAL (install the official Psiphon app), not a fake connect.
 *
 * Runtime shape fits the SOCKS-module pattern: PsiphonTunnel runs in
 * its own process (:engine_psiphon — gomobile Go runtime, never with
 * libbox), exposes local SOCKS5, and sing-box owns the TUN pointing its
 * outbound at that port. start() returns the port only after
 * onConnected + onListeningSocksProxyPort and a real TCP connect to the
 * SOCKS listener; otherwise it throws with the last notice.
 *
 * The host must call setContext(Context) reflectively before start()
 * (PsiphonTunnel needs a Context for network monitoring/DNS); the
 * generic ModuleLoader contract start(String) alone cannot supply one.
 */
public final class PsiphonModule {

    public static final String VERSION = "psiphon-1.0.0+tunnel-core-2.0.44";
    public static final int DEFAULT_SOCKS_PORT = 10816;
    private static final long DEFAULT_TIMEOUT_MS = 110_000;

    private volatile Context context;
    private volatile PsiphonTunnel tunnel;
    private volatile String lastNotice = "";
    private volatile String lastError = "";
    private volatile int socksPort = -1;
    private volatile CountDownLatch connectedLatch;
    private volatile CountDownLatch listeningLatch;

    public PsiphonModule() {
    }

    public String version() {
        return VERSION;
    }

    /** Host integration: EngineService/ModuleLoader calls this first. */
    public void setContext(Context ctx) {
        this.context = ctx == null ? null : ctx.getApplicationContext();
    }

    /**
     * @param arg sponsor config JSON file path (app-private storage,
     *            imported by the user from what Psiphon issued them),
     *            optionally "|socksPort" and/or "|timeoutSeconds".
     *            Example: "/data/.../files/psiphon/sponsor.json|10816|110"
     * @return local SOCKS5 port, only once the tunnel is connected.
     */
    public synchronized int start(String arg) throws Exception {
        Context ctx = context;
        if (ctx == null) {
            throw new IllegalStateException(
                    "Psiphon به Context میزبان نیاز دارد؛ setContext صدا زده نشده");
        }
        if (arg == null || arg.trim().isEmpty()) {
            throw new IllegalArgumentException(
                    "کانفیگ اسپانسر Psiphon داده نشده؛ بدون PropagationChannelId/SponsorId صادرشده وصل نمی‌شود");
        }
        String[] parts = arg.split("\\|");
        File configFile = new File(parts[0].trim());
        int port = parts.length > 1 ? parseInt(parts[1], DEFAULT_SOCKS_PORT)
                : DEFAULT_SOCKS_PORT;
        long timeoutMs = parts.length > 2
                ? parseInt(parts[2], 110) * 1000L : DEFAULT_TIMEOUT_MS;
        if (!configFile.isFile()) {
            throw new IllegalArgumentException(
                    "فایل کانفیگ اسپانسر Psiphon پیدا نشد: " + configFile.getName());
        }
        String raw = new String(Files.readAllBytes(configFile.toPath()),
                StandardCharsets.UTF_8);
        String prepared = prepareConfig(raw, ctx, port);

        stopLocked();
        connectedLatch = new CountDownLatch(1);
        listeningLatch = new CountDownLatch(1);
        socksPort = -1;
        lastError = "";
        lastNotice = "";

        HostService host = new HostService(ctx, prepared);
        tunnel = PsiphonTunnel.newPsiphonTunnel(host);
        // Whole-device traffic arrives via sing-box TUN -> this SOCKS5.
        tunnel.setVpnMode(true);
        tunnel.startTunneling("");

        long deadline = System.currentTimeMillis() + timeoutMs;
        boolean connected = connectedLatch.await(timeoutMs, TimeUnit.MILLISECONDS);
        if (!connected) {
            String notice = lastNotice;
            stopLocked();
            throw new IllegalStateException(
                    "Psiphon در مهلت مقرر وصل نشد" + (notice.isEmpty() ? "" : "؛ آخرین پیام: " + notice));
        }
        long remaining = Math.max(1, deadline - System.currentTimeMillis());
        boolean listening = listeningLatch.await(remaining, TimeUnit.MILLISECONDS);
        int actualPort = socksPort > 0 ? socksPort : port;
        if (!listening || !tcpConnects(actualPort)) {
            stopLocked();
            throw new IllegalStateException(
                    "Psiphon وصل شد ولی SOCKS محلی روی پورت " + actualPort + " جواب نمی‌دهد");
        }
        return actualPort;
    }

    public synchronized void stop() {
        stopLocked();
    }

    private void stopLocked() {
        PsiphonTunnel t = tunnel;
        tunnel = null;
        socksPort = -1;
        if (t != null) {
            try {
                t.stop();
            } catch (Throwable ignored) {
            }
        }
    }

    public String lastError() {
        return lastError;
    }

    public String lastNotice() {
        return lastNotice;
    }

    public int socksPort() {
        return socksPort;
    }

    /**
     * Validate the sponsor config and fill in local runtime fields.
     * Sponsor-issued fields are passed through untouched; we only set
     * the local SOCKS port, data directory, and whole-device flag.
     * Identifiers are never logged.
     */
    static String prepareConfig(String raw, Context ctx, int port) throws Exception {
        JSONObject config = new JSONObject(raw);
        String channel = config.optString("PropagationChannelId", "").trim();
        String sponsor = config.optString("SponsorId", "").trim();
        if (channel.isEmpty() || sponsor.isEmpty()) {
            throw new IllegalArgumentException(
                    "کانفیگ Psiphon ناقص است: PropagationChannelId و SponsorId صادرشده از تیم Psiphon لازم است (sponsor@psiphon.ca)");
        }
        if (isPlaceholder(channel) || isPlaceholder(sponsor)) {
            throw new IllegalArgumentException(
                    "کانفیگ Psiphon نمونه/placeholder است و شناسه واقعی صادرشده ندارد؛ وصل نمی‌شود");
        }
        boolean hasServerSource = config.has("RemoteServerListUrl")
                || config.has("ServerEntries")
                || config.has("EmbeddedServerEntries")
                || config.has("ObfuscatedServerListRootURLs");
        if (!hasServerSource) {
            throw new IllegalArgumentException(
                    "کانفیگ Psiphon منبع لیست سرور ندارد (RemoteServerListUrl یا server entries صادرشده لازم است)");
        }
        config.put("LocalSocksProxyPort", port);
        if (!config.has("LocalHttpProxyPort")) {
            config.put("LocalHttpProxyPort", 0);
        }
        if (!config.has("DataRootDirectory")) {
            File dir = new File(ctx.getFilesDir(), "psiphon");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            config.put("DataRootDirectory", dir.getAbsolutePath());
        }
        config.put("TunnelWholeDevice", 1);
        return config.toString();
    }

    private static boolean isPlaceholder(String value) {
        String v = value.toLowerCase();
        return v.contains("placeholder") || v.contains("example")
                || v.contains("xxxx") || v.equals("0") || v.equals("test");
    }

    private static int parseInt(String s, int fallback) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    private static boolean tcpConnects(int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 3000);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** PsiphonTunnel.HostService: only getContext/getPsiphonConfig are abstract. */
    private final class HostService implements PsiphonTunnel.HostService {
        private final Context ctx;
        private final String configJson;

        HostService(Context ctx, String configJson) {
            this.ctx = ctx;
            this.configJson = configJson;
        }

        @Override
        public Context getContext() {
            return ctx;
        }

        @Override
        public String getPsiphonConfig() {
            return configJson;
        }

        @Override
        public void bindToDevice(long fd) {
            // Only a VpnService can protect sockets, and this process is
            // not one (sing-box owns the TUN in the main process). The
            // host must keep :engine_psiphon egress out of its own TUN,
            // same as the Tor/Xray modules. If we ever run inside a
            // VpnService context, protect for real.
            if (ctx instanceof VpnService) {
                ((VpnService) ctx).protect((int) fd);
            }
        }

        @Override
        public void onConnecting() {
            lastNotice = "connecting";
        }

        @Override
        public void onConnected() {
            lastNotice = "connected";
            CountDownLatch latch = connectedLatch;
            if (latch != null) latch.countDown();
        }

        @Override
        public void onListeningSocksProxyPort(int port) {
            socksPort = port;
            CountDownLatch latch = listeningLatch;
            if (latch != null) latch.countDown();
        }

        @Override
        public void onSocksProxyPortInUse(int port) {
            lastError = "پورت SOCKS درگیر است: " + port;
            lastNotice = lastError;
        }

        @Override
        public void onUpstreamProxyError(String message) {
            lastError = message == null ? "" : message;
            lastNotice = lastError;
        }

        @Override
        public void onExiting() {
            lastNotice = "exiting";
        }

        @Override
        public void onHomepage(String url) {
            // Sponsor homepage: host may surface it; never auto-open.
            lastNotice = "homepage";
        }

        @Override
        public void onAvailableEgressRegions(List<String> regions) {
            lastNotice = "regions";
        }

        @Override
        public void onConnectedServerRegion(String region) {
            lastNotice = "region:" + region;
        }
    }
}
