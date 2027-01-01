package ir.joje.vpn2.core

import android.content.Context
import android.content.Intent
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Slipstream (Mygod/slipstream-rust, Apache-2.0) bundled in the APK as
 * libslipstream_client.so: a downloaded executable cannot run on modern
 * Android (W^X), but a bundled jniLibs executable in nativeLibraryDir
 * can (proven pattern, see ENGINES.md). The client forwards a local TCP
 * port through DNS/QUIC to the program behind the user's own
 * slipstream-server (usually a SOCKS5 proxy), so we put a small SOCKS5
 * server in front of it, same as the VayDNS facade. Server + delegated
 * domain required; connection is verified with a real CONNECT.
 */
object SlipstreamCore {
    private const val SLIP_PORT = 10816
    private const val SOCKS_PORT = 10817
    private var process: Process? = null
    private var socksServer: ServerSocket? = null

    fun bundled(ctx: Context): Boolean =
        File(ctx.applicationInfo.nativeLibraryDir, "libslipstream_client.so").exists()

    suspend fun start(ctx: Context, domain: String, resolver: String): String =
        withContext(Dispatchers.IO) {
            val bin = File(ctx.applicationInfo.nativeLibraryDir, "libslipstream_client.so")
            if (!bin.exists())
                return@withContext "Slipstream در این بیلد باندل نشده ❌"
            if (domain.isBlank())
                return@withContext "دامنه تونل Slipstream را وارد کن (سرور خودت لازم دارد)"
            stopProcess()
            val res = resolver.ifBlank { "8.8.8.8:53" }
            val log = File(ctx.filesDir, "slipstream.log")
            process = try {
                ProcessBuilder(bin.absolutePath,
                    "--tcp-listen-host", "127.0.0.1",
                    "--tcp-listen-port", SLIP_PORT.toString(),
                    "--resolver", res,
                    "--domain", domain.trim())
                    .redirectErrorStream(true)
                    .redirectOutput(log)
                    .start()
            } catch (e: Exception) {
                return@withContext "Slipstream اجرا نشد: ${e.message}"
            }
            // Local SOCKS5 in front of the raw TCP forward.
            try {
                socksServer = ServerSocket(SOCKS_PORT, 50, InetAddress.getByName("127.0.0.1"))
                Thread { serveSocks() }.apply { isDaemon = true }.start()
            } catch (e: Exception) {
                stopProcess()
                return@withContext "پورت SOCKS Slipstream باز نشد: ${e.message}"
            }
            // Verify: real SOCKS CONNECT through the tunnel.
            var ok = false
            repeat(30) {
                if (process?.isAlive != true) return@repeat
                if (socksConnectCheck("1.1.1.1", 443)) { ok = true; return@repeat }
                delay(3000)
            }
            if (!ok) {
                val tail = runCatching { log.readText().takeLast(300) }.getOrDefault("")
                stopProcess()
                return@withContext "Slipstream ترافیک رد نکرد ❌ دامنه/سرور/رزولور را چک کن. $tail"
            }
            JojeVpnService.lastStatus = ""
            ctx.startService(Intent(ctx, JojeVpnService::class.java).apply {
                action = JojeVpnService.ACTION_START_SINGBOX
                putExtra(JojeVpnService.EXTRA_CONFIG, XrayConfig.singBoxSocksConfig(SOCKS_PORT))
            })
            repeat(50) {
                if (JojeVpnService.lastStatus.isNotEmpty()) {
                    val s = JojeVpnService.lastStatus
                    return@withContext if (s.contains("✅")) "Slipstream وصل شد ✅" else s
                }
                delay(200)
            }
            "Slipstream در حال اتصال است…"
        }

    fun stop() = stopProcess()

    private fun stopProcess() {
        runCatching { process?.destroy() }; process = null
        runCatching { socksServer?.close() }; socksServer = null
    }

    private fun serveSocks() {
        val server = socksServer ?: return
        while (!server.isClosed) {
            val c = try { server.accept() } catch (e: Exception) { return }
            Thread { handle(c) }.apply { isDaemon = true }.start()
        }
    }

