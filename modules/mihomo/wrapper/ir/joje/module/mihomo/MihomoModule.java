package ir.joje.module.mihomo;

import io.github.oviron.libmihomo.Clash;
import io.github.oviron.libmihomo.InvokeInterface;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Entry point of the downloadable mihomo / Clash.Meta module
 * (mihomo-arm64.zip): flint-proxy/libmihomo-android (formerly
 * oviron/libmihomo-android), GPL-3.0, pinned in
 * .github/workflows/module-mihomo.yml. It embeds a flint-proxy fork of
 * MetaCubeX/mihomo (browser TLS fingerprints + Xray-core interop fixes,
 * see upstream FORK.md), not a vanilla MetaCubeX build.
 *
 * The host app loads classes.dex with a DexClassLoader in a dedicated
 * engine process (:engine_mihomo, never the sing-box libbox process:
 * libclash.so carries its own Go runtime), with lib/arm64-v8a on the
 * loader's library search path. The Kotlin facade classes
 * (io.github.oviron.libmihomo.*) are dexed into this module; their
 * kotlin.* references resolve from the host APK's kotlin-stdlib via
 * the parent class loader, so the host must remain a Kotlin app.
 *
 * SOCKS-only: mihomo's own TUN is forced off (sing-box owns the TUN in
 * the main process and chains to the SOCKS5 inbound here), and every
 * inbound is pinned to loopback. See README.md for the exact YAML
 * rewriting contract.
 */
public class MihomoModule {

    /** Fixed SOCKS5 inbound the host chains sing-box to. */
    public static final int SOCKS_PORT = 10820;

    private static final String VERSION =
            "mihomo-1.0.0+libmihomo-android.v1.19.36-flint.5";

    // First apply can download a geo database (GEOIP/GEOSITE rules)
    // and fetch proxy-providers, so this is generous. On timeout the
    // host must kill :engine_mihomo: the apply may still land later.
    private static final long SETUP_TIMEOUT_SECONDS = 110;
    private static final long SOCKS_WAIT_MILLIS = 15_000;

    /** Top-level YAML keys the wrapper removes before enforcing its own. */
    private static final Set<String> STRIPPED_KEYS = new HashSet<>();
    static {
        // Inbound ports / exposure: pinned loopback SOCKS-only below.
        STRIPPED_KEYS.add("port");
        STRIPPED_KEYS.add("socks-port");
        STRIPPED_KEYS.add("mixed-port");
        STRIPPED_KEYS.add("redir-port");
        STRIPPED_KEYS.add("tproxy-port");
        STRIPPED_KEYS.add("allow-lan");
        STRIPPED_KEYS.add("bind-address");
        STRIPPED_KEYS.add("listeners");
        STRIPPED_KEYS.add("tunnels");
        // sing-box owns the TUN; mihomo must never create its own.
        STRIPPED_KEYS.add("tun");
        // No external controller API surface from a pasted profile.
        STRIPPED_KEYS.add("external-controller");
        STRIPPED_KEYS.add("external-controller-tls");
        STRIPPED_KEYS.add("external-controller-unix");
        STRIPPED_KEYS.add("external-controller-pipe");
        STRIPPED_KEYS.add("secret");
        // sing-box dials this SOCKS5 without credentials.
        STRIPPED_KEYS.add("authentication");
        STRIPPED_KEYS.add("skip-auth-prefixes");
    }

    private static final Pattern TOP_LEVEL_KEY =
            Pattern.compile("^([A-Za-z0-9_-]+):($|\\s.*)$");
    private static final Pattern DNS_LISTEN =
            Pattern.compile("^(\\s+)listen:($|\\s.*)$");

    private static boolean loaded;
    private static String nativeLibDir;

    public MihomoModule() {
    }

