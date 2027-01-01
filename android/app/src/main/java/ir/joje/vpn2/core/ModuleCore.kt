package ir.joje.vpn2.core

import android.content.Context
import android.content.Intent
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Downloaded-module engine (Xray / WARP): module runs in :engine process
 * exposing local SOCKS5; sing-box owns TUN and outbounds to that SOCKS5.
 * Xray arg = Xray JSON (PattNG fm/cs/fp passed through); WARP arg = config dir.
 */
object ModuleCore {
    suspend fun start(context: Context, moduleId: String, link: String? = null): String =
        withContext(Dispatchers.IO) {
            val m = Modules.catalog.first { it.id == moduleId }
            if (!Modules.installed(context, m))
                return@withContext "ماژول ${m.fa} نصب نیست؛ از تب موتورها دانلودش کن (${m.sizeMb} مگ)"
            val arg = when (moduleId) {
                "xray" -> try { XrayConfig.build(link ?: return@withContext "کانفیگ Xray انتخاب نشده") }
                    catch (e: Exception) { return@withContext "کانفیگ Xray خراب است: ${e.message}" }
                "warp" -> File(context.filesDir, "warp").apply { mkdirs() }.absolutePath
                "amneziawg" -> link?.takeIf { it.contains("[Interface]") }
                    ?: return@withContext "کانفیگ AmneziaWG (.conf) انتخاب نشده"
                // Tor arg = working dir; link may carry a mode suffix
                // ("direct" / "obfs4:<bridge line>"), default Snowflake.
                "tor" -> File(context.filesDir, "tor").apply { mkdirs() }.absolutePath +
                    (link?.takeIf { it.isNotBlank() }?.let { "|$it" } ?: "")
                // DNS arg = config JSON built by the setup screen
                // (engine/domain/key-or-pubkey/resolvers, own server).
                "dns" -> link?.takeIf { it.contains("\"engine\"") }
                    ?: return@withContext "اول در تب موتورها سرور DNS خودت را تنظیم کن"
                // Firefox/Arman arg = data dir (account/session stay there,
                // app-private). Sign-in happens in the core's loopback
                // dashboard; if not signed in the module errors with the
                // dashboard URL and stays running for sign-in.
                "firefox" -> File(context.filesDir, "firefox").apply { mkdirs() }.absolutePath
                "mihomo" -> link?.takeIf { it.contains("proxies:") || it.contains("proxy-providers:") }
                    ?: return@withContext "کانفیگ Clash (YAML) انتخاب نشده"
                "psiphon" -> {
                    val f = File(context.filesDir, "psiphon/sponsor.json")
                    if (!f.exists()) return@withContext "اول کانفیگ اسپانسر Psiphon را وارد کن؛ بدون آن وصل نمی‌شود (sponsor@psiphon.ca)"
                    f.absolutePath + "|10816|110"
                }
                else -> return@withContext "ماژول ناشناخته"
            }
            val statusFile = File(context.filesDir, "engine-$moduleId.status")
            statusFile.delete()
            context.startService(Intent(context, serviceClass(moduleId)).apply {
                action = EngineService.ACTION_START
                putExtra(EngineService.EXTRA_MODULE, moduleId)
                putExtra(EngineService.EXTRA_ARG, arg)
            })
            var port = -1
            // Tor bootstrap over Snowflake can take ~2 minutes on a
            // filtered line; other modules come up in seconds.
            repeat(if (moduleId == "tor" || moduleId == "dns" || moduleId == "firefox" || moduleId == "mihomo" || moduleId == "psiphon") 700 else 150) {
                if (statusFile.exists()) {
                    val s = statusFile.readText().trim()
                    if (s.startsWith("OK:")) { port = s.removePrefix("OK:").toIntOrNull() ?: -1; return@repeat }
                    if (s.startsWith("SIGNIN:")) return@withContext s
                    if (s.startsWith("ERR:")) return@withContext "موتور ${m.fa} خطا داد: ${s.removePrefix("ERR:")}"
                }
                delay(200)
            }
            if (port <= 0) return@withContext "موتور ${m.fa} بالا نیامد؛ لاگ را ببین"
            // TUN via sing-box -> engine SOCKS5
            JojeVpnService.lastStatus = ""
            context.startService(Intent(context, JojeVpnService::class.java).apply {
                action = JojeVpnService.ACTION_START_SINGBOX
                putExtra(JojeVpnService.EXTRA_CONFIG, XrayConfig.singBoxSocksConfig(port))
            })
            repeat(50) {
                if (JojeVpnService.lastStatus.isNotEmpty()) {
                    val s = JojeVpnService.lastStatus
                    return@withContext if (s.contains("✅")) "${m.fa} وصل شد ✅" else s
                }
                delay(200)
            }
            "${m.fa} در حال اتصال است…"
        }

