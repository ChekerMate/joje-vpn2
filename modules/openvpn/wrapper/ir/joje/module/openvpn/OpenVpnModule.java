package ir.joje.module.openvpn;

import android.content.ContentResolver;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.VpnService;
import android.os.ParcelFileDescriptor;

import com.tim.basevpn.state.ConnectionState;
import com.tim.openvpn.OpenVPNThreadv3;
import com.tim.openvpn.model.CIDRIP;
import com.tim.openvpn.service.IOpenVPNService;

import ir.joje.vpn2.core.OpenVpnTunHost;

import net.openvpn.ovpn3.ClientAPI_Event;
import net.openvpn.ovpn3.ClientAPI_LogInfo;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Joje VPN2 downloadable OpenVPN3 module entry point (openvpn-arm64.zip).
 *
 * TUN-OWNER engine, unlike every SOCKS module: OpenVPN3 negotiates the
 * TUN itself through TunBuilder callbacks (address/routes/DNS/MTU, then
 * establish). It exposes no local SOCKS5 and cannot sit behind sing-box.
 * The host therefore runs it from a dedicated VpnService in the base APK
 * (OpenVpnVpnService implementing ir.joje.vpn2.core.OpenVpnTunHost) and
 * sing-box/libbox is bypassed for the whole OpenVPN session. Android
 * allows only one active VpnService, so starting OpenVPN replaces any
 * sing-box/WireGuard session and vice versa.
 *
 * Core: io.github.tim06:openvpn 1.1.3 (Maven Central, pinned + SHA-256 in
 * .github/workflows/module-openvpn.yml), a fork of ics-openvpn carrying
 * the OpenVPN3 SWIG ClientAPI (net.openvpn.ovpn3.*) and arm64
 * libovpn3.so. We use only OpenVPNThreadv3 + IOpenVPNService from it;
 * its own OpenVPNService/VpnConnection machinery is dexed but unused
 * (a manifest service cannot be loaded from a downloaded dex anyway).
 * OpenVPNThreadv3's static init does System.loadLibrary("ovpn3"), which
 * resolves through the DexClassLoader librarySearchPath the host sets
 * to the extracted lib/arm64-v8a directory.
 *
 * Licensing: the tim06 POM claims Apache-2.0, but the OpenVPN3 core in
 * libovpn3.so is AGPL-3.0-or-MPL-2.0 (OpenVPN Inc.) and the ics-openvpn
 * lineage is GPL-2.0. We ship it under the stricter reading: AGPL-3.0
 * notices + corresponding-source offer in module.json/README/NOTICE,
 * compatible with this GPL-3.0 app. Never describe it as Apache-2.0.
 *
 * Credentials: tim06's OpenVPNThreadv3 never calls provide_creds(), so
 * auth must be inline in the profile. If the host passes a username and
 * the profile has no <auth-user-pass> block, one is appended in memory
 * only (never written to disk, never logged). External-PKI / SSO /
 * dynamic-challenge profiles are not supported by this wrapper and fail
 * honestly through onState/onLog instead of faking a connection.
 *
 * Known upstream limits: OpenVPN3 rejects legacy data-channel ciphers
 * (e.g. AES-128-CBC: "bad cipher for data channel use") and loops
 * reconnecting; the host should surface the log and let the user stop.
 * libovpn3.so from 1.1.3 is 4 KB page-aligned only (PT_LOAD 0x1000), so
 * 16 KB-page devices may refuse to load it; arm64 phones like the
 * Galaxy A21s (4 KB) are fine.
 */
public final class OpenVpnModule {

    public static final String VERSION = "openvpn-1.0.0+tim06-1.1.3+openvpn3";

    private volatile OpenVpnTunHost host;
    private volatile EngineThread engine;
    private volatile Thread engineThread;
    private volatile String lastState = "IDLE";
    private volatile String lastError = "";
    private volatile CountDownLatch connectedLatch = new CountDownLatch(1);

    public OpenVpnModule() {
    }

    public String version() {
        return VERSION;
    }

    /**
     * ModuleLoader SOCKS contract — deliberately not applicable. OpenVPN3
     * owns the TUN and has no SOCKS port to return; calling this is a
     * host wiring bug and must fail loudly, never fake a port.
     */
    public int start(String arg) throws Exception {
        throw new IllegalStateException(
                "OpenVPN3 مالک TUN است و SOCKS ندارد؛ باید از OpenVpnVpnService اجرا شود، نه ماژول SOCKS");
    }

