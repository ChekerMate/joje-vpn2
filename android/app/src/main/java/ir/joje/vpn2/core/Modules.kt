package ir.joje.vpn2.core

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Downloadable engine modules: heavy cores ship as on-demand modules from
 * GitHub Releases of ChekerMate/joje-vpn2 (tag modules-v1), hash-verified,
 * loaded per-engine in isolated process exposing local SOCKS5 to sing-box TUN.
 * Keeps base APK sane; total with all modules can exceed 150MB — user chooses.
 */
object Modules {
    data class Module(val id: String, val fa: String, val file: String,
                      val sizeMb: Int, val sha256: String = "", val note: String = "")
    const val BASE = "https://github.com/ChekerMate/joje-vpn2/releases/download/modules-v1/"
    val catalog = listOf(
        Module("xray", "Xray (PattNG)", "xray-arm64.zip", 12,
            sha256 = "aa27aff661122d121dafb19e4a7313f0f50ac644052ddd404e28c31b225f89ca",
            note = "fm/cs/fp ضد DPI"),
        Module("mihomo", "mihomo / Clash.Meta", "mihomo-arm64.zip", 17, sha256 = "4fb23fc4c1a3414fc55c9c42c1c685e1caead829e77ae15bc57608abc0b1c89b", note = "کانفیگ Clash YAML خودت؛ SOCKS محلی، TUN با sing-box"),
        Module("warp", "WARP / MASQUE", "warp-arm64.zip", 5, sha256 = "3491da0161e1c25f405b4732c7185839687c5847ccdeed81d866d02ba3dcd218", note = "ثبت رایگان WARP، بدون انتخاب کشور"),
        Module("amneziawg", "AmneziaWG", "amneziawg-arm64.zip", 2,
            sha256 = "6586104d598fe4be41541e40fcac3f06d00e838d6dbd5c00ba56029604a74188",
            note = "کانفیگ .conf با Jc/S/H/I؛ handshake واقعی بررسی می‌شود"),
        Module("psiphon", "Psiphon (نیازمند اسپانسر)", "psiphon-arm64.zip", 15, sha256 = "721b375c832f2eadab4b37322d53ec2a08d2c90805eef2c52dab69698b23c2e2", note = "فقط با کانفیگ صادرشده از تیم Psiphon؛ فعلاً اپ رسمی‌اش را نصب کن"),
        Module("tor", "Tor + Snowflake", "tor-arm64.zip", 12,
            sha256 = "0bd9900965733d9afe2ac1cb4d263fc3862359aa6d0a990ab30a106f83db56ce",
            note = "بریج Snowflake داخلی؛ کند، بوت‌استرپ تا ۲ دقیقه"),
        Module("firefox", "Firefox / Arman", "firefox-arm64.zip", 6,
            sha256 = "8ac90e59f73ed96774250c9c7af3df60e4f4087baa7fa68ceedf2eaecf3a9244",
            note = "ورود با اکانت فایرفاکس خودت؛ ۵۰ گیگ/ماه، فقط پورت‌های وب"),
        Module("dns", "DNS ملی: Master/Vay/dnstt", "dns-arm64.zip", 5,
            sha256 = "70c22915ddee901c89c91983455f8f883d6361db5945b2ebacd2d7c5746d0721",
            note = "سرور و دامنه خودت لازم دارد (UDP/53)"),
        Module("thefeed", "thefeed (نت ملی)", "thefeed-arm64.zip", 8,
            sha256 = "166845023fa91992dd0dcd9992d92e85bd0ef74977e37d63e831f4a14b1994ef",
            note = "تلگرام و خبر فقط با DNS؛ کانفیگ عمومی داخلی، VPN نیست"),
        Module("openvpn", "OpenVPN3", "openvpn-arm64.zip", 3, sha256 = "26e2aa2622b61073dbed922af3d6cec8564b056d4afbd8968749d32086140a6f", note = "فایل .ovpn خودت؛ مالک TUN است و sing-box را دور می‌زند"),
        Module("openconnect", "OpenConnect (AnyConnect/GP/Pulse)", "openconnect-arm64.zip", 4, sha256 = "d577d66f4788484c551a5dd3b5609a8bd128a716546e5b6e2b7a641bb01a4a6f", note = "مالک TUN؛ سرور و اکانت خودت لازم دارد؛ SAML ندارد؛ روی سرور واقعی تست نشده"),
        Module("strongswan", "IKEv2 strongSwan", "strongswan-arm64.zip", 12, sha256 = "b2356af049f5dffb49cda445d34fa0c94a5673a6c020f7a5574d0337e9c95c34", note = "⚠️ هنوز وصل نمی‌شود؛ فقط کتابخانه بومی ساخته شده — برای IKEv2 از اپ رسمی strongSwan استفاده کن"),
        // NaiveProxy is NOT a module: it is bundled in sing-box libbox
        // (with_naive_outbound, verified in CI) — naive:// links just work.
    )
    fun dir(ctx: Context) = File(ctx.filesDir, "modules").apply { mkdirs() }
    fun installed(ctx: Context, m: Module) = File(dir(ctx), m.file).exists()

    /** Blocking; IO. Downloads + verifies sha256 when known. */
    fun download(ctx: Context, m: Module, onProgress: (Float) -> Unit): String {
        val out = File(dir(ctx), m.file)
        var url = BASE + m.file; var hops = 0
        while (true) {
            val c = URL(url).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", "JojeVPN2")
            c.connectTimeout = 15000; c.readTimeout = 60000
            if (c.responseCode in 301..308 && hops++ < 5) {
                url = c.getHeaderField("Location") ?: return "ریدایرکت خراب"; continue
            }
            if (c.responseCode != 200) return "ماژول هنوز منتشر نشده (HTTP ${c.responseCode})"
            val total = c.contentLengthLong
            c.inputStream.use { input -> out.outputStream().use { o ->
                val buf = ByteArray(64 * 1024); var done = 0L
                while (true) { val n = input.read(buf); if (n < 0) break
                    o.write(buf, 0, n); done += n
                    onProgress(if (total > 0) done.toFloat() / total else -1f) }
            } }
            break
        }
        if (m.sha256.isNotEmpty()) {
            val digest = MessageDigest.getInstance("SHA-256")
            out.inputStream().use { val b = ByteArray(64 * 1024)
                while (true) { val n = it.read(b); if (n < 0) break; digest.update(b, 0, n) } }
            val hex = digest.digest().joinToString("") { "%02x".format(it) }
            if (hex != m.sha256) { out.delete(); return "هش ماژول درست نیست، حذف شد ❌" }
        }
        return "ماژول ${m.fa} نصب شد ✅"
    }
}
