package ir.joje.module.tor;

import IPtProxy.Controller;
import IPtProxy.IPtProxy;
import IPtProxy.OnTransportEvents;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileWriter;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Entry point of the downloadable Tor + Snowflake module (tor-arm64.zip).
 *
 * The host app loads classes.dex with a DexClassLoader in a dedicated
 * :engine_tor process (IPtProxy carries its own Go runtime, so never the
 * sing-box libbox process), with lib/arm64-v8a on the loader's library
 * search path. Contents: libtor.so (tor-android, in-process via the
 * libjojetor.so JNI shim — a downloaded .so cannot be exec'd), IPtProxy
 * libgojni.so (Snowflake/obfs4 pluggable transports). GeoIP databases are
 * deliberately not shipped (~27 MB raw); Tor bootstraps and routes fine
 * without them, only country statistics are unavailable.
 *
 * start(arg): arg is the Tor working directory (app passes
 * File(filesDir, "tor")), optionally followed by "|mode":
 *   (default) / "snowflake" — built-in Snowflake bridges (Tor Browser
 *                             defaults, see DEFAULT_SNOWFLAKE_BRIDGES)
 *   "direct"                — no bridges, plain Tor entry relays
 *   "obfs4:<bridge line>"   — user-supplied obfs4 bridge line
 *                             (with or without the leading "Bridge ")
 *
 * Returns the local SOCKS5 port (10813) only after the control port
 * reports bootstrap PROGRESS=100; otherwise throws with the last seen
 * bootstrap percentage. Never a fake success.
 *
 * tor_main() cannot restart in the same process after it exits: the
 * host must kill the :engine_tor process on stop (EngineService does).
 * If bootstrap merely times out, Tor keeps retrying in the background
 * and a later start() re-waits on the same instance.
 */
public class TorModule {

    static final int SOCKS_PORT = 10813;
    static final int CONTROL_PORT = 10814;
    private static final long BOOTSTRAP_TIMEOUT_MS = 110_000;

    // Tor Browser built-in Snowflake bridges (tor-browser-build
    // pt_config.json, updated 2025-10-06, Bug 41574). The fingerprint
    // must match the bridge identity or Tor rejects the line. Broker /
    // fronts / ICE are passed by Tor to IPtProxy through the PT SOCKS
    // args, so Controller's snowflake setters stay at their defaults.
    private static final String[] DEFAULT_SNOWFLAKE_BRIDGES = {
        "snowflake 192.0.2.3:80 2B280B23E1107BB62ABFC40DDCC88248114F80A72"
            + " fingerprint=2B280B23E1107BB62ABFC40DDCC88248114F80A72"
            + " url=https://voluble-torrone-fc39bf.netlify.app/ fronts=vuejs.org"
            + " ice=stun:stun.epygi.com:3478,stun:stun.uls.co.za:3478,"
            + "stun:stun.voipgate.com:3478,stun:stun.mixvoip.com:3478,"
            + "stun:stun.nextcloud.com:3478,stun:stun.bethesda.net:3478,"
            + "stun:stun.nextcloud.com:443 utls-imitate=hellorandomizedalpn",
        "snowflake 192.0.2.4:80 8838024498816A039FCBBAB14E6F40A0843051FA"
            + " fingerprint=8838024498816A039FCBBAB14E6F40A0843051FA"
            + " url=https://voluble-torrone-fc39bf.netlify.app/ fronts=vuejs.org"
            + " ice=stun:stun.epygi.com:3478,stun:stun.uls.co.za:3478,"
            + "stun:stun.voipgate.com:3478,stun:stun.mixvoip.com:3478,"
            + "stun:stun.nextcloud.com:3478,stun:stun.bethesda.net:3478,"
            + "stun:stun.nextcloud.com:443 utls-imitate=hellorandomizedalpn",
    };

    static {
        try {
            System.loadLibrary("gojni");
        } catch (Throwable ignored) {
            // Host may have pre-loaded libgojni.so by absolute path.
        }
        try {
            System.loadLibrary("jojetor");
        } catch (Throwable ignored) {
            // Host may have pre-loaded libjojetor.so by absolute path.
        }
    }

    private Controller controller;
    private String transport; // IPtProxy.Snowflake / IPtProxy.Obfs4 / null
    private Thread torThread;
    private volatile int torExitCode = Integer.MIN_VALUE;
    private volatile String lastTransportError = "";
    private File dir;

    public TorModule() {
    }

    public synchronized int start(String arg) throws Exception {
        String[] parts = (arg == null ? "" : arg).split("\\|", 2);
        dir = new File(parts[0].trim());
        String mode = parts.length > 1 ? parts[1].trim() : "snowflake";
        if (mode.isEmpty()) mode = "snowflake";
        if (!dir.exists() && !dir.mkdirs()) {
            throw new Exception("Tor: پوشه کاری ساخته نشد: " + dir);
        }

        if (torThread != null && torThread.isAlive()) {
            // Already running (e.g. an earlier bootstrap timed out but
            // Tor kept retrying): just wait for bootstrap again.
            return waitBootstrap();
        }
        if (torThread != null) {
            throw new Exception("Tor: tor_main قبلاً در این پروسه تمام شده و"
                + " دوباره اجرا نمی‌شود؛ پروسه موتور باید ری‌استارت شود"
                + " (exit=" + torExitCode + ")");
        }

        String bridgeLine = null;
        if (mode.equals("snowflake")) {
            transport = IPtProxy.Snowflake;
        } else if (mode.equals("direct")) {
            transport = null;
        } else if (mode.startsWith("obfs4:")) {
            transport = IPtProxy.Obfs4;
            bridgeLine = mode.substring("obfs4:".length()).trim();
            if (bridgeLine.startsWith("Bridge ")) {
                bridgeLine = bridgeLine.substring("Bridge ".length()).trim();
            }
            if (!bridgeLine.startsWith("obfs4 ")) {
                throw new Exception("Tor: خط بریج obfs4 معتبر نیست");
            }
        } else {
            throw new Exception("Tor: حالت ناشناخته: " + mode);
        }

        int ptPort = -1;
        if (transport != null) {
            File ptDir = new File(dir, "pt");
            // IPtProxy.Controller(stateDir, enableLogging, unsafeLogging,
            // logLevel, events). start(name, proxy): proxy is an optional
            // outgoing proxy URL for lyrebird transports; Snowflake
            // rejects proxies, so always "" here.
            controller = new Controller(ptDir.getAbsolutePath(), true, false,
                "INFO", new OnTransportEvents() {
                    @Override public void connected(String name) {
                    }
                    @Override public void error(String name, Exception e) {
                        lastTransportError = name + ": "
                            + (e == null ? "" : e.getMessage());
                    }
                    @Override public void stopped(String name, Exception e) {
                    }
                });
            if (controller == null) {
                throw new Exception("Tor: IPtProxy ساخته نشد");
            }
            controller.start(transport, "");
            ptPort = (int) controller.port(transport);
            if (ptPort <= 0) {
                throw new Exception("Tor: پورت ترنسپورت " + transport
                    + " باز نشد " + lastTransportError);
            }
        }

        File torrc = writeTorrc(mode, bridgeLine, ptPort);
        final String libTor = findLibTor();
        final String torrcPath = torrc.getAbsolutePath();
        torThread = new Thread(() -> {
            torExitCode = TorNative.runTor(libTor, torrcPath);
        }, "joje-tor-main");
        torThread.setDaemon(true);
        torThread.start();

        return waitBootstrap();
    }

    /** Stops Tor (control SIGNAL SHUTDOWN) and the pluggable transport.
     *  Safe when stopped. The host kills this process afterwards:
     *  tor_main cannot run twice in one process. */
    public synchronized void stop() {
        try {
            controlCommand("SIGNAL SHUTDOWN");
        } catch (Exception ignored) {
        }
        if (controller != null && transport != null) {
            try {
                controller.stop(transport);
            } catch (Throwable ignored) {
            }
        }
        if (torThread != null) {
            try {
                torThread.join(5_000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public String version() {
        String sf = "";
        try {
            sf = " snowflake=" + IPtProxy.snowflakeVersion();
        } catch (Throwable ignored) {
        }
        return "tor 0.4.9.18.1 + IPtProxy 5.11.0" + sf + " module 1.0.0";
    }

    // ---- internals ---------------------------------------------------

    private File writeTorrc(String mode, String bridgeLine, int ptPort)
            throws Exception {
        File dataDir = new File(dir, "data");
        if (!dataDir.exists()) dataDir.mkdirs();
        StringBuilder rc = new StringBuilder();
        rc.append("DataDirectory ").append(dataDir.getAbsolutePath()).append('\n');
        rc.append("SocksPort 127.0.0.1:").append(SOCKS_PORT).append('\n');
        rc.append("ControlPort 127.0.0.1:").append(CONTROL_PORT).append('\n');
        rc.append("CookieAuthentication 1\n");
        rc.append("ClientOnly 1\n");
        rc.append("Log notice file ")
          .append(new File(dir, "tor.log").getAbsolutePath()).append('\n');
        if (mode.equals("snowflake")) {
            rc.append("UseBridges 1\n");
            rc.append("ClientTransportPlugin snowflake socks5 127.0.0.1:")
              .append(ptPort).append('\n');
            for (String b : DEFAULT_SNOWFLAKE_BRIDGES) {
                rc.append("Bridge ").append(b).append('\n');
            }
        } else if (mode.startsWith("obfs4:")) {
            rc.append("UseBridges 1\n");
            rc.append("ClientTransportPlugin obfs4 socks5 127.0.0.1:")
              .append(ptPort).append('\n');
            rc.append("Bridge ").append(bridgeLine).append('\n');
        }
        File torrc = new File(dir, "torrc");
        try (FileWriter w = new FileWriter(torrc)) {
            w.write(rc.toString());
        }
        return torrc;
    }

    /** libtor.so sits next to the other module libs. The host extracts
     *  the module to filesDir/modules/tor/lib/arm64-v8a and passes
     *  filesDir/tor as arg, so derive from there; fall back to a copy
     *  inside the working dir, then to the bare soname (dlopen). */
    private String findLibTor() {
        File parent = dir.getParentFile();
        if (parent != null) {
            File f = new File(parent, "modules/tor/lib/arm64-v8a/libtor.so");
            if (f.exists()) return f.getAbsolutePath();
        }
        File local = new File(dir, "libtor.so");
        if (local.exists()) return local.getAbsolutePath();
        return "libtor.so";
    }

    private int waitBootstrap() throws Exception {
        long deadline = System.currentTimeMillis() + BOOTSTRAP_TIMEOUT_MS;
        int progress = -1;
        String phase = "";
        while (System.currentTimeMillis() < deadline) {
            if (torThread != null && !torThread.isAlive()) {
                String err = "";
                try {
                    err = TorNative.lastError();
                } catch (Throwable ignored) {
                }
                throw new Exception("Tor بالا نیامد (exit=" + torExitCode
                    + (err.isEmpty() ? "" : ", " + err) + ") " + logTail());
            }
            try {
                String reply = controlCommand(
                    "GETINFO status/bootstrap-phase");
                int p = parseProgress(reply);
                if (p >= 0) {
                    progress = p;
                    phase = reply.trim();
                }
                if (progress >= 100 && socksAccepting()) {
                    return SOCKS_PORT;
                }
            } catch (Exception ignored) {
                // Control port / cookie not ready yet.
            }
            Thread.sleep(2_000);
        }
        throw new Exception("Tor در " + (BOOTSTRAP_TIMEOUT_MS / 1000)
            + " ثانیه بوت‌استرپ نشد؛ آخرین پیشرفت: "
            + (progress < 0 ? "نامشخص" : progress + "%")
            + (phase.isEmpty() ? "" : " (" + phase + ")")
            + (lastTransportError.isEmpty()
                ? "" : " خطای ترنسپورت: " + lastTransportError)
            + " — Snowflake روی این خط شاید نرسد؛ دوباره تلاش کن یا"
            + " بریج obfs4 بده");
    }

    private static int parseProgress(String reply) {
        int i = reply.indexOf("PROGRESS=");
        if (i < 0) return -1;
        int j = i + "PROGRESS=".length();
        int k = j;
        while (k < reply.length() && Character.isDigit(reply.charAt(k))) k++;
        if (k == j) return -1;
        try {
            return Integer.parseInt(reply.substring(j, k));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private boolean socksAccepting() {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", SOCKS_PORT), 1_000);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** One authenticated control-port command; returns the full reply. */
    private String controlCommand(String command) throws Exception {
        File cookie = new File(new File(dir, "data"), "control_auth_cookie");
        byte[] cookieBytes = Files.readAllBytes(cookie.toPath());
        StringBuilder hex = new StringBuilder();
        for (byte b : cookieBytes) hex.append(String.format("%02x", b));

        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", CONTROL_PORT), 2_000);
            s.setSoTimeout(5_000);
            OutputStream out = s.getOutputStream();
            BufferedReader in = new BufferedReader(new InputStreamReader(
                s.getInputStream(), StandardCharsets.UTF_8));
            out.write(("AUTHENTICATE " + hex + "\r\n")
                .getBytes(StandardCharsets.UTF_8));
            out.flush();
            String auth = readReply(in);
            if (!auth.startsWith("250")) {
                throw new Exception("Tor control auth failed: " + auth.trim());
            }
            out.write((command + "\r\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            return readReply(in);
        }
    }

    /** Reads a Tor control reply: lines until "NNN " (final) vs "NNN-". */
    private static String readReply(BufferedReader in) throws Exception {
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = in.readLine()) != null) {
            sb.append(line).append('\n');
            if (line.length() >= 4 && Character.isDigit(line.charAt(0))
                    && line.charAt(3) == ' ') {
                break;
            }
        }
        return sb.toString();
    }

    private String logTail() {
        try {
            java.util.List<String> lines = Files.readAllLines(
                new File(dir, "tor.log").toPath(), StandardCharsets.UTF_8);
            int from = Math.max(0, lines.size() - 3);
            return String.join(" | ", lines.subList(from, lines.size()));
        } catch (Exception e) {
            return "";
        }
    }
}