    /**
     * Applies a Clash/mihomo YAML profile and serves SOCKS5 (TCP +
     * UDP ASSOCIATE, no auth) on 127.0.0.1:10820.
     *
     * The profile must define top-level {@code proxies:} and/or
     * {@code proxy-providers:} — a profile without any proxy would
     * route DIRECT, so it is refused. Inbound/TUN/controller keys are
     * stripped and replaced with the loopback SOCKS-only contract
     * (see README.md); everything else (proxies, groups, rules, dns
     * resolver settings, providers) is passed through unchanged.
     * {@code dns.listen} is blanked: the resolver still answers
     * mihomo's own lookups, it just does not serve the LAN.
     *
     * Returns only after quickSetup succeeded AND the SOCKS5 inbound
     * answers a no-auth greeting. That proves the inbound is open,
     * not that the selected upstream proxy works.
     *
     * Calling start() again re-applies a new profile in the same
     * process. If applying fails, listeners are closed (fail-closed)
     * and this throws; on timeout the host must kill the
     * :engine_mihomo process, as the apply may still complete later.
     *
     * @return the SOCKS5 port (10820)
     * @throws Exception on an empty/proxy-less profile, native load
     *                   failure, mihomo refusing the profile, or the
     *                   SOCKS inbound not coming up
     */
    public int start(String yamlConfig) throws Exception {
        if (yamlConfig == null || yamlConfig.trim().isEmpty()) {
            throw new IllegalArgumentException("mihomo: empty YAML config");
        }
        String yaml = enforceContract(yamlConfig);
        ensureLoaded();
        File home = homeDir();
        writeConfig(new File(home, "config.yaml"), yaml);

        String initParams = "{\"home-dir\":\"" + jsonEscape(home.getAbsolutePath())
                + "\",\"version\":" + sdkInt() + ",\"memory-limit-mb\":0}";
        final CountDownLatch done = new CountDownLatch(1);
        final AtomicReference<String> result = new AtomicReference<>();
        Clash.INSTANCE.quickSetup(initParams, "{\"selected-map\":{}}",
                new InvokeInterface() {
                    @Override
                    public void onResult(String r) {
                        result.set(r);
                        done.countDown();
                    }
                });
        if (!done.await(SETUP_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            throw new IOException("mihomo: setup timed out after "
                    + SETUP_TIMEOUT_SECONDS + "s (geo/provider download?); "
                    + "host must kill :engine_mihomo");
        }
        String error = result.get();
        if (error != null && !error.isEmpty()) {
            stopQuietly();
            throw new IOException("mihomo: profile refused: " + error);
        }
        if (!socksAnswers()) {
            stopQuietly();
            throw new IOException("mihomo: SOCKS5 inbound 127.0.0.1:"
                    + SOCKS_PORT + " did not come up");
        }
        return SOCKS_PORT;
    }

    /**
     * Closes every inbound listener (stopTun also stops the listener
     * core when no TUN is running, which is always here). The Go
     * runtime and applied config stay in the process; start() can
     * re-apply, or the host can kill :engine_mihomo for a full reset.
     * Safe when stopped or never started.
     */
    public void stop() {
        stopQuietly();
    }

    /** Module version, including the pinned upstream release. */
    public String version() {
        return VERSION;
    }

    // ------------------------------------------------------------ native

    /**
     * Loads libclash.so + libmihomo-jni.so and hands their directory
     * to Clash.load(), which System.load()s both by absolute path and
     * checks bridgeABI == 4. The host contract gives us no directory,
     * so: loadLibrary() via the DexClassLoader search path first
     * (also covers a host that pre-loaded by absolute path), then
     * read the real path back from /proc/self/maps. Clash.load() on
     * the same files is then a no-op load plus the ABI checks.
     */
    private static synchronized void ensureLoaded() throws Exception {
        if (loaded) return;
        Throwable loadError = null;
        for (String lib : new String[] {"clash", "mihomo-jni"}) {
            try {
                System.loadLibrary(lib);
            } catch (Throwable t) {
                if (loadError == null) loadError = t;
            }
        }
        String dir = mappedLibDir("libclash.so");
        if (dir == null) {
            throw new IOException("mihomo: libclash.so not loaded"
                    + (loadError != null ? ": " + loadError : ""));
        }
        Clash.INSTANCE.load(dir);
        Clash.INSTANCE.assertReady(); // throws with the load failure as cause
        int abi = Clash.INSTANCE.bridgeABI();
        if (abi != Clash.EXPECTED_BRIDGE_ABI) {
            throw new IOException("mihomo: bridgeABI " + abi
                    + ", expected " + Clash.EXPECTED_BRIDGE_ABI);
        }
        nativeLibDir = dir;
        loaded = true;
    }

    /** Directory of a mapped .so from /proc/self/maps, or null. */
    private static String mappedLibDir(String soname) {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream("/proc/self/maps"), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (!line.endsWith("/" + soname)) continue;
                int slash = line.indexOf('/');
                if (slash < 0) continue;
                String path = line.substring(slash).trim();
                File parent = new File(path).getParentFile();
                if (parent != null) return parent.getAbsolutePath();
            }
        } catch (IOException ignored) {
            // fall through to null
        }
        return null;
    }

    /**
     * mihomo home dir (config.yaml, geo databases, provider cache —
     * may contain proxy credentials, app-private only, never log).
     * Derived from the extracted module layout
     * (.../modules/mihomo/lib/arm64-v8a -> .../modules/mihomo/home)
     * so it persists across process restarts; falls back to tmpdir.
     */
    private static File homeDir() throws IOException {
        File home = new File(nativeLibDir, "../../home").getCanonicalFile();
        if (!home.isDirectory() && !home.mkdirs() && !home.isDirectory()) {
            home = new File(System.getProperty("java.io.tmpdir", "/tmp"),
                    "joje-mihomo-home");
            if (!home.isDirectory() && !home.mkdirs() && !home.isDirectory()) {
                throw new IOException("mihomo: cannot create home dir " + home);
            }
        }
        return home;
    }

    private static void stopQuietly() {
        synchronized (MihomoModule.class) {
            if (!loaded) return;
        }
        try {
            Clash.INSTANCE.stopTun();
        } catch (Throwable ignored) {
            // Already stopped / native gone: host can kill the process.
        }
    }

    // -------------------------------------------------------------- yaml

    /**
     * Line-based top-level rewrite (no YAML parser in the module):
     * drops STRIPPED_KEYS blocks, blanks dns.listen, then appends the
     * enforced loopback SOCKS-only block. Anything this misses (e.g.
     * quoted top-level keys) collides with the appended keys and
     * mihomo's yaml.v3 parser refuses duplicate keys — a loud
     * failure, never a silently exposed inbound.
     */
    static String enforceContract(String yamlConfig) {
        String[] lines = yamlConfig.replace("\r\n", "\n").replace('\r', '\n')
                .split("\n", -1);
        StringBuilder out = new StringBuilder(yamlConfig.length() + 256);
        boolean hasProxies = false;
        String currentTop = null;
        boolean skipping = false;
        for (String line : lines) {
            Matcher top = TOP_LEVEL_KEY.matcher(line);
            if (top.matches()) {
                currentTop = top.group(1);
                if ("proxies".equals(currentTop)
                        || "proxy-providers".equals(currentTop)) {
                    hasProxies = true;
                }
                skipping = STRIPPED_KEYS.contains(currentTop);
                if (!skipping) out.append(line).append('\n');
                continue;
            }
            if (skipping) {
                // Block body, blank lines and column-0 comments inside
                // a stripped block all go; the next top-level key
                // (handled above) ends the skip.
                continue;
            }
            String trimmed = line.trim();
            if ((trimmed.equals("---") || trimmed.equals("..."))
                    && !line.startsWith(" ") && !line.startsWith("\t")) {
                continue; // document markers would orphan the appended keys
            }
            if ("dns".equals(currentTop)) {
                Matcher listen = DNS_LISTEN.matcher(line);
                if (listen.matches()) {
                    out.append(listen.group(1)).append("listen: \"\"\n");
                    continue;
                }
            }
            out.append(line).append('\n');
        }
        if (!hasProxies) {
            throw new IllegalArgumentException("mihomo: profile has no "
                    + "top-level proxies:/proxy-providers: (would route DIRECT)");
        }
        out.append("# --- enforced by Joje VPN2 mihomo module: "
                + "SOCKS-only, loopback, no TUN ---\n");
        out.append("port: 0\n");
        out.append("socks-port: ").append(SOCKS_PORT).append('\n');
        out.append("mixed-port: 0\n");
        out.append("redir-port: 0\n");
        out.append("tproxy-port: 0\n");
        out.append("allow-lan: false\n");
        out.append("bind-address: 127.0.0.1\n");
        out.append("tun:\n  enable: false\n");
        return out.toString();
    }

    private static void writeConfig(File target, String yaml) throws IOException {
        File tmp = new File(target.getParentFile(), "config.yaml.tmp");
        try (OutputStream os = new FileOutputStream(tmp)) {
            os.write(yaml.getBytes(StandardCharsets.UTF_8));
        }
        // Profile may carry proxy credentials: owner-only, best effort.
        tmp.setReadable(false, false);
        tmp.setReadable(true, true);
        tmp.setWritable(false, false);
        tmp.setWritable(true, true);
        if (!tmp.renameTo(target)) {
            // Same-directory rename should not fail; fall back to copy.
            try (InputStream in = new FileInputStream(tmp);
                 OutputStream os = new FileOutputStream(target)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) >= 0) os.write(buf, 0, n);
            }
            tmp.delete();
        }
    }

    // -------------------------------------------------------------- misc

    /** SOCKS5 no-auth greeting against the inbound, with retries. */
    private static boolean socksAnswers() {
        long deadline = System.currentTimeMillis() + SOCKS_WAIT_MILLIS;
        while (System.currentTimeMillis() < deadline) {
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress("127.0.0.1", SOCKS_PORT), 1000);
                s.setSoTimeout(1000);
                s.getOutputStream().write(new byte[] {0x05, 0x01, 0x00});
                s.getOutputStream().flush();
                int ver = s.getInputStream().read();
                int method = s.getInputStream().read();
                if (ver == 0x05 && method == 0x00) return true;
            } catch (IOException ignored) {
                // Not up yet (or refused): retry until the deadline.
            }
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    /** android.os.Build.VERSION.SDK_INT via reflection (no android.jar dep). */
    private static int sdkInt() {
        try {
            Class<?> version = Class.forName("android.os.Build$VERSION");
            return version.getField("SDK_INT").getInt(null);
        } catch (Throwable t) {
            return 26;
        }
    }

    private static String jsonEscape(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                default:
                    if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
            }
        }
        return b.toString();
    }
}
