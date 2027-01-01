package ir.joje.module.openconnect;

import android.net.VpnService;
import android.os.Build;
import android.os.ParcelFileDescriptor;

import org.infradead.libopenconnect.LibOpenConnect;
import org.json.JSONObject;

import java.lang.reflect.Method;
import java.net.InetAddress;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Entry point of the downloadable OpenConnect module
 * (openconnect-arm64.zip).
 *
 * Unlike the SOCKS5 modules (Xray/WARP/Tor/...), OpenConnect is an L3
 * SSL VPN (Cisco AnyConnect / GlobalProtect / Pulse / Fortinet / F5 /
 * Array): libopenconnect decrypts raw IP packets and needs a TUN file
 * descriptor. It has no SOCKS mode of its own (ocproxy+lwIP is a
 * separate, unmaintained userspace stack and is NOT shipped here).
 * So this module does NOT fit the int start(String) -> SOCKS-port
 * contract: start() throws, honestly, and the real entry point is
 * startVpn(VpnService, String), where the host's own VpnService
 * subclass (declared in the host manifest, :engine_openconnect
 * process) owns the TUN for the session and sing-box must NOT run
 * its TUN at the same time (Android allows one active VPN).
 *
 * Native side: upstream libopenconnect 9.21 built in CI with its own
 * android/Makefile (static GnuTLS/Nettle/GMP/libxml2/stoken/lz4,
 * --enable-jni-standalone, so the JNI stubs live inside
 * libopenconnect.so) plus upstream's single-file Java binding
 * org.infradead.libopenconnect.LibOpenConnect, dexed in CI from the
 * pinned tarball. No upstream code is copied into this repo.
 * cernekee/ics-openconnect (GPL-2.0, last pushed 2021) is only the
 * architectural reference for the VpnService callbacks; none of its
 * code is used.
 *
 * startVpn arg is JSON:
 *   {"server":"vpn.example.com[:port][/path]",
 *    "protocol":"anyconnect|gp|pulse|nc|fortinet|f5|array",
 *    "username":"...", "password":"...", "group":"...",
 *    "otp":"...",                       // optional one-time code
 *    "caFile":"/abs/path/ca-bundle.pem",// shipped in the module zip
 *    "serverCertPin":"pin-sha256:...",  // optional; see below
 *    "clientCert":"/abs/cert.pem", "clientKey":"/abs/key.pem",
 *    "keyPassword":"...", "reportedOS":"android"}
 *
 * Certificate policy: GnuTLS validates against caFile (Mozilla bundle
 * shipped in the zip; Android has no GnuTLS system trust store).
 * onValidatePeerCert is only called when that validation FAILS, and
 * upstream's default Java implementation accepts anyway — this module
 * overrides it to reject unless serverCertPin matches
 * checkPeerCertHash(). The rejected hash is recorded in lastError()
 * so the user can pin it deliberately. Never accept-all.
 *
 * Auth: username/password/group/OTP form fields are filled from the
 * JSON. SAML/SSO web-login and interactive multi-step forms cannot be
 * completed headlessly (the Java binding has no WebView callback) and
 * fail with an explicit error, never a fake success.
 *
 * startVpn() blocks in libopenconnect's mainloop until disconnect /
 * cancel; run it on a dedicated thread and poll state()/isTunUp().
 * stop() cancels from any thread. UNTESTED on a real gateway/device:
 * CI proves build, JNI symbols, dex contents and the published hash
 * only. There is no free public OpenConnect server to test against —
 * this is for the user's own account/server.
 */
public class OpenConnectModule {

    private static final boolean NATIVE_LOADED;
    private static final String NATIVE_ERROR;

    static {
        boolean ok = false;
        String err = "";
        try {
            System.loadLibrary("openconnect");
            ok = true;
        } catch (Throwable t) {
            err = String.valueOf(t);
        }
        NATIVE_LOADED = ok;
        NATIVE_ERROR = err;
    }

    private volatile String state = "idle"; // idle|connecting|auth|tun-up|disconnected|error
    private volatile String lastError = "";
    private volatile boolean tunUp = false;
    private final ArrayDeque<String> logLines = new ArrayDeque<>();
    private volatile LibOpenConnect lib;
    private volatile ParcelFileDescriptor tunPfd;

