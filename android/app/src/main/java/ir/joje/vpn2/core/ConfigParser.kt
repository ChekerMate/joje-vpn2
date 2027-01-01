package ir.joje.vpn2.core

import android.util.Base64
import java.net.URLDecoder
import org.json.JSONObject

/** Detects and validates imported configs/subscriptions. No credentials bundled. */
object ConfigParser {

    /** AmneziaWG .conf = WireGuard .conf + obfuscation fields (Jc…I5). */
    fun isAmneziaWgConf(raw: String): Boolean =
        raw.contains("[Interface]") && raw.contains("[Peer]") &&
            Regex("(?im)^\\s*(Jc|Jmin|Jmax|S1|S2|S3|S4|H1|H2|H3|H4|I1|I2|I3|I4|I5)\\s*=")
                .containsMatchIn(raw)

    fun isNaiveLink(raw: String): Boolean {
        val t = raw.trim().lowercase()
        return t.startsWith("naive://") || t.startsWith("naive+https://")
    }

    fun detect(raw: String): CoreType? {
        val t = raw.trim()
        return when {
            SshCore.isSshLink(t) -> CoreType.SSH
            // NaiveProxy is bundled in sing-box libbox (with_naive_outbound).
            isNaiveLink(t) -> CoreType.SING_BOX
            isAmneziaWgConf(t) -> CoreType.AMNEZIAWG
            t.startsWith("vless://") || t.startsWith("trojan://") ||
                t.startsWith("vmess://") || t.startsWith("ss://") ||
                t.startsWith("hysteria2://") || t.startsWith("hy2://") ||
                t.startsWith("tuic://") || t.startsWith("ssr://") -> CoreType.SING_BOX
            t.contains("[Interface]") && t.contains("[Peer]") -> CoreType.WIREGUARD
            t.contains("client") && (t.contains("remote ") || t.contains("<ca>")) -> CoreType.OPENVPN
            t.startsWith("{") -> CoreType.SING_BOX // sing-box JSON
            else -> null
        }
    }

    /** Result of importing a subscription body. */
    data class SubResult(
        val links: List<String>,
        val singBoxJson: String? = null,
        val errorFa: String? = null,
    )

    private fun b64decodeLoose(t: String): String? {
        val clean = t.replace("\\s".toRegex(), "")
        if (clean.length < 8 || !clean.matches(Regex("[A-Za-z0-9+/=_-]+"))) return null
        val padded = clean + "=".repeat((4 - clean.length % 4) % 4)
        for (flags in listOf(Base64.DEFAULT, Base64.URL_SAFE)) {
            try {
                val d = String(Base64.decode(padded, flags)).trim()
                if (d.contains("://") || d.startsWith("{")) return d
            } catch (e: Exception) { /* try next */ }
        }
        return null
    }

    /**
     * BPB / panel subscriptions come as: base64 link list, plain link list,
     * a full sing-box JSON config (BPB ?app=singbox), or Clash YAML.
     * Handle the first three; name the fourth honestly in Persian.
     */
    fun parseSubscription(body: String): SubResult {
        val t = body.trim().removePrefix("\uFEFF")
        if (t.isEmpty()) return SubResult(emptyList(), errorFa = "اشتراک خالی برگشت؛ لینک را چک کن.")
        val decoded = if (t.contains("://") || t.startsWith("{")) null else b64decodeLoose(t)
        val source = decoded ?: t
        if (source.startsWith("{")) {
            return try {
                val j = JSONObject(source)
                when {
                    j.has("outbounds") -> SubResult(emptyList(), singBoxJson = source)
                    j.has("proxies") || j.has("proxy-groups") ->
                        SubResult(emptyList(), errorFa = "این اشتراک فرمت Clash است؛ ماژول mihomo را از تب موتورها دانلود کن و متن YAML را به‌عنوان کانفیگ بچسبان، یا خروجی sing-box بگیر.")
                    else -> SubResult(emptyList(), errorFa = "JSON اشتراک شناخته نشد (outbounds ندارد).")
                }
            } catch (e: Exception) {
                SubResult(emptyList(), errorFa = "JSON اشتراک خراب است: ${DiagLog.safe(e.message)}")
            }
        }
        if (source.contains("proxies:") && source.contains("type:")) {
            return SubResult(emptyList(), errorFa = "این اشتراک فرمت Clash (YAML) است؛ ماژول mihomo را دانلود کن و متن YAML را به‌عنوان کانفیگ بچسبان.")
        }
        val links = source.lines().map { it.trim() }
            .filter { detect(it) == CoreType.SING_BOX && it.contains("://") }
            .distinct()
        return if (links.isEmpty())
            SubResult(emptyList(), errorFa = "در اشتراک هیچ کانفیگ vless/trojan/... پیدا نشد. شاید لینک پنل را دادی نه لینک اشتراک، یا اشتراک تمام شده.")
        else SubResult(links)
    }