    /**
     * Start an OpenVPN session. Asynchronous: the engine thread runs the
     * OpenVPN3 connect loop and reports through host.onState/onLog.
     * "CONNECTED" via onState (or awaitConnected returning true) is the
     * only success signal.
     *
     * @param hostObject object implementing ir.joje.vpn2.core.OpenVpnTunHost
     *                   (loaded by the app class loader, passed reflectively)
     * @param config     full .ovpn profile text (already validated by host)
     * @param username   optional; inlined as <auth-user-pass> if the
     *                   profile has none. May be null/empty.
     * @param password   optional; same handling. Never logged.
     */
    public synchronized void startTun(Object hostObject, String config,
                                      String username, String password) throws Exception {
        if (!(hostObject instanceof OpenVpnTunHost)) {
            throw new IllegalArgumentException(
                    "host must implement ir.joje.vpn2.core.OpenVpnTunHost");
        }
        if (config == null || config.trim().isEmpty()) {
            throw new IllegalArgumentException("empty .ovpn profile");
        }
        stopLocked();
        host = (OpenVpnTunHost) hostObject;
        connectedLatch = new CountDownLatch(1);
        lastState = "CONNECTING";
        lastError = "";
        String effective = withInlineCreds(config, username, password);
        engine = new EngineThread(new HostServiceAdapter(host), effective, host, this);
        engineThread = new Thread(engine, "joje-openvpn3");
        engineThread.setDaemon(true);
        engineThread.start();
    }

    /** Wait for the CONNECTED event; false on timeout/fatal error. */
    public boolean awaitConnected(long timeoutMs) throws InterruptedException {
        boolean done = connectedLatch.await(timeoutMs, TimeUnit.MILLISECONDS);
        return done && "CONNECTED".equals(lastState);
    }

    public synchronized void stop() {
        stopLocked();
    }

    private void stopLocked() {
        EngineThread e = engine;
        engine = null;
        if (e != null) {
            try {
                e.stopVPN();
            } catch (Throwable ignored) {
                // Engine may already be gone; onStopped still fires from run().
            }
        }
        if ("CONNECTED".equals(lastState) || "CONNECTING".equals(lastState)) {
            lastState = "DISCONNECTING";
        }
    }

    public boolean isConnected() {
        return "CONNECTED".equals(lastState);
    }

    public String lastState() {
        return lastState;
    }

    public String lastError() {
        return lastError;
    }

    // ---- callbacks from the engine thread ----

    void onEngineState(String state) {
        if (state == null || state.isEmpty()) return;
        lastState = state;
        if ("CONNECTED".equals(state)) {
            connectedLatch.countDown();
        } else if ("DISCONNECTED".equals(state)) {
            connectedLatch.countDown();
        }
    }

    void onEngineStopped() {
        if (!"DISCONNECTED".equals(lastState)) {
            lastState = "DISCONNECTED";
        }
        connectedLatch.countDown();
        OpenVpnTunHost h = host;
        if (h != null) {
            try {
                h.onStopped();
            } catch (Throwable ignored) {
            }
        }
    }

    void onEngineError(String message) {
        lastError = message == null ? "" : message;
    }

    private static String withInlineCreds(String config, String username, String password) {
        if (username == null || username.trim().isEmpty()) return config;
        if (config.contains("<auth-user-pass>")) return config;
        StringBuilder b = new StringBuilder(config);
        if (!config.endsWith("\n")) b.append('\n');
        // Bare directive + inline block: the form ics-openvpn generates.
        if (!containsDirective(config, "auth-user-pass")) {
            b.append("auth-user-pass\n");
        }
        b.append("<auth-user-pass>\n")
                .append(username.trim()).append('\n')
                .append(password == null ? "" : password).append('\n')
                .append("</auth-user-pass>\n");
        return b.toString();
    }

    private static boolean containsDirective(String config, String directive) {
        for (String line : config.split("\n")) {
            String t = line.trim();
            if (t.equals(directive) || t.startsWith(directive + " ")
                    || t.startsWith(directive + "\t")) {
                return true;
            }
        }
        return false;
    }

    /** OpenVPNThreadv3 subclass forwarding log/event to the host. */
    private static final class EngineThread extends OpenVPNThreadv3 {
        private final OpenVpnTunHost host;
        private final OpenVpnModule module;

        EngineThread(IOpenVPNService service, String config,
                     OpenVpnTunHost host, OpenVpnModule module) {
            super(service, config);
            this.host = host;
            this.module = module;
        }

        @Override
        public void log(ClientAPI_LogInfo logInfo) {
            try {
                super.log(logInfo);
            } catch (Throwable ignored) {
            }
            if (logInfo != null && logInfo.getText() != null) {
                String line = logInfo.getText().trim();
                if (!line.isEmpty()) {
                    try {
                        host.onLog(line);
                    } catch (Throwable ignored) {
                    }
                }
            }
        }

        @Override
        public void event(ClientAPI_Event event) {
            try {
                super.event(event);
            } catch (Throwable ignored) {
            }
            if (event != null && event.getName() != null) {
                if (event.getError()) {
                    module.onEngineError(event.getName()
                            + (event.getInfo() == null ? "" : ": " + event.getInfo()));
                }
                module.onEngineState(event.getName());
                try {
                    host.onState(event.getName());
                } catch (Throwable ignored) {
                }
            }
        }

