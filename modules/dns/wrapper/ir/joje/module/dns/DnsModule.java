package ir.joje.module.dns;

import facade.Facade;

/**
 * Entry point of the downloadable national-DNS module (dns-arm64.zip):
 * MasterDNS + VayDNS + dnstt (compat) in one Go runtime, SOCKS5 on
 * 127.0.0.1:10815. Loaded by DexClassLoader in :engine_dns only —
 * never the sing-box libbox process. Every engine needs the user's own
 * delegated domain + server on UDP/53; no fake connect.
 */
public class DnsModule {

    static {
        try {
            System.loadLibrary("gojni");
        } catch (Throwable ignored) {
            // Host may have pre-loaded libgojni.so by absolute path.
        }
    }

    public DnsModule() {
    }

    /**
     * @param configJson {"engine":"masterdns|vaydns|dnstt","workDir":…,
     *                   masterdns: domains/key/method/resolvers,
     *                   vaydns/dnstt: domain/pubkey/resolver/resolverType}
     * @return the SOCKS5 port (10815), only after a real CONNECT
     *         through the tunnel succeeds
     */
    public int start(String configJson) throws Exception {
        return (int) Facade.start(configJson);
    }

    /** Stops the running DNS engine. Safe when stopped. */
    public void stop() {
        Facade.stop();
    }

    /** Module version, including pinned upstream commits. */
    public String version() {
        return Facade.version();
    }
}
