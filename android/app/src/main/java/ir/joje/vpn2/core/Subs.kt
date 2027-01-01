package ir.joje.vpn2.core

import android.content.Context
import java.io.File

/** Built-in default subscriptions: fetched at runtime (never hardcoded configs,
 *  they go stale hourly), cached on device, refreshed hourly / on open.
 *  Scout pings on Joje's own line and ranks; connect = best + auto fallback. */
object Subs {
    data class Builtin(val name: String, val url: String, val note: String)
    val builtins = listOf(
        Builtin("xsparvin", "https://raw.githubusercontent.com/xsparvin/xsparvin-config/main/configs.txt",
            "۱۲ کانفیگ تست‌شده از داخل ایران، واریانت PattNG"),
        Builtin("0xRadikal ایران", "https://raw.githubusercontent.com/0xRadikal/Free-v2ray-Configs/refs/heads/main/iran/configs.txt",
            "کانفیگ‌های تست‌شده از شبکه‌های ایران، آپدیت ساعتی"),
        Builtin("IwanaVeePN", "https://raw.githubusercontent.com/Iwanian/Sub/main/IwanaVeePN.txt",
            "کانفیگ‌های HTTP-proxy روی TLS"),
    )
    private fun cacheFile(ctx: Context, b: Builtin) =
        File(ctx.filesDir, "sub-${b.name.hashCode()}.txt")

    /** Blocking; IO dispatcher. Returns links (fresh or cached). */
    fun fetch(ctx: Context, b: Builtin, force: Boolean = false): List<String> {
        val f = cacheFile(ctx, b)
        val fresh = f.exists() && System.currentTimeMillis() - f.lastModified() < 3600_000
        if (!force && fresh) return ConfigParser.expandSubscription(f.readText())
        return try {
            val r = ConfigParser.fetchSubscription(b.url)
            if (r.links.isNotEmpty()) f.writeText(r.links.joinToString("\n"))
            r.links.ifEmpty { if (f.exists()) ConfigParser.expandSubscription(f.readText()) else emptyList() }
        } catch (e: Exception) {
            DiagLog.log("sub ${b.name} fetch failed: ${DiagLog.safe(e.message)}")
            if (f.exists()) ConfigParser.expandSubscription(f.readText()) else emptyList()
        }
    }

    data class Ranked(val link: String, val name: String, val ms: Long?, val sub: String)

    /** Blocking; fetch + ping ONE builtin sub, ranked fastest first. */
    fun scoutOne(ctx: Context, b: Builtin, force: Boolean = false,
                 limit: Int = 60): List<Ranked> {
        val out = mutableListOf<Ranked>()
        for (link in fetch(ctx, b, force).take(limit)) {
            val hp = Scout.hostPortOf(link) ?: continue
            val r = Scout.test(ConfigParser.nameOf(link), hp.first, hp.second, 3000)
            out += Ranked(link, r.label, r.ms, b.name)
        }
        return out.sortedWith(compareBy { it.ms ?: Long.MAX_VALUE })
    }

    /** Blocking; ping all links (TCP) ranked fastest first. */
    fun scoutAll(ctx: Context, force: Boolean = false, limitPerSub: Int = 60): List<Ranked> =
        builtins.flatMap { scoutOne(ctx, it, force, limitPerSub) }
            .sortedWith(compareBy { it.ms ?: Long.MAX_VALUE })
}

/** PattNG anti-DPI params (fm/cs/fp=unsafe/dialMode) only Xray understands;
 *  parser preserves them so the Xray stage can pass them through. */
object Pattng {
    fun paramsOf(link: String): Map<String, String> {
        val q = link.substringAfter('?', "").substringBefore('#')
        if (q.isEmpty()) return emptyMap()
        return q.split('&').mapNotNull {
            val kv = it.split('=', limit = 2)
            if (kv.size == 2 && kv[0] in setOf("fm", "cs", "fp", "dialMode"))
                kv[0] to java.net.URLDecoder.decode(kv[1], "UTF-8") else null
        }.toMap()
    }
    fun needsXray(link: String): Boolean {
        val p = paramsOf(link)
        return p.containsKey("fm") || p.containsKey("cs") || p["fp"] == "unsafe" || p.containsKey("dialMode")
    }
}