    public OpenConnectModule() {
    }

    /** SOCKS contract deliberately not honoured: see class doc. */
    public int start(String arg) throws Exception {
        throw new Exception("OpenConnect پروکسی SOCKS نمی‌دهد؛ مالک TUN است"
            + " و باید با VpnService خود اپ (startVpn) اجرا شود، نه کنار"
            + " TUN سینگ‌باکس. هنوز روی سرور واقعی تست نشده.");
    }

    public void stop() {
        LibOpenConnect l = lib;
        if (l != null) {
            try {
                l.cancel();
            } catch (Throwable ignored) {
            }
        }
        closeTun();
        tunUp = false;
        if (!"error".equals(state)) state = "disconnected";
    }

    public String version() {
        String v = "9.21";
        if (NATIVE_LOADED) {
            try {
                v = LibOpenConnect.getVersion();
            } catch (Throwable ignored) {
            }
        }
        return "openconnect " + v + " module 0.1.0 (TUN-owner, untested)"
            + (NATIVE_LOADED ? "" : " [native not loaded: " + NATIVE_ERROR + "]");
    }

    public String state() {
        return state;
    }

    public boolean isTunUp() {
        return tunUp;
    }

    public String lastError() {
        return lastError;
    }

    public synchronized String log() {
        return String.join("\n", logLines);
    }

    private synchronized void addLog(String line) {
        if (line == null) return;
        for (String part : line.split("\n")) {
            if (part.trim().isEmpty()) continue;
            logLines.addLast(part.trim());
            while (logLines.size() > 80) logLines.removeFirst();
        }
    }