    private fun handle(c: Socket) {
        try {
            c.soTimeout = 60_000
            val inp = c.getInputStream(); val out = c.getOutputStream()
            val head = ByteArray(2); readFully(inp, head)
            if (head[0].toInt() != 5) return
            readFully(inp, ByteArray(head[1].toInt() and 0xff))
            out.write(byteArrayOf(5, 0)); out.flush()
            val req = ByteArray(4); readFully(inp, req)
            if (req[1].toInt() != 1) { out.write(byteArrayOf(5, 7, 0, 1, 0, 0, 0, 0, 0, 0)); return }
            val host = when (req[3].toInt()) {
                1 -> { val b = ByteArray(4); readFully(inp, b); InetAddress.getByAddress(b).hostAddress }
                3 -> { val l = ByteArray(1); readFully(inp, l)
                       val b = ByteArray(l[0].toInt() and 0xff); readFully(inp, b); String(b) }
                4 -> { val b = ByteArray(16); readFully(inp, b); InetAddress.getByAddress(b).hostAddress }
                else -> { out.write(byteArrayOf(5, 8, 0, 1, 0, 0, 0, 0, 0, 0)); return }
            } ?: return
            val pb = ByteArray(2); readFully(inp, pb)
            val port = ((pb[0].toInt() and 0xff) shl 8) or (pb[1].toInt() and 0xff)
            val up = Socket("127.0.0.1", SLIP_PORT)
            up.soTimeout = 60_000
            if (!socksClientConnect(up, host, port)) {
                out.write(byteArrayOf(5, 5, 0, 1, 0, 0, 0, 0, 0, 0)); up.close(); return
            }
            out.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0)); out.flush()
            c.soTimeout = 0; up.soTimeout = 0
            val t = Thread {
                runCatching { up.getInputStream().copyTo(out) }
                runCatching { c.close() }
            }.apply { isDaemon = true; start() }
            runCatching { inp.copyTo(up.getOutputStream()) }
            runCatching { up.close() }; t.join(1000)
        } catch (e: Exception) {
        } finally { runCatching { c.close() } }
    }

    /** SOCKS5 client handshake to the proxy behind the DNS server. */
    private fun socksClientConnect(up: Socket, host: String, port: Int): Boolean {
        return try {
            val inp = up.getInputStream(); val out = up.getOutputStream()
            out.write(byteArrayOf(5, 1, 0)); out.flush()
            val r = ByteArray(2); readFully(inp, r)
            if (r[0].toInt() != 5 || r[1].toInt() != 0) return false
            val ip = runCatching { InetAddress.getByName(host) }.getOrNull()
            val req = mutableListOf<Byte>(5, 1, 0)
            if (ip != null && ip.address.size == 4) {
                req.add(1); ip.address.forEach { req.add(it) }
            } else if (ip != null) {
                req.add(4); ip.address.forEach { req.add(it) }
            } else {
                val hb = host.toByteArray()
                if (hb.size > 255) return false
                req.add(3); req.add(hb.size.toByte()); hb.forEach { req.add(it) }
            }
            req.add((port shr 8).toByte()); req.add(port.toByte())
            out.write(req.toByteArray()); out.flush()
            val h = ByteArray(4); readFully(inp, h)
            if (h[1].toInt() != 0) return false
            val skip = when (h[3].toInt()) {
                1 -> 4; 4 -> 16
                3 -> { val l = ByteArray(1); readFully(inp, l); l[0].toInt() and 0xff }
                else -> return false
            }
            readFully(inp, ByteArray(skip + 2))
            true
        } catch (e: Exception) { false }
    }

    private fun socksConnectCheck(host: String, port: Int): Boolean = try {
        Socket("127.0.0.1", SOCKS_PORT).use { s ->
            s.soTimeout = 20_000
            socksClientConnect(s, host, port)
        }
    } catch (e: Exception) { false }

    private fun readFully(inp: java.io.InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = inp.read(buf, off, buf.size - off)
            if (n < 0) throw java.io.EOFException()
            off += n
        }
    }
}

/** Builds the DNS module config JSON from setup-screen fields. */
object DnsConfig {
    fun masterDns(workDir: String, domain: String, key: String,
                  method: Int, resolvers: String): String = JSONObject()
        .put("engine", "masterdns").put("workDir", workDir)
        .put("domains", org.json.JSONArray(listOf(domain.trim())))
        .put("key", key).put("method", method)
        .put("resolvers", org.json.JSONArray(
            resolvers.split(',', '\n', ' ').map { it.trim() }.filter { it.isNotEmpty() }))
        .toString()

    fun vay(engine: String, domain: String, pubkey: String,
            resolver: String, resolverType: String): String = JSONObject()
        .put("engine", engine).put("domain", domain.trim())
        .put("pubkey", pubkey.trim()).put("resolver", resolver.trim())
        .put("resolverType", resolverType)
        .toString()
}
