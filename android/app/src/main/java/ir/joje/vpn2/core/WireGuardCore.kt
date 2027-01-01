package ir.joje.vpn2.core

import android.content.Context
import com.wireguard.android.backend.Backend
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import java.io.BufferedReader
import java.io.StringReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * REAL WireGuard core via official com.wireguard.android:tunnel (GoBackend).
 * v0.5.0 fixes after Joje's report «وصل میشه ولی هیچی باز نمیشه»:
 *  - MTU forced to 1280 (Iran ISPs / PPPoE often blackhole 1420-byte WG).
 *  - DNS guaranteed (adds 1.1.1.1 if the conf has none).
 *  - IPv6 AllowedIPs dropped when the interface has no IPv6 address
 *    (otherwise v6 traffic can blackhole on some ROMs).
 *  - setState() result checked; then handshake verified via statistics:
 *    if 0 bytes received after ~6s we say so honestly in Persian
 *    (plain WireGuard UDP is commonly filtered in Iran) instead of
 *    claiming «وصل شد» while nothing opens.
 * Needs VpnService consent first (MainActivity requests it).
 */
class WireGuardCore : VpnCore {
    override val type = CoreType.WIREGUARD
    override var state: CoreState = CoreState.STOPPED
        private set
    private var backend: Backend? = null
    private var tunnel: Tunnel? = null

    companion object {
        /** Pure text transform, unit-testable with a dummy conf. */
        fun prepareConf(raw: String): String {
            val hasV6Addr = Regex("(?im)^\\s*Address\\s*=.*:").containsMatchIn(raw)
            val out = StringBuilder()
            var section = ""
            var sawMtu = false; var sawDns = false
            for (line in raw.lines()) {
                val t = line.trim()
                if (t.startsWith("[") && t.endsWith("]")) {
                    if (section.equals("Interface", true)) {
                        if (!sawMtu) out.append("MTU = 1280\n")
                        if (!sawDns) out.append("DNS = 1.1.1.1\n")
                    }
                    section = t.trim('[', ']')
                    out.append(line).append('\n'); continue
                }
                when {
                    section.equals("Interface", true) && t.startsWith("MTU", true) -> {
                        sawMtu = true; out.append("MTU = 1280\n")
                    }
                    section.equals("Interface", true) && t.startsWith("DNS", true) -> {
                        sawDns = true; out.append(line).append('\n')
                    }
                    section.equals("Peer", true) && t.startsWith("AllowedIPs", true) && !hasV6Addr -> {
                        val v = t.substringAfter('=').split(',')
                            .map { it.trim() }.filter { it.isNotEmpty() && !it.contains(':') }
                        out.append("AllowedIPs = ")
                            .append(if (v.isEmpty()) "0.0.0.0/0" else v.joinToString(", "))
                            .append('\n')
                    }
                    else -> out.append(line).append('\n')
                }
            }
            if (section.equals("Interface", true)) {
                if (!sawMtu) out.append("MTU = 1280\n")
                if (!sawDns) out.append("DNS = 1.1.1.1\n")
            }
            return out.toString()
        }
    }

    override suspend fun start(context: Context, profile: Profile): String =
        withContext(Dispatchers.IO) {
            try {
                state = CoreState.STARTING
                DiagLog.log("WireGuard: شروع اتصال «${profile.name}» (MTU=1280)")
                val prepared = prepareConf(profile.raw)
                val config = try {
                    Config.parse(BufferedReader(StringReader(prepared)))
                } catch (e: Exception) {
                    state = CoreState.ERROR
                    val m = "کانفیگ WireGuard خوانده نشد: ${DiagLog.safe(e.message)}"
                    DiagLog.error(m); return@withContext m
                }
                val be = backend ?: GoBackend(context.applicationContext).also { backend = it }
                // Fresh tunnel object each start; bring any old one down first.
                tunnel?.let { runCatching { be.setState(it, Tunnel.State.DOWN, null) } }
                val t = object : Tunnel {
                    override fun getName() = "jojevpn"
                    override fun onStateChange(newState: Tunnel.State) {
                        DiagLog.log("WireGuard: وضعیت تونل = $newState")
                    }
                }
                tunnel = t
                val result = be.setState(t, Tunnel.State.UP, config)
                DiagLog.log("WireGuard: setState(UP) -> $result")
                if (result != Tunnel.State.UP) {
                    state = CoreState.ERROR
                    val m = "WireGuard بالا نیامد (وضعیت: $result). اجازه VPN یا VPN دیگری که فعال است را چک کن."
                    DiagLog.error(m); return@withContext m
                }
                // Handshake check: sent bytes with 0 received = UDP filtered.
                var rx = 0L; var tx = 0L
                for (i in 1..6) {
                    delay(1000)
                    val st = runCatching { be.getStatistics(t) }.getOrNull()
                    if (st != null) { rx = st.totalRx(); tx = st.totalTx() }
                    if (rx > 0) break
                }
                DiagLog.log("WireGuard: بعد از انتظار rx=$rx tx=$tx")
                if (rx > 0) {
                    state = CoreState.RUNNING
                    "WireGuard وصل شد ✅ (handshake تأیید شد، $rx بایت دریافت)"
                } else {
                    // Tunnel is up but server never answered. Keep it up so
                    // Joje can test, but tell the truth.
                    state = CoreState.RUNNING
                    val m = "⚠️ تونل WireGuard بالا آمد ولی سرور جواب نداد (دریافت ۰ بایت، ارسال $tx). " +
                        "یعنی UDP وایرگارد روی خطت فیلتر/بسته است — پروتون خام در ایران معمولاً همین‌طور می‌شود. " +
                        "راه درست: BPB با sing-box (لینک اشتراک را در پروفایل بچسبان) یا Stealth. " +
                        "اگر سایتی باز نشد قطعش کن تا اینترنتت برگردد."
                    DiagLog.error(m); m
                }
            } catch (e: Exception) {
                state = CoreState.ERROR
                val m = "WireGuard وصل نشد: ${DiagLog.safe(e.message ?: e.javaClass.simpleName)}"
                DiagLog.error(m); m
            }
        }

    override suspend fun stop(context: Context): String = withContext(Dispatchers.IO) {
        try {
            val be = backend; val t = tunnel
            if (be != null && t != null) be.setState(t, Tunnel.State.DOWN, null)
            state = CoreState.STOPPED
            DiagLog.log("WireGuard: قطع شد")
            "WireGuard قطع شد"
        } catch (e: Exception) {
            val m = "قطع کردن خطا داد: ${DiagLog.safe(e.message)}"
            DiagLog.error(m); m
        }
    }
}