    /**
     * Blocking connect + mainloop. Returns a summary string when the
     * tunnel ends (disconnect/cancel after TUN was up); throws with a
     * Persian message when auth/connect fails before TUN is up.
     */
    public String startVpn(VpnService svc, String argJson) throws Exception {
        if (svc == null) throw new Exception("OpenConnect: VpnService داده نشده");
        if (!NATIVE_LOADED) {
            throw new Exception("OpenConnect: libopenconnect.so لود نشد: "
                + NATIVE_ERROR);
        }
        final JSONObject cfg = new JSONObject(argJson == null ? "{}" : argJson);
        final String server = cfg.optString("server", "").trim();
        if (server.isEmpty()) {
            throw new Exception("OpenConnect: آدرس سرور (server) خالی است");
        }
        final String protocol = cfg.optString("protocol", "anyconnect").trim();
        state = "connecting";
        lastError = "";
        tunUp = false;

        LibOpenConnect l = new LibOpenConnect(
            "AnyConnect-compatible OpenConnect VPN Agent (Joje VPN2)") {
            private int formCount = 0;
            private boolean groupApplied = false;

            @Override
            public int onProcessAuthForm(AuthForm form) {
                state = "auth";
                if (++formCount > 8) {
                    lastError = "فرم احراز هویت بیش از حد تکرار شد"
                        + (form.error != null ? ": " + form.error : "");
                    return OC_FORM_RESULT_CANCELLED;
                }
                String method = form.method == null ? ""
                    : form.method.toLowerCase(Locale.ROOT);
                if (method.contains("saml") || method.contains("sso")
                        || method.contains("external")) {
                    lastError = "این سرور ورود وب/SAML می‌خواهد که در این"
                        + " ماژول پشتیبانی نمی‌شود (method=" + form.method + ")";
                    return OC_FORM_RESULT_CANCELLED;
                }
                String group = cfg.optString("group", "").trim();
                if (form.authgroupOpt != null && !group.isEmpty()
                        && !groupApplied) {
                    for (FormChoice fc : form.authgroupOpt.choices) {
                        if (group.equals(fc.name) || group.equals(fc.label)) {
                            form.authgroupOpt.value = fc.name;
                            groupApplied = true;
                            return OC_FORM_RESULT_NEWGROUP;
                        }
                    }
                    lastError = "گروه «" + group + "» در فهرست سرور نیست";
                    return OC_FORM_RESULT_CANCELLED;
                }
                boolean passwordUsed = false;
                for (FormOpt fo : form.opts) {
                    if ((fo.flags & OC_FORM_OPT_IGNORE) != 0) continue;
                    if (fo.type == OC_FORM_OPT_HIDDEN) continue;
                    String name = fo.name == null ? ""
                        : fo.name.toLowerCase(Locale.ROOT);
                    if (fo == form.authgroupOpt) {
                        if (fo.value == null && !fo.choices.isEmpty()) {
                            fo.value = fo.choices.get(0).name;
                        }
                        continue;
                    }
                    if (fo.type == OC_FORM_OPT_SELECT) {
                        String want = cfg.optString(name, group);
                        fo.value = null;
                        for (FormChoice fc : fo.choices) {
                            if (want.equals(fc.name) || want.equals(fc.label)) {
                                fo.value = fc.name;
                                break;
                            }
                        }
                        if (fo.value == null && !fo.choices.isEmpty()) {
                            fo.value = fo.choices.get(0).name;
                        }
                        continue;
                    }
                    if (fo.type == OC_FORM_OPT_TOKEN
                            || name.contains("otp") || name.contains("token")
                            || name.contains("passcode")
                            || name.contains("secondary")) {
                        fo.value = cfg.optString("otp", "");
                        continue;
                    }
                    if (fo.type == OC_FORM_OPT_PASSWORD) {
                        // First password field = account password, any
                        // further one is treated as the one-time code.
                        fo.value = passwordUsed
                            ? cfg.optString("otp", "")
                            : cfg.optString("password", "");
                        passwordUsed = true;
                        continue;
                    }
                    if (fo.type == OC_FORM_OPT_TEXT) {
                        if (name.contains("user") || name.contains("login")
                                || name.contains("name")) {
                            fo.value = cfg.optString("username", "");
                        } else if (name.contains("group")) {
                            fo.value = group;
                        } else {
                            fo.value = cfg.optString(name, "");
                        }
                        continue;
                    }
                    addLog("auth form: unknown field type=" + fo.type
                        + " name=" + fo.name);
                }
                if (form.error != null && !form.error.isEmpty()) {
                    addLog("auth form error: " + form.error);
                }
                return OC_FORM_RESULT_OK;
            }

            @Override
            public void onProgress(int level, String msg) {
                addLog(msg);
                if (level == PRG_ERR && msg != null && !msg.trim().isEmpty()) {
                    lastError = msg.trim();
                }
            }

            @Override
            public int onValidatePeerCert(String reason) {
                // Called only when normal CA validation already failed.
                String pin = cfg.optString("serverCertPin", "").trim();
                String hash = "";
                try {
                    hash = getPeerCertHash();
                } catch (Throwable ignored) {
                }
                if (!pin.isEmpty() && checkPeerCertHash(pin) == 0) {
                    addLog("peer cert accepted by pin: " + hash);
                    return 0;
                }
                lastError = "گواهی سرور معتبر نشد (" + reason + ")"
                    + (hash.isEmpty() ? ""
                        : "؛ هش گواهی: " + hash
                          + " — اگر به سرور اعتماد داری همین را به‌عنوان"
                          + " serverCertPin وارد کن");
                return -1; // reject; never accept-all
            }

            @Override
            public void onProtectSocket(int fd) {
                // Keep libopenconnect's own sockets out of our TUN.
                try {
                    svc.protect(fd);
                } catch (Throwable t) {
                    addLog("protect(" + fd + ") failed: " + t);
                }
            }

            @Override
            public void onSetupTun() {
                try {
                    setupTun(svc, cfg, this);
                    tunUp = true;
                    state = "tun-up";
                } catch (Throwable t) {
                    lastError = "ساختن TUN نشد: " + t.getMessage();
                    addLog(lastError);
                    cancel();
                }
            }

            @Override
            public void onReconnected() {
                addLog("reconnected");
            }
        };
        lib = l;
        try {
            if (l.setProtocol(protocol) != 0) {
                throw new Exception("OpenConnect: پروتکل ناشناخته: " + protocol
                    + " (anyconnect/gp/pulse/nc/fortinet/f5/array)");
            }
            String caFile = cfg.optString("caFile", "").trim();
            if (!caFile.isEmpty()) {
                l.setCAFile(caFile);
            } else {
                // Android has no GnuTLS system trust store; this is a
                // fallback only — the host should pass the shipped
                // ca-bundle.pem path.
                l.setSystemTrust(true);
                addLog("caFile not given; setSystemTrust(true) fallback");
            }
            String clientCert = cfg.optString("clientCert", "").trim();
            if (!clientCert.isEmpty()) {
                String keyPw = cfg.optString("keyPassword", "");
                if (!keyPw.isEmpty()) l.setKeyPassword(keyPw);
                if (l.setClientCert(clientCert,
                        cfg.optString("clientKey", "").trim()) != 0) {
                    throw new Exception("OpenConnect: گواهی کلاینت خوانده نشد");
                }
            }
            l.setReportedOS(cfg.optString("reportedOS", "android"));
            if (l.parseURL(server) != 0) {
                throw new Exception("OpenConnect: آدرس سرور معتبر نیست: " + server);
            }
            int ret = l.obtainCookie();
            if (ret != 0) {
                throw new Exception("OpenConnect: احراز هویت نشد (ret=" + ret + ")"
                    + (lastError.isEmpty() ? "" : " — " + lastError));
            }
            if (l.makeCSTPConnection() != 0) {
                throw new Exception("OpenConnect: اتصال CSTP نشد"
                    + (lastError.isEmpty() ? "" : " — " + lastError));
            }
            // DTLS is optional; CSTP/TCP carries the tunnel without it.
            if (l.setupDTLS(60) != 0) {
                addLog("DTLS setup failed; continuing over CSTP/TCP only");
            }
            int rc = l.mainloop(300, LibOpenConnect.RECONNECT_INTERVAL_MIN);
            boolean wasUp = tunUp;
            tunUp = false;
            closeTun();
            if (wasUp) {
                state = "disconnected";
                return "OpenConnect قطع شد (mainloop rc=" + rc + ")"
                    + (lastError.isEmpty() ? "" : " — " + lastError);
            }
            state = "error";
            throw new Exception("OpenConnect وصل نشد (mainloop rc=" + rc + ")"
                + (lastError.isEmpty() ? "" : " — " + lastError));
        } catch (Exception e) {
            if (!"tun-up".equals(state)) state = "error";
            tunUp = false;
            closeTun();
            throw e;
        } finally {
            try {
                l.destroy();
            } catch (Throwable ignored) {
            }
            if (lib == l) lib = null;
        }
    }

