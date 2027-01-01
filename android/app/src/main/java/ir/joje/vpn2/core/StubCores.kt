package ir.joje.vpn2.core

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * sing-box core (Phase 1A): config generation is real; when libbox.aar is
 * bundled (CI gomobile build) it connects in-app via LibboxBridge +
 * JojeVpnService (prepare -> TUN fd + protect). Without the AAR it says so
 * honestly and the config still works in Karing. Never fakes a tunnel.
 */
class SingBoxCore : VpnCore {
    override val type = CoreType.SING_BOX
    override var state: CoreState = CoreState.STOPPED
        private set

    override suspend fun start(context: Context, profile: Profile): String =
        withContext(Dispatchers.IO) {
            val config = try {
                if (profile.raw.trim().startsWith("{")) profile.raw
                else ConfigParser.singBoxConfig(profile.raw)
            } catch (e: Exception) {
                state = CoreState.ERROR
                return@withContext "کانفیگ sing-box خراب است: ${e.message}"
            }
            if (!LibboxBridge.isBundled()) {
                state = CoreState.NOT_BUNDLED
                return@withContext "کانفیگ sing-box ساخته و بررسی شد ✅ ولی هسته بومی libbox در این APK نیست " +
                    "(بیلد CI با gomobile اضافه‌اش می‌کند)؛ فعلاً همین کانفیگ در Karing کار می‌کند."
            }
            state = CoreState.STARTING
            JojeVpnService.lastStatus = ""
            context.startService(Intent(context, JojeVpnService::class.java).apply {
                action = JojeVpnService.ACTION_START_SINGBOX
                putExtra(JojeVpnService.EXTRA_CONFIG, config)
            })
            // Wait briefly for the service thread to report.
            repeat(50) {
                if (JojeVpnService.lastStatus.isNotEmpty()) {
                    val s = JojeVpnService.lastStatus
                    state = if (s.contains("✅")) CoreState.RUNNING else CoreState.ERROR
                    return@withContext s
                }
                delay(200)
            }
            state = CoreState.STARTING
            "sing-box در حال اتصال است… (اگر وصل نشد، لاگ/کانفیگ را بررسی کن)"
        }

    override suspend fun stop(context: Context): String {
        context.startService(Intent(context, JojeVpnService::class.java).apply {
            action = JojeVpnService.ACTION_STOP
        })
        state = CoreState.STOPPED
        return "sing-box قطع شد"
    }
}

/**
 * OpenVPN core (Phase 1B): deep .ovpn validation is real; native core
 * (openvpn3 MPL-2.0 / ics-openvpn GPLv2, as in MLM) is detected via
 * OpenVpnBridge when its AAR is vendored by CI. Never fakes a tunnel.
 */
class OpenVpnCore : VpnCore {
    override val type = CoreType.OPENVPN
    override var state: CoreState = CoreState.STOPPED
        private set

    override suspend fun start(context: Context, profile: Profile): String {
        val v = OpenVpnBridge.validate(profile.raw)
        if (!v.ok) {
            state = CoreState.ERROR
            return "فایل .ovpn مشکل دارد: ${v.problems.joinToString("، ")}"
        }
        val entry = OpenVpnBridge.bundledEntryPoint()
        return if (entry == null) {
            state = CoreState.NOT_BUNDLED
            "پروفایل OpenVPN معتبر است ✅ (${v.summary}) ولی هسته بومی OpenVPN در این APK نیست؛ " +
                "بیلد CI اضافه‌اش می‌کند. (CORES.md)"
        } else {
            state = CoreState.ERROR
            "هسته OpenVPN پیدا شد ($entry) ولی سیم‌کشی سرویسش قدم بعدی است؛ اتصال جعلی نمی‌سازم."
        }
    }

    override suspend fun stop(context: Context): String = "OpenVPN در حال اجرا نیست"
}

/**
 * Firefox VPN engine (armanlife/arman-vpn-client, GPLv3, unofficial Mozilla
 * IP Protection): Go core signs in to Firefox Accounts, gets a Guardian
 * ProxyPass, serves local SOCKS5 (127.0.0.1:10810) via Fastly H2/H3;
 * TCP ports 80/443/8080/8443 only, 50GB/mo per account.
 * Embedding = gomobile bind core/mobile -> core.aar (their Android app does
 * exactly this, plus hev-socks5-tunnel for TUN; we would TUN via sing-box
 * socks outbound instead). That AAR (gVisor+QUIC+uTLS) adds ~15-25MB arm64,
 * so it is NOT in v0.5.0: this core detects it by reflection and, until CI
 * builds it, reports honestly instead of faking a connection.
 * Sign-in is Joje's own, in the core dashboard (loopback WebView) — we never
 * see or copy his Firefox credentials.
 */
class FirefoxCore : VpnCore {
    override val type = CoreType.FIREFOX
    override var state: CoreState = CoreState.STOPPED
        private set

    companion object {
        fun isBundled(): Boolean = try {
            Class.forName("mobile.Mobile"); true
        } catch (e: Throwable) { false }
        const val NEXT_STEP =
            "قدم بعدی: CI هسته Go فایرفاکس (arman-vpn-client، GPLv3) را با gomobile به core.aar تبدیل می‌کند " +
            "(حدود ۱۵ تا ۲۵ مگ به APK اضافه می‌شود)، بعد ورود حساب فایرفاکس داخل برنامه (داشبورد محلی هسته) و " +
            "اتصال TUN از راه sing-box به SOCKS محلی هسته فعال می‌شود."
    }

    override suspend fun start(context: Context, profile: Profile): String {
        if (!isBundled()) {
            state = CoreState.NOT_BUNDLED
            val m = "🦊 فایرفاکس VPN: کارت و ورود حساب آماده است ولی هسته Go هنوز داخل این APK نیست — اتصال جعلی نمی‌سازم. $NEXT_STEP"
            DiagLog.error(m); return m
        }
        return try {
            val cls = Class.forName("mobile.Mobile")
            val dir = java.io.File(context.filesDir, "firefox-core").apply { mkdirs() }
            cls.getMethod("start", String::class.java, java.lang.Boolean.TYPE)
                .invoke(null, dir.absolutePath, true)
            cls.getMethod("connect").invoke(null)
            state = CoreState.STARTING
            DiagLog.log("Firefox: هسته شروع شد، داشبورد=${cls.getMethod("dashboardAddress").invoke(null)}")
            "🦊 هسته فایرفاکس شروع شد؛ از صفحه موتورها وارد حسابت شو، بعد دوباره وصل شو."
        } catch (e: Throwable) {
            state = CoreState.ERROR
            val cause = generateSequence(e) { it.cause }.last()
            val m = "فایرفاکس وصل نشد: ${DiagLog.safe(cause.message)}"
            DiagLog.error(m); m
        }
    }

    override suspend fun stop(context: Context): String {
        if (isBundled()) runCatching {
            Class.forName("mobile.Mobile").getMethod("setOn", java.lang.Boolean.TYPE).invoke(null, false)
        }
        state = CoreState.STOPPED
        return "فایرفاکس قطع شد"
    }
}