    /** Back-compat wrapper. */
    fun expandSubscription(body: String): List<String> = parseSubscription(body).links

    /**
     * Fetch a subscription URL (blocking; IO dispatcher). Follows redirects,
     * sends a sing-box-ish UA (BPB panels switch format by UA), Persian errors.
     * Never logs the URL itself (it carries the UUID).
     */
    fun fetchSubscription(url: String): SubResult {
        DiagLog.log("اشتراک: در حال دانلود…")
        var current = url.trim()
        repeat(5) {
            val conn = (java.net.URL(current).openConnection() as java.net.HttpURLConnection).apply {
                connectTimeout = 15000; readTimeout = 20000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "sing-box/1.11 (JojeVPN)")
                setRequestProperty("Accept", "*/*")
            }
            try {
                val code = conn.responseCode
                DiagLog.log("اشتراک: پاسخ HTTP $code")
                when {
                    code in 300..399 -> {
                        val loc = conn.getHeaderField("Location")
                            ?: return SubResult(emptyList(), errorFa = "سرور اشتراک ریدایرکت بدون مقصد داد (HTTP $code).")
                        current = java.net.URL(java.net.URL(current), loc).toString()
                    }
                    code == 200 -> {
                        val body = conn.inputStream.bufferedReader().readText()
                        val r = parseSubscription(body)
                        DiagLog.log("اشتراک: ${r.links.size} کانفیگ" +
                            (if (r.singBoxJson != null) " + JSON sing-box" else "") +
                            (r.errorFa?.let { " — خطا: $it" } ?: ""))
                        return r
                    }
                    code == 404 -> return SubResult(emptyList(), errorFa = "اشتراک پیدا نشد (404)؛ لینک اشتباه یا حذف شده.")
                    code == 401 || code == 403 -> return SubResult(emptyList(), errorFa = "سرور اشتراک دسترسی نداد ($code)؛ لینک کامل اشتراک (با UUID) را بچسبان.")
                    else -> return SubResult(emptyList(), errorFa = "سرور اشتراک خطا داد: HTTP $code")
                }
            } catch (e: java.net.UnknownHostException) {
                return SubResult(emptyList(), errorFa = "دامنه اشتراک پیدا نشد؛ اینترنت/فیلتر یا اشتباه تایپی لینک.")
            } catch (e: java.net.SocketTimeoutException) {
                return SubResult(emptyList(), errorFa = "دانلود اشتراک تایم‌اوت شد؛ دوباره امتحان کن یا با VPN روشن بگیرش.")
            } catch (e: Exception) {
                return SubResult(emptyList(), errorFa = "دانلود اشتراک نشد: ${DiagLog.safe(e.message ?: e.javaClass.simpleName)}")
            } finally { conn.disconnect() }
        }
        return SubResult(emptyList(), errorFa = "اشتراک زیادی ریدایرکت می‌شود.")
    }

    fun nameOf(link: String): String {
        if (isAmneziaWgConf(link)) return "AmneziaWG config"
        if (link.contains("[Interface]")) return "WireGuard config"
        val hash = link.substringAfter('#', "")
        if (hash.isNotEmpty()) return try {
            URLDecoder.decode(hash, "UTF-8")
        } catch (e: Exception) { hash }
        return link.substringBefore("://").uppercase() + " config"
    }

    /** Minimal sing-box outbound JSON from a share link (same logic as web prototype). */
    fun singBoxOutbound(link: String): JSONObject {
        val scheme = link.substringBefore("://")
        val rest = link.substringAfter("://").substringBefore('#')
        val query = rest.substringAfter('?', "")
        val main = rest.substringBefore('?')
        val params = query.split('&').filter { it.contains('=') }.associate {
            it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8")
        }
        val user = main.substringBefore('@')
        val hostPort = main.substringAfter('@')
        val host = hostPort.substringBefore(':')
        val port = hostPort.substringAfter(':', "443").toIntOrNull() ?: 443
        val o = JSONObject()
        o.put("tag", "proxy"); o.put("server", host); o.put("server_port", port)
        when (scheme) {
            "vless" -> {
                o.put("type", "vless"); o.put("uuid", user)
                params["flow"]?.let { o.put("flow", it) }
                if (params["security"] == "reality") {
                    o.put("tls", JSONObject().put("enabled", true)
                        .put("server_name", params["sni"] ?: host)
                        .put("utls", JSONObject().put("enabled", true).put("fingerprint", params["fp"] ?: "chrome"))
                        .put("reality", JSONObject().put("enabled", true)
                            .put("public_key", params["pbk"] ?: "")
                            .put("short_id", params["sid"] ?: "")))
                } else if (params["security"] == "tls") {
                    o.put("tls", tlsJson(params, host))
                }
                transportJson(params, host)?.let { o.put("transport", it) }
            }
            "trojan" -> {
                o.put("type", "trojan"); o.put("password", URLDecoder.decode(user, "UTF-8"))
                o.put("tls", tlsJson(params, host))
                transportJson(params, host)?.let { o.put("transport", it) }
            }
            "hysteria2", "hy2" -> {
                o.put("type", "hysteria2"); o.put("password", URLDecoder.decode(user, "UTF-8"))
                o.put("tls", JSONObject().put("enabled", true).put("server_name", params["sni"] ?: host))
            }
            "ss" -> {
                // ss://base64(method:password)@host:port or ss://method:password@host:port
                val cred = try {
                    String(Base64.decode(user, Base64.URL_SAFE or Base64.NO_PADDING))
                } catch (e: Exception) { URLDecoder.decode(user, "UTF-8") }
                o.put("type", "shadowsocks")
                o.put("method", cred.substringBefore(':'))
                o.put("password", cred.substringAfter(':', ""))
            }
            "tuic" -> {
                o.put("type", "tuic")
                o.put("uuid", user.substringBefore(':'))
                o.put("password", URLDecoder.decode(user.substringAfter(':', ""), "UTF-8"))
                o.put("congestion_control", params["congestion_control"] ?: "bbr")
                o.put("tls", JSONObject().put("enabled", true).put("server_name", params["sni"] ?: host))
            }
            "vmess" -> {
                val j = JSONObject(String(Base64.decode(link.removePrefix("vmess://").substringBefore('#'), Base64.DEFAULT)))
                o.put("type", "vmess"); o.put("server", j.getString("add"))
                o.put("server_port", j.optInt("port", 443)); o.put("uuid", j.getString("id"))
                o.put("security", j.optString("scy", "auto")); o.put("alter_id", j.optInt("aid", 0))
                if (j.optString("tls") == "tls") o.put("tls", JSONObject().put("enabled", true)
                    .put("server_name", j.optString("sni", j.optString("host", j.getString("add")))))
                when (j.optString("net")) {
                    "ws" -> o.put("transport", JSONObject().put("type", "ws")
                        .put("path", j.optString("path", "/"))
                        .put("headers", JSONObject().put("Host", j.optString("host", j.getString("add")))))
                    "grpc" -> o.put("transport", JSONObject().put("type", "grpc")
                        .put("service_name", j.optString("path", "")))
                }
            }
            "naive", "naive+https" -> {
                // naive://user:pass@host:443?sni=host  (also naive+https://)
                // Bundled in libbox via with_naive_outbound (cronet).
                o.put("type", "naive")
                // Re-parse host/port: generic parse above breaks on IPv6
                // literals and userinfo containing ':'.
                val authority = main.substringAfterLast('@')
                if (authority.startsWith("[")) {
                    o.put("server", authority.substringAfter('[').substringBefore(']'))
                    o.put("server_port",
                        authority.substringAfter("]:", "443").toIntOrNull() ?: 443)
                }
                val cred = if (main.contains('@')) main.substringBeforeLast('@') else ""
                if (cred.isNotEmpty()) {
                    o.put("username", URLDecoder.decode(cred.substringBefore(':'), "UTF-8"))
                    if (cred.contains(':'))
                        o.put("password", URLDecoder.decode(cred.substringAfter(':'), "UTF-8"))
                }
                if (params["quic"] == "1" || params["quic"] == "true") o.put("quic", true)
                if (params["udp_over_tcp"] == "1" || params["udp_over_tcp"] == "true")
                    o.put("udp_over_tcp", true)
                params["quic_congestion_control"]?.let { o.put("quic_congestion_control", it) }
                // Naive TLS supports only server_name/certificate/ech.
                o.put("tls", JSONObject().put("enabled", true)
                    .put("server_name", params["sni"] ?: params["server_name"]
                        ?: o.optString("server", host)))
            }
            else -> throw IllegalArgumentException("پروتکل پشتیبانی نمی‌شود: $scheme")
        }
        return o
    }


    private fun tlsJson(params: Map<String, String>, host: String): JSONObject {
        val t = JSONObject().put("enabled", true)
            .put("server_name", params["sni"] ?: params["host"] ?: host)
        if (params["allowInsecure"] == "1" || params["insecure"] == "1") t.put("insecure", true)
        params["alpn"]?.let { a ->
            t.put("alpn", org.json.JSONArray().also { arr -> a.split(',').forEach { arr.put(it.trim()) } })
        }
        params["fp"]?.let { t.put("utls", JSONObject().put("enabled", true).put("fingerprint", it)) }
        return t
    }

    private fun transportJson(params: Map<String, String>, host: String): JSONObject? =
        when (params["type"]) {
            "ws", "httpupgrade" -> JSONObject().put("type", "ws")
                .put("path", params["path"] ?: "/")
                .put("headers", JSONObject().put("Host", params["host"] ?: host))
            "grpc" -> JSONObject().put("type", "grpc")
                .put("service_name", params["serviceName"] ?: params["path"] ?: "")
            "http", "h2" -> JSONObject().put("type", "http")
                .put("path", params["path"] ?: "/")
                .put("host", org.json.JSONArray().put(params["host"] ?: host))
            else -> null
        }

    /**
     * Full sing-box config with TUN inbound for libbox (modern format:
     * typed DNS servers + hijack-dns action; the pre-1.12 "address"/dns-out
     * format is rejected by current libbox builds).
     */
    fun singBoxConfig(link: String): String {
        val root = JSONObject()
        root.put("log", JSONObject().put("level", "info"))
        root.put("dns", JSONObject()
            .put("servers", org.json.JSONArray()
                .put(JSONObject().put("type", "https").put("tag", "remote")
                    .put("server", "1.1.1.1").put("detour", "proxy"))
                .put(JSONObject().put("type", "local").put("tag", "local")))
            .put("final", "remote"))
        root.put("inbounds", org.json.JSONArray().put(
            JSONObject().put("type", "tun").put("tag", "tun-in")
                .put("address", org.json.JSONArray().put("172.19.0.1/30"))
                .put("mtu", 1280)
                .put("auto_route", true).put("strict_route", true).put("stack", "mixed")))
        root.put("outbounds", org.json.JSONArray()
            .put(singBoxOutbound(link))
            .put(JSONObject().put("type", "direct").put("tag", "direct")))
        root.put("route", JSONObject().put("final", "proxy")
            .put("auto_detect_interface", true)
            .put("default_domain_resolver", "local")
            .put("rules", org.json.JSONArray()
                .put(JSONObject().put("action", "sniff"))
                .put(JSONObject().put("protocol", "dns").put("action", "hijack-dns"))
                .put(JSONObject().put("ip_is_private", true).put("outbound", "direct"))
                .put(JSONObject().put("domain_suffix", org.json.JSONArray().put("ir"))
                    .put("outbound", "direct"))))
        return root.toString(2)
    }
}
