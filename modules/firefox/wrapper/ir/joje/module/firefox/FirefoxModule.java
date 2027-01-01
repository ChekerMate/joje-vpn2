package ir.joje.module.firefox;

import facade.Facade;

import java.util.TimeZone;

/**
 * Entry point of the downloadable Firefox / Arman module
 * (firefox-arm64.zip): armanlife/arman-vpn-client (GPL-3.0), an
 * UNOFFICIAL client for Mozilla's Firefox-account VPN (IP Protection).
 * Not made, sponsored, or endorsed by Mozilla; using it may violate
 * Mozilla's terms and risks the user's account — the host must label
 * it clearly and only ever use the user's own account.
 *
 * The host app loads classes.dex with a DexClassLoader in a dedicated
 * engine process (never the sing-box libbox process: this module
 * carries its own Go runtime), with lib/arm64-v8a on the loader's
 * library search path or libgojni.so pre-loaded via
 * System.load(absolutePath) after SHA-256 verification.
 */
public class FirefoxModule {

    static {
        try {
            System.loadLibrary("gojni");
        } catch (Throwable ignored) {
            // Host may have pre-loaded libgojni.so by absolute path.
        }
    }

    public FirefoxModule() {
    }

    /**
     * Starts the core daemon with its data (config, Mozilla account
     * tokens, logs — app-private storage only, never log or share) in
     * configDir, turns the proxy on, and returns the SOCKS5 port.
     *
     * The returned port (10810) does NOT mean the tunnel is up: with
     * no account signed in there is no SOCKS listener at all yet.
     * First run: open {@link #dashboardUrl()} in a WebView, let the
     * user sign in with their own Mozilla account in the dashboard,
     * then wait for {@link #proxyAddress()} to be non-empty (and/or
     * {@link #isOn()}) before chaining sing-box TUN traffic to 10810.
     *
     * @return the SOCKS5 port (10810)
     * @throws Exception if the core fails to start or its dashboard
     *                   does not come up
     */
    public int start(String configDir) throws Exception {
        TimeZone tz = TimeZone.getDefault();
        Facade.setTimeZone(tz.getID(),
                tz.getOffset(System.currentTimeMillis()) / 1000);
        return (int) Facade.start(configDir);
    }

    /** Stops the daemon (proxy + dashboard). Safe when stopped. */
    public void stop() {
        Facade.stop();
    }

    /** Module version, including the pinned upstream commit. */
    public String version() {
        return Facade.version();
    }

    /**
     * Private dashboard/API address ("127.0.0.1:&lt;random port&gt;"),
     * or "" while the core is not up. API calls need the per-run
     * local token from configDir/local-api.token as X-Local-Token;
     * prefer {@link #dashboardUrl()} for showing the dashboard.
     */
    public String dashboard() {
        return Facade.dashboard();
    }

    /**
     * One-time (15 min, single use) URL that opens the dashboard
     * already signed in — open it in a WebView for Mozilla account
     * sign-in and settings. Contains a single-use code: do not log it.
     */
    public String dashboardUrl() throws Exception {
        return Facade.loginLink();
    }

    /**
     * Where SOCKS5 actually listens ("127.0.0.1:10810"), or "" while
     * it does not (off, no account, waiting, failed).
     */
    public String proxyAddress() {
        return Facade.proxyAddress();
    }

    /** Whether the proxy is on; false once a connect attempt gave up. */
    public boolean isOn() {
        return Facade.isOn();
    }

    /** Turns the proxy on and tries to reach Mozilla within a minute. */
    public void connect() {
        Facade.connect();
    }

    /** Turns the proxy on/off; daemon and dashboard keep running. */
    public void setOn(boolean on) {
        Facade.setOn(on);
    }

    /** Why the core last stopped by itself, or "". */
    public String lastError() {
        return Facade.lastError();
    }

    /** Country code traffic leaves from, or "" while unknown. */
    public String exitCountry() {
        return Facade.exitCountry();
    }

    /** Current proxy speed in bytes/sec, "down,up". */
    public String speed() {
        return Facade.speed();
    }
}
