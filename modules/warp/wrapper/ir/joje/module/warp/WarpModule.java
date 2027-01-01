package ir.joje.module.warp;

import facade.Facade;

/**
 * Entry point of the downloadable WARP/MASQUE module (warp-arm64.zip).
 *
 * The host app loads classes.dex with a DexClassLoader in a dedicated
 * engine process (never the sing-box libbox process: this module carries
 * its own Go runtime), with lib/arm64-v8a on the loader's library search
 * path or libgojni.so pre-loaded via System.load(absolutePath) after
 * SHA-256 verification.
 */
public class WarpModule {

    static {
        try {
            System.loadLibrary("gojni");
        } catch (Throwable ignored) {
            // Host may have pre-loaded libgojni.so by absolute path.
        }
    }

    public WarpModule() {
    }

    /**
     * Registers a free WARP device on first use (persisting config.json
     * with device keys inside configDir, app-private storage only), then
     * starts the MASQUE tunnel and a SOCKS5 proxy on 127.0.0.1:10811.
     *
     * @return the SOCKS5 port (10811)
     * @throws Exception if registration or startup fails; the tunnel
     *                   itself reconnects in the background, so a returned
     *                   port does not guarantee the tunnel is up yet
     */
    public int start(String configDir) throws Exception {
        return (int) Facade.start(configDir);
    }

    /** Stops the SOCKS5 proxy and the MASQUE tunnel. Safe when stopped. */
    public void stop() {
        Facade.stop();
    }

    /** Module version, including the pinned usque commit. */
    public String version() {
        return Facade.version();
    }
}