        @Override
        public void run() {
            try {
                super.run();
            } catch (Throwable t) {
                module.onEngineError(String.valueOf(t));
            } finally {
                module.onEngineStopped();
            }
        }
    }

    /**
     * IOpenVPNService (tim06) -> OpenVpnTunHost (host APK) adapter. This
     * is where TunBuilder semantics land: every callback mutates the
     * host's VpnService.Builder until openTun() establishes it.
     */
    private static final class HostServiceAdapter implements IOpenVPNService {
        private final OpenVpnTunHost host;

        HostServiceAdapter(OpenVpnTunHost host) {
            this.host = host;
        }

        @Override
        public void setMtu(int mtu) {
            host.setMtu(mtu);
        }

        @Override
        public void addDNS(String dns) {
            if (dns != null && !dns.isEmpty()) host.addDns(dns);
        }

        @Override
        public void addRoute(CIDRIP route, boolean include) {
            if (route != null) {
                host.addRoute(route.getIp(), route.getLen(), false, !include);
            }
        }

        @Override
        public void addRoute(String dest, String mask, String gateway, String device) {
            // ics-openvpn form: dotted netmask instead of prefix length.
            host.addRoute(dest, maskToPrefix(mask), false, false);
        }

        @Override
        public void addRoutev6(String network, String device) {
            // network may be "addr/prefix" or a bare address.
            String addr = network;
            int prefix = 128;
            if (network != null && network.contains("/")) {
                int slash = network.indexOf('/');
                addr = network.substring(0, slash);
                try {
                    prefix = Integer.parseInt(network.substring(slash + 1).trim());
                } catch (NumberFormatException ignored) {
                    prefix = 128;
                }
            }
            host.addRoute(addr, prefix, true, false);
        }

        @Override
        public void setDomain(String domain) {
            if (domain != null && !domain.isEmpty()) host.addSearchDomain(domain);
        }

        @Override
        public boolean addHttpProxy(String proxy, int port) {
            return host.addHttpProxy(proxy, port, false);
        }

        @Override
        public ParcelFileDescriptor openTun() {
            int fd = host.establish();
            if (fd < 0) return null;
            // OpenVPNThreadv3 detachFd()s this; adoptFd transfers ownership.
            return ParcelFileDescriptor.adoptFd(fd);
        }

        @Override
        public void setLocalIP(CIDRIP cidrip) {
            if (cidrip != null) {
                host.addAddress(cidrip.getIp(), cidrip.getLen(), false);
            }
        }

        @Override
        public void setLocalIPv6(String ipv6addr) {
            if (ipv6addr == null || ipv6addr.isEmpty()) return;
            String addr = ipv6addr;
            int prefix = 128;
            if (ipv6addr.contains("/")) {
                int slash = ipv6addr.indexOf('/');
                addr = ipv6addr.substring(0, slash);
                try {
                    prefix = Integer.parseInt(ipv6addr.substring(slash + 1).trim());
                } catch (NumberFormatException ignored) {
                    prefix = 128;
                }
            }
            host.addAddress(addr, prefix, true);
        }

        @Override
        public boolean protectFd(int fd) {
            return host.protectFd(fd);
        }

        @Override
        public void trigger_sso(String info) {
            // SSO URL may carry a token: never log it, just signal state.
            try {
                host.onState("SSO_REQUIRED");
                host.onLog("OpenVPN SSO لازم دارد و این نسخه پشتیبانی نمی‌کند");
            } catch (Throwable ignored) {
            }
        }

        @Override
        public ContentResolver getCtResolver() {
            Context ctx = host.context();
            return ctx == null ? null : ctx.getContentResolver();
        }

        @Override
        public ConnectivityManager getConnectivityManager() {
            Context ctx = host.context();
            return ctx == null ? null
                    : (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
        }

        @Override
        public void openvpnStopped() {
            // EngineThread.run() finally-block reports onStopped once.
        }

        @Override
        public void updateStateThread(ConnectionState state) {
            if (state != null) {
                try {
                    host.onState(state.name());
                } catch (Throwable ignored) {
                }
            }
        }

        private static int maskToPrefix(String mask) {
            if (mask == null) return 32;
            String[] parts = mask.trim().split("\\.");
            if (parts.length != 4) return 32;
            int prefix = 0;
            try {
                for (String part : parts) {
                    prefix += Integer.bitCount(Integer.parseInt(part) & 0xff);
                }
            } catch (NumberFormatException e) {
                return 32;
            }
            return prefix;
        }
    }

    // Referenced so the host-side requirement is explicit in bytecode:
    // establish()/protectFd() only work on a real VpnService.
    @SuppressWarnings("unused")
    private static final Class<?> HOST_MUST_BE_VPN_SERVICE = VpnService.class;
}
