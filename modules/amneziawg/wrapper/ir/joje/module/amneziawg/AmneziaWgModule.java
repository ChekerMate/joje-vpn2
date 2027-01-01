package ir.joje.module.amneziawg;

import facade.Facade;

/**
 * Entry point of the downloadable AmneziaWG module (amneziawg-arm64.zip).
 *
 * The host app loads classes.dex with a DexClassLoader in a dedicated
 * engine process (never the sing-box libbox process: this module carries
 * its own Go runtime), with lib/arm64-v8a on the loader's library search
 * path or libgojni.so pre-loaded via System.load(absolutePath) after
 * SHA-256 verification.
 */
public class AmneziaWgModule {

    static {
        try {
            System.loadLibrary("gojni");
        } catch (Throwable ignored) {
            // Host may have pre-loaded libgojni.so by absolute path.
        }
    }

    public AmneziaWgModule() {
    }

    /**
     * Starts AmneziaWG from a full .conf text (Jc/Jmin/Jmax, S1-S4,
     * H1-H4, I1-I5 preserved), verifies a real handshake with the peer,
     * then serves SOCKS5 on 127.0.0.1:10812.
     *
     * @return the SOCKS5 port (10812)
     * @throws Exception if the config is invalid or no handshake
     *                   completes (filtered UDP / mismatched obfuscation
     *                   params) — never a fake success
     */
    public int start(String confText) throws Exception {
        return (int) Facade.start(confText);
    }

    /** Stops the SOCKS5 proxy and the AmneziaWG device. Safe when stopped. */
    public void stop() {
        Facade.stop();
    }

    /** Module version, including the pinned amneziawg-go tag. */
    public String version() {
        return Facade.version();
    }
}
