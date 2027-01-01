package ir.joje.vpn2.core

import android.util.Base64
import java.net.URLDecoder
import org.json.JSONArray
import org.json.JSONObject

/**
 * Builds Xray JSON from a share link, passing PattNG anti-DPI params through
 * (sing-box ignores them): fm = TLS ClientHello fragmentation, cs = custom
 * TLS cipherSuites, fp = uTLS fingerprint, dialMode preserved in remarks.
 * Socks inbound 127.0.0.1:10808 for sing-box TUN handoff.
 */
object XrayConfig {
    const val SOCKS_PORT = 10808

    fun hasPattNgParams(link: String): Boolean =
        listOf("fm=", "cs=", "dialMode=").any { link.contains(it) }

    fun build(link: String): String {
        val scheme = link.substringBefore("://")
        val rest = link.substringAfter("://").substringBefore('#')
        val params = rest.substringAfter('?', "").split('&').filter { it.contains('=') }
            .associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
        val main = rest.substringBefore('?')
        val user = main.substringBefore('@')
        val hostPort = main.substringAfter('@')
        val host = hostPort.substringBefore(':')
        val port = hostPort.substringAfter(':', "443").toIntOrNull() ?: 443

        val stream = JSONObject().put("network", params["type"] ?: "tcp")
        when (params["security"]) {
            "reality" -> stream.put("security", "reality").put("realitySettings", JSONObject()
                .put("serverName", params["sni"] ?: host)
                .put("fingerprint", params["fp"] ?: "chrome")
                .put("publicKey", params["pbk"] ?: "")
                .put("shortId", params["sid"] ?: ""))
            "tls" -> {
                val tls = JSONObject().put("serverName", params["sni"] ?: params["host"] ?: host)
                    .put("fingerprint", params["fp"] ?: "chrome")
                    .put("allowInsecure", params["allowInsecure"] == "1" || params["insecure"] == "1")
                params["cs"]?.let { tls.put("cipherSuites", it) } // PattNG custom cipher suites
                params["alpn"]?.let { tls.put("alpn", JSONArray(it.split(','))) }
                stream.put("security", "tls").put("tlsSettings", tls)
            }
        }
        when (params["type"]) {
            "ws", "httpupgrade" -> stream.put("wsSettings", JSONObject()
                .put("path", params["path"] ?: "/")
                .put("headers", JSONObject().put("Host", params["host"] ?: host)))
            "grpc" -> stream.put("grpcSettings", JSONObject()
                .put("serviceName", params["serviceName"] ?: params["path"] ?: ""))
        }

        val outbounds = JSONArray()
        val proxy = JSONObject().put("tag", "proxy").put("protocol", scheme)
            .put("streamSettings", stream)
        when (scheme) {
            "vless" -> proxy.put("settings", JSONObject().put("vnext", JSONArray().put(
                JSONObject().put("address", host).put("port", port).put("users", JSONArray().put(
                    JSONObject().put("id", user).put("encryption", params["encryption"] ?: "none")
                        .apply { params["flow"]?.let { put("flow", it) } })))))
            "trojan" -> proxy.put("settings", JSONObject().put("servers", JSONArray().put(
                JSONObject().put("address", host).put("port", port)
                    .put("password", URLDecoder.decode(user, "UTF-8")))))
            "vmess" -> {
                val j = JSONObject(String(Base64.decode(
                    link.removePrefix("vmess://").substringBefore('#'), Base64.DEFAULT)))
                proxy.put("settings", JSONObject().put("vnext", JSONArray().put(
                    JSONObject().put("address", j.getString("add")).put("port", j.optInt("port", 443))
                        .put("users", JSONArray().put(JSONObject().put("id", j.getString("id"))
                            .put("alterId", j.optInt("aid", 0)))))))
            }
            "ss" -> {
                val cred = try { String(Base64.decode(user, Base64.URL_SAFE or Base64.NO_PADDING)) }
                    catch (e: Exception) { URLDecoder.decode(user, "UTF-8") }
                proxy.put("protocol", "shadowsocks").put("settings", JSONObject().put("servers",
                    JSONArray().put(JSONObject().put("address", host).put("port", port)
                        .put("method", cred.substringBefore(':'))
                        .put("password", cred.substringAfter(':', "")))))
            }
            else -> throw IllegalArgumentException("Xray این پروتکل را نمی‌شناسد: $scheme")
        }

        // PattNG fm: fragment the TLS ClientHello via a freedom dialer chain.
        params["fm"]?.let { fm ->
            val parts = fm.split(',')
            val frag = JSONObject().put("tag", "fragment").put("protocol", "freedom")
                .put("settings", JSONObject().put("fragment", JSONObject()
                    .put("packets", "tlshello")
                    .put("length", parts.getOrNull(0) ?: "100-200")
                    .put("interval", parts.getOrNull(1) ?: "10-20")))
            stream.put("sockopt", JSONObject().put("dialerProxy", "fragment"))
            outbounds.put(proxy).put(frag)
        } ?: outbounds.put(proxy)
        outbounds.put(JSONObject().put("tag", "direct").put("protocol", "freedom"))

        return JSONObject()
            .put("log", JSONObject().put("loglevel", "warning"))
            .put("inbounds", JSONArray().put(JSONObject().put("tag", "socks-in")
                .put("listen", "127.0.0.1").put("port", SOCKS_PORT).put("protocol", "socks")
                .put("settings", JSONObject().put("udp", true))))
            .put("outbounds", outbounds)
            .toString()
    }

    /** sing-box TUN config whose outbound is the engine's local SOCKS5. */
    fun singBoxSocksConfig(socksPort: Int): String = JSONObject()
        .put("log", JSONObject().put("level", "info"))
        .put("dns", JSONObject().put("servers", JSONArray()
            .put(JSONObject().put("type", "https").put("tag", "remote")
                .put("server", "1.1.1.1").put("detour", "proxy"))
            .put(JSONObject().put("type", "local").put("tag", "local")))
            .put("final", "remote"))
        .put("inbounds", JSONArray().put(JSONObject().put("type", "tun").put("tag", "tun-in")
            .put("address", JSONArray().put("172.19.0.1/30")).put("mtu", 1280)
            .put("auto_route", true).put("strict_route", true).put("stack", "mixed")))
        .put("outbounds", JSONArray()
            .put(JSONObject().put("type", "socks").put("tag", "proxy")
                .put("server", "127.0.0.1").put("server_port", socksPort).put("version", "5"))
            .put(JSONObject().put("type", "direct").put("tag", "direct")))
        .put("route", JSONObject().put("final", "proxy").put("auto_detect_interface", true)
            .put("default_domain_resolver", "local"))
        .toString()
}