    /** Build the Android TUN from libopenconnect's IPInfo and hand the
     *  fd to the library. Called from onSetupTun (mainloop thread),
     *  also on reconnect with fresh config. */
    private void setupTun(VpnService svc, JSONObject cfg, LibOpenConnect l)
            throws Exception {
        LibOpenConnect.IPInfo ip = l.getIPInfo();
        if (ip == null) throw new Exception("IPInfo از سرور نیامد");
        VpnService.Builder b = svc.new Builder();
        b.setSession("Joje OpenConnect");
        b.setBlocking(true);
        if (ip.MTU >= 576 && ip.MTU <= 9000) b.setMtu(ip.MTU);

        boolean has4 = ip.addr != null && !ip.addr.isEmpty();
        boolean has6 = ip.addr6 != null && !ip.addr6.isEmpty();
        if (!has4 && !has6) throw new Exception("سرور هیچ آدرس IP نداد");
        if (has4) b.addAddress(ip.addr, prefixFromNetmask(ip.netmask, 32));
        if (has6) b.addAddress(ip.addr6, prefixFromNetmask(ip.netmask6, 128));
        // A family with no address/route would bypass the TUN and leak
        // outside the VPN; blackhole it with a dummy address instead.
        boolean block = cfg.optBoolean("blockUnassignedFamily", true);
        if (block && !has4) {
            b.addAddress("172.16.252.2", 32);
            b.addRoute("0.0.0.0", 0);
        }
        if (block && !has6) {
            b.addAddress("fd00::2", 128);
            b.addRoute("::", 0);
        }

        List<String> includes = new ArrayList<>(ip.splitIncludes);
        if (includes.isEmpty()) {
            if (has4) b.addRoute("0.0.0.0", 0);
            if (has6) b.addRoute("::", 0);
        } else {
            for (String inc : includes) addRouteCidr(b, inc);
        }
        for (String exc : ip.splitExcludes) excludeRouteCidr(b, exc);

        for (String dns : ip.DNS) {
            try {
                InetAddress.getByName(dns); // validate literal
                b.addDnsServer(dns);
            } catch (Exception ignored) {
                addLog("ignoring invalid DNS from server: " + dns);
            }
        }
        if (ip.domain != null && !ip.domain.isEmpty()) {
            try {
                b.addSearchDomain(ip.domain);
            } catch (Exception ignored) {
            }
        }

        ParcelFileDescriptor pfd = b.establish();
        if (pfd == null) {
            throw new Exception("VpnService.Builder.establish() برگشت null"
                + " (مجوز VPN داده نشده یا VPN دیگری فعال است)");
        }
        closeTun();
        tunPfd = pfd;
        int fd = pfd.detachFd(); // ownership passes to libopenconnect
        tunPfd = null;
        if (l.setupTunFD(fd) != 0) {
            throw new Exception("setupTunFD(" + fd + ") خطا داد");
        }
        addLog("TUN up addr=" + ip.addr + " addr6=" + ip.addr6
            + " mtu=" + ip.MTU + " dns=" + ip.DNS
            + " splitIncludes=" + ip.splitIncludes);
    }

