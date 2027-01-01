package ir.joje.module.strongswan;

/**
 * Entry point of the downloadable strongSwan module
 * (strongswan-arm64.zip) — SKELETON, NOT CONNECTING.
 *
 * What CI actually builds and ships in the zip: the real upstream
 * native libraries (libstrongswan/libcharon/libipsec/libandroidbridge
 * + BYOD libs) from strongSwan tag android-2.7.0 (strongSwan 6.2.0,
 * GPL-2.0-or-later), built with upstream's own route
 * (src/frontends/android: openssl/build.sh for static libcrypto,
 * then ndk-build over app/src/main/jni/Android.mk), plus this dex.
 *
 * Why it cannot connect yet: strongSwan has no embeddable library /
 * AAR. The Android frontend is a whole app (97 Java files); the
 * native bridge is JNI-bound to its own
 * org.strongswan.android.logic.CharonVpnService (1,421 lines) and
 * CharonVpnService$BuilderAdapter — JNI_OnLoad in libandroidbridge
 * FindClass()es those exact classes, and initializeCharon() /
 * initiate(config) are native methods of that class, fed by its
 * VpnProfile / certificate-store machinery. Loading
 * libandroidbridge.so from this wrapper would fail/crash on the
 * missing classes, so this skeleton deliberately does NOT load it.
 *
 * A real module needs one of:
 *  (a) vendoring/adapting the upstream Java frontend (GPL-2.0-or-
 *      later, compatible with this app) behind a host VpnService
 *      subclass in :engine_strongswan, with profile fields
 *      (server, EAP username/password or client cert, CA cert —
 *      server identity must match the cert SAN) supplied by the
 *      host UI; or
 *  (b) writing a minimal CharonVpnService + BuilderAdapter with the
 *      exact upstream package/class/method signatures the JNI layer
 *      expects, plus the config-string generation initiate() needs.
 * Either way strongSwan owns the TUN (like OpenConnect/OpenVPN3);
 * it has no SOCKS mode and cannot run behind sing-box's TUN.
 *
 * Until then start()/startVpn() throw an explicit Persian error.
 * Never a fake connect.
 */
public class StrongSwanModule {

    public StrongSwanModule() {
    }

    public int start(String arg) throws Exception {
        throw new Exception(notConnecting());
    }

    /** Future TUN-owner entry (host VpnService), same honest error. */
    public String startVpn(Object vpnService, String argJson) throws Exception {
        throw new Exception(notConnecting());
    }

    public void stop() {
        // Nothing was started; safe no-op.
    }

    public String version() {
        return "strongswan android-2.7.0 (6.2.0) native libs built in CI;"
            + " module 0.1.0 SKELETON — not connecting";
    }

    public String state() {
        return "not-connecting";
    }

    public boolean isTunUp() {
        return false;
    }

    public String lastError() {
        return notConnecting();
    }

    private static String notConnecting() {
        return "strongSwan هنوز وصل نمی‌شود: فقط کتابخانه‌های بومی بالادستی"
            + " در CI ساخته شده‌اند و لایه جاوای CharonVpnService (مالک TUN)"
            + " هنوز به ماژول وصل نشده. برای IKEv2 فعلاً از اپ رسمی"
            + " strongSwan استفاده کن.";
    }
}
