package ir.joje.module.thefeed;

import facade.Facade;

/**
 * Entry point of the downloadable thefeed feature module
 * (thefeed-arm64.zip): sartoopjj/thefeed (MIT) DNS-TXT feed reader /
 * messenger client serving its own local web UI on 127.0.0.1:18080.
 * NOT a VPN, no SOCKS5, no TUN. Loaded by DexClassLoader in
 * :engine_thefeed only — never the sing-box libbox process.
 *
 * The UI is protected by a per-launch HTTP Basic secret (upstream
 * mobile.NewServer): loopback is not private on a phone. The host
 * must show http://127.0.0.1:&lt;port&gt;/ in its OWN WebView and
 * answer onReceivedHttpAuthRequest with username "thefeed" and
 * {@link #password()} (host "127.0.0.1" only). Opening the URL in an
 * external browser cannot work — it has no secret and gets 401 —
 * and putting the secret in the URL/intent/status file would defeat
 * it. See modules/thefeed/README.md.
 */
public class ThefeedModule {

    static {
        try {
            System.loadLibrary("gojni");
        } catch (Throwable ignored) {
            // Host may have pre-loaded libgojni.so by absolute path.
        }
    }

    public ThefeedModule() {
    }

    /**
     * @param configJson {"workDir":"&lt;app-private dir&gt;"} (or
     *                   {"dataDir":…,"port":18080}); a plain
     *                   app-private data-dir path is also accepted
     *                   (what ModuleCore.startFeed passes today)
     * @return the actual loopback UI port (18080 unless taken, then
     *         kernel-assigned), only after the UI answers an
     *         authenticated GET /api/status. The user then picks a
     *         built-in public profile or imports a thefeed://
     *         config inside the UI itself.
     */
    public int start(String configJson) throws Exception {
        return (int) Facade.start(configJson);
    }

    /** Stops the client. Safe when stopped; password dies with it. */
    public void stop() {
        Facade.stop();
    }

    /** Module version, including the pinned upstream commit. */
    public String version() {
        return Facade.version();
    }

    /**
     * Per-launch HTTP Basic secret for the host WebView's
     * onReceivedHttpAuthRequest (username "thefeed"). "" when
     * stopped. Keep in-process/app-private only — never log it, put
     * it in a URL, or write it to a status file.
     */
    public String password() {
        return Facade.password();
    }

    /** Bound UI port, 0 when stopped. */
    public int port() {
        return (int) Facade.port();
    }
}