    /** TUN-owner engines (OpenVPN3/OpenConnect): own VpnService, no SOCKS. */
    suspend fun startTunOwner(context: Context, moduleId: String, arg: String): String =
        withContext(Dispatchers.IO) {
            val m = Modules.catalog.first { it.id == moduleId }
            if (!Modules.installed(context, m))
                return@withContext "ماژول ${m.fa} نصب نیست؛ از تب موتورها دانلودش کن (${m.sizeMb} مگ)"
            val statusFile = File(context.filesDir, "engine-$moduleId.status")
            statusFile.delete()
            val cls = if (moduleId == "openvpn") OpenVpnVpnService::class.java
                      else OpenConnectVpnService::class.java
            context.startService(Intent(context, cls).apply {
                action = EngineService.ACTION_START
                putExtra(EngineService.EXTRA_MODULE, moduleId)
                putExtra(EngineService.EXTRA_ARG, arg)
            })
            repeat(700) {
                if (statusFile.exists()) {
                    val s = statusFile.readText().trim()
                    if (s.startsWith("OK:")) return@withContext "${m.fa} وصل شد ✅"
                    if (s.startsWith("ERR:")) return@withContext "موتور ${m.fa} خطا داد: ${s.removePrefix("ERR:")}"
                    if (s.startsWith("DONE:")) return@withContext "${m.fa} قطع شد: ${s.removePrefix("DONE:")}"
                }
                delay(200)
            }
            "${m.fa} بالا نیامد؛ لاگ را ببین"
        }

    fun stopTunOwners(context: Context) {
        for (cls in listOf(OpenVpnVpnService::class.java, OpenConnectVpnService::class.java))
            context.startService(Intent(context, cls).apply { action = EngineService.ACTION_STOP })
    }

    /**
     * thefeed is NOT a VPN: it starts the DNS feed client in its own
     * process and returns its local web UI URL (public configs built in,
     * own config importable in the UI). No TUN is started.
     */
    suspend fun startFeed(context: Context): String = withContext(Dispatchers.IO) {
        val m = Modules.catalog.first { it.id == "thefeed" }
        if (!Modules.installed(context, m))
            return@withContext "ماژول thefeed نصب نیست؛ از تب موتورها دانلودش کن (${m.sizeMb} مگ)"
        val arg = File(context.filesDir, "thefeed").apply { mkdirs() }.absolutePath
        val statusFile = File(context.filesDir, "engine-thefeed.status")
        statusFile.delete()
        context.startService(Intent(context, EngineServiceThefeed::class.java).apply {
            action = EngineService.ACTION_START
            putExtra(EngineService.EXTRA_MODULE, "thefeed")
            putExtra(EngineService.EXTRA_ARG, arg)
        })
        repeat(150) {
            if (statusFile.exists()) {
                val s = statusFile.readText().trim()
                if (s.startsWith("OK:")) {
                    val port = s.removePrefix("OK:").toIntOrNull() ?: -1
                    if (port > 0) return@withContext "FEED:$port"
                }
                if (s.startsWith("ERR:"))
                    return@withContext "thefeed خطا داد: ${s.removePrefix("ERR:")}"
            }
            delay(200)
        }
        "thefeed بالا نیامد؛ لاگ را ببین"
    }

    /** Each module runs in its own process (own Go runtime). */
    fun serviceClass(moduleId: String): Class<*> = when (moduleId) {
        "xray" -> EngineServiceXray::class.java
        "warp" -> EngineServiceWarp::class.java
        "amneziawg" -> EngineServiceAmneziaWg::class.java
        "tor" -> EngineServiceTor::class.java
        "dns" -> EngineServiceDns::class.java
        "firefox" -> EngineServiceFirefox::class.java
        "thefeed" -> EngineServiceThefeed::class.java
        "mihomo" -> EngineServiceMihomo::class.java
        "psiphon" -> EngineServicePsiphon::class.java
        "strongswan" -> EngineServiceStrongSwan::class.java
        else -> EngineService::class.java
    }

    fun stop(context: Context) {
        for (id in listOf("xray", "warp", "amneziawg", "tor", "dns", "firefox", "thefeed", "mihomo", "psiphon", "strongswan")) {
            context.startService(Intent(context, serviceClass(id)).apply {
                action = EngineService.ACTION_STOP
            })
        }
    }
}
