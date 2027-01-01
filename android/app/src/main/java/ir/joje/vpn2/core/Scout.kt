package ir.joje.vpn2.core

import java.net.InetSocketAddress
import java.net.Socket

/**
 * Original "scout": TCP-connect latency test for many configs / clean IPs on
 * the user's own line, ranked fastest first. Inspired by multi-engine scout /
 * clean-IP scanner concepts; no third-party code copied.
 */
object Scout {
    data class Result(val label: String, val host: String, val port: Int, val ms: Long?)

    fun hostPortOf(link: String): Pair<String, Int>? {
        val t = link.trim()
        if (t.contains("[Interface]")) {
            val ep = Regex("Endpoint\\s*=\\s*([^\\s:]+):(\\d+)").find(t) ?: return null
            return ep.groupValues[1] to ep.groupValues[2].toInt()
        }
        if (!t.contains("://")) { // bare IP/host for clean-IP scan, port 443
            return if (t.matches(Regex("[A-Za-z0-9.\\-]+"))) t to 443 else null
        }
        if (t.startsWith("vmess://")) {
            return try {
                val json = org.json.JSONObject(
                    String(android.util.Base64.decode(t.removePrefix("vmess://").substringBefore('#'), android.util.Base64.DEFAULT)))
                json.getString("add") to json.optInt("port", 443)
            } catch (e: Exception) { null }
        }
        val main = t.substringAfter("://").substringBefore('#').substringBefore('?')
        val hostPort = main.substringAfter('@', main)
        val host = hostPort.substringBefore(':').substringBefore('/')
        val port = hostPort.substringAfter(':', "443").substringBefore('/').toIntOrNull() ?: 443
        return if (host.isNotEmpty()) host to port else null
    }

    /** Blocking; call from IO dispatcher. ms=null means unreachable/timeout. */
    fun test(label: String, host: String, port: Int, timeoutMs: Int = 4000): Result {
        val start = System.currentTimeMillis()
        return try {
            Socket().use { it.connect(InetSocketAddress(host, port), timeoutMs) }
            Result(label, host, port, System.currentTimeMillis() - start)
        } catch (e: Exception) {
            Result(label, host, port, null)
        }
    }

    fun rank(results: List<Result>): String =
        results.sortedWith(compareBy { it.ms ?: Long.MAX_VALUE }).joinToString("\n") {
            if (it.ms != null) "✅ ${it.ms}ms — ${it.label} (${it.host}:${it.port})"
            else "❌ نرسید — ${it.label} (${it.host}:${it.port})"
        }
}
