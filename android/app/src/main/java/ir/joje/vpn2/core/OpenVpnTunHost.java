package ir.joje.vpn2.core;

import android.content.Context;

/**
 * Host-side bridge for the downloadable OpenVPN3 module.
 *
 * This interface lives in the BASE APK (the parent agent copies it into
 * android/app/src/main/java/ir/joje/vpn2/core/), NOT in the module dex:
 * the module is loaded with a DexClassLoader whose parent is the app
 * class loader, so the module wrapper compiled against this stub sees the
 * host's copy at runtime. The CI workflow compiles the wrapper against
 * this stub but deliberately excludes it from classes.dex.
 *
 * Why a host bridge at all: OpenVPN3 is a TUN-owner engine. Its
 * TunBuilder callbacks (address/routes/DNS/MTU, then establish) must be
 * answered by a real android.net.VpnService, and a VpnService subclass
 * cannot come from a downloaded dex (the system instantiates manifest
 * services from the app class loader). So the base APK owns a thin
 * OpenVpnVpnService implementing this interface, and the downloaded
 * module owns the OpenVPN3 core (libovpn3.so + SWIG ClientAPI). For an
 * OpenVPN session sing-box is bypassed entirely: no SOCKS, no libbox TUN.
 *
 * All callbacks arrive on the OpenVPN engine thread. Implementations
 * must be thread-safe and must not block establish() for long.
 */
public interface OpenVpnTunHost {

    /** App/service context (ContentResolver, ConnectivityManager). */
    Context context();

    // No tunNew() callback: tim06's IOpenVPNService has none. The host
    // resets its Builder state before startTun(); on reconnect the core
    // may call establish() again with the same accumulated parameters,
    // so establish() must rebuild a fresh Builder from stored state.

    void setMtu(int mtu);

    void addDns(String dnsServer);

    void addSearchDomain(String domain);

    /**
     * Route pushed by the server. exclude=true means the route must stay
     * OUTSIDE the tunnel (VpnService.Builder.excludeRoute on API 33+;
     * on older APIs the host must emulate with split routes or drop it
     * and log honestly).
     */
    void addRoute(String address, int prefixLength, boolean ipv6, boolean exclude);

    /** Local tunnel address assigned by the server. */
    void addAddress(String address, int prefixLength, boolean ipv6);

    /** HTTP(S) proxy pushed by the server; return false to refuse it. */
    boolean addHttpProxy(String host, int port, boolean https);

    /**
     * Builder.establish() and return the detached TUN fd
     * (ParcelFileDescriptor.detachFd()), or -1 on failure. Ownership of
     * the fd passes to the OpenVPN3 core.
     */
    int establish();

    /** VpnService.protect(fd) for the core's own transport socket. */
    boolean protectFd(int fd);

    /**
     * Engine state names from OpenVPN3 events, e.g. RESOLVE, WAIT,
     * CONNECTING, GET_CONFIG, ASSIGN_IP, CONNECTED, RECONNECTING,
     * DISCONNECTED, plus SSO_REQUIRED. CONNECTED is the only state that
     * may be shown to the user as "connected".
     */
    void onState(String state);

    /** Engine log line. Never contains the profile or credentials. */
    void onLog(String line);

    /** Engine thread finished (after stop, error, or server disconnect). */
    void onStopped();
}
