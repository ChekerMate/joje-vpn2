package ir.joje.vpn2.core

import android.content.Context

/** Famous cores Joje asked for. Status is honest: only WireGuard ships a real
 *  native core in this APK today. sing-box/OpenVPN are structured and ready
 *  for their AARs (see CORES.md) and report "not bundled" instead of faking. */
enum class CoreType(val fa: String, val desc: String, val bundled: Boolean) {
    SING_BOX("sing-box", "VLESS/REALITY، Trojan، Hysteria2، Shadowsocks — روش اصلی ما (BPB)", false),
    WIREGUARD("WireGuard", "سریع و ساده؛ خامش راحت شناسایی می‌شود", true),
    OPENVPN("OpenVPN", "قدیمی و مطمئن؛ فایل .ovpn", false),
    SSH("SSH", "تونل SSH با سرور خودت، SOCKS5 داخلی", true),
    AMNEZIAWG("AmneziaWG", "WireGuard مبهم‌شده (Jc/S/H/I)؛ ماژول دانلودی، کانفیگ .conf خودت", false),
    FIREFOX("فایرفاکس VPN", "حساب فایرفاکس، ۵۰ گیگ ماهانه (arman-vpn-client، GPLv3)", false),
}

enum class CoreState { STOPPED, STARTING, RUNNING, ERROR, NOT_BUNDLED }

interface VpnCore {
    val type: CoreType
    val state: CoreState
    /** @return human-readable (Persian) result; never claims success it did not achieve. */
    suspend fun start(context: Context, profile: Profile): String
    suspend fun stop(context: Context): String
}

data class Profile(
    val name: String,
    val core: CoreType,
    /** Raw config text: share-link, sing-box JSON, WireGuard .conf, or .ovpn. */
    val raw: String,
)