    private void closeTun() {
        ParcelFileDescriptor p = tunPfd;
        tunPfd = null;
        if (p != null) {
            try {
                p.close();
            } catch (Exception ignored) {
            }
        }
    }

    /** Netmask may be dotted ("255.255.255.0"), a prefix length ("24"
     *  or "/24"), or null (host route). */
    private static int prefixFromNetmask(String netmask, int max) {
        if (netmask == null || netmask.trim().isEmpty()) return max;
        String m = netmask.trim();
        if (m.startsWith("/")) m = m.substring(1);
        try {
            int p = Integer.parseInt(m);
            return Math.max(0, Math.min(max, p));
        } catch (NumberFormatException ignored) {
        }
        int bits = 0;
        for (String part : m.split("[.:]")) {
            try {
                int v = part.isEmpty() ? 0 : Integer.parseInt(part, 16);
                // Dotted IPv4 parts are decimal; hex only matters for
                // the rare IPv6 netmask form.
                if (m.contains(".")) v = Integer.parseInt(part);
                bits += Integer.bitCount(v & 0xff);
            } catch (NumberFormatException ignored) {
            }
        }
        return Math.max(0, Math.min(max, bits));
    }

    private void addRouteCidr(VpnService.Builder b, String cidr) {
        String[] parts = cidr.trim().split("/", 2);
        String addr = parts[0].trim();
        int max = addr.contains(":") ? 128 : 32;
        int prefix = parts.length > 1
            ? prefixFromNetmask(parts[1].trim(), max) : max;
        try {
            b.addRoute(addr, prefix);
        } catch (Exception e) {
            addLog("ignoring invalid split-include route " + cidr + ": " + e);
        }
    }

    private void excludeRouteCidr(VpnService.Builder b, String cidr) {
        // Builder.excludeRoute(IpPrefix) exists only on API 33+.
        if (Build.VERSION.SDK_INT < 33) {
            addLog("split-exclude ignored on API <33: " + cidr);
            return;
        }
        try {
            String[] parts = cidr.trim().split("/", 2);
            String addr = parts[0].trim();
            int max = addr.contains(":") ? 128 : 32;
            int prefix = parts.length > 1
                ? prefixFromNetmask(parts[1].trim(), max) : max;
            Class<?> ipPrefix = Class.forName("android.net.IpPrefix");
            Object prefixObj = ipPrefix
                .getConstructor(InetAddress.class, int.class)
                .newInstance(InetAddress.getByName(addr), prefix);
            Method m = VpnService.Builder.class
                .getMethod("excludeRoute", ipPrefix);
            m.invoke(b, prefixObj);
        } catch (Throwable t) {
            addLog("split-exclude failed for " + cidr + ": " + t);
        }
    }
}
