package ir.joje.vpn2.core

import android.content.Context
import android.content.Intent
import android.net.IpPrefix
import android.net.VpnService
import android.os.Build
import java.io.File
import java.net.InetAddress

/**
 * TUN-owner engines (OpenVPN3, OpenConnect): they cannot use the SOCKS
 * module pattern — the engine itself negotiates routes/DNS and needs a
 * real VpnService. sing-box is bypassed for these sessions (Android
 * allows one active VpnService). Status file: OK:tun / ERR:... / DONE.
 */
class OpenVpnVpnService : VpnService(), OpenVpnTunHost {
    private var mtu = 1500
    private val dns = mutableListOf<String>()
    private val search = mutableListOf<String>()
    private data class R(val addr: String, val prefix: Int, val exclude: Boolean)
    private val routes = mutableListOf<R>()
    private val addrs = mutableListOf<Pair<String, Int>>()

    override fun context(): Context = this
    override fun setMtu(m: Int) { if (m > 0) mtu = m }
    override fun addDns(d: String) { dns += d }
    override fun addSearchDomain(d: String) { search += d }
    override fun addRoute(a: String, p: Int, v6: Boolean, exclude: Boolean) { routes += R(a, p, exclude) }
    override fun addAddress(a: String, p: Int, v6: Boolean) { addrs += a to p }
    override fun addHttpProxy(h: String, p: Int, https: Boolean) = false
    override fun establish(): Int {
        val b = Builder().setSession("Joje VPN OpenVPN").setMtu(mtu)
        addrs.forEach { b.addAddress(it.first, it.second) }
        dns.forEach { runCatching { b.addDnsServer(it) } }
        search.forEach { b.addSearchDomain(it) }
        routes.forEach { r ->
            if (r.exclude) {
                if (Build.VERSION.SDK_INT >= 33) runCatching {
                    b.excludeRoute(IpPrefix(InetAddress.getByName(r.addr), r.prefix)) }
                else DiagLog.log("openvpn excludeRoute ${r.addr}/${r.prefix} on API<33 skipped")
            } else runCatching { b.addRoute(r.addr, r.prefix) }
        }
        if (routes.none { !it.exclude }) { b.addRoute("0.0.0.0", 0) }
        return b.establish()?.detachFd() ?: -1
    }
    override fun protectFd(fd: Int) = protect(fd)
    override fun onState(state: String) {
        if (state == "CONNECTED")
            File(filesDir, "engine-openvpn.status").writeText("OK:tun")
        DiagLog.log("openvpn state $state")
    }
    override fun onLog(line: String) { DiagLog.log("openvpn $line") }
    override fun onStopped() { stopSelf() }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == EngineService.ACTION_STOP) {
            ModuleLoader.stop(); stopSelf(); return START_NOT_STICKY
        }
        val profile = intent?.getStringExtra(EngineService.EXTRA_ARG).orEmpty()
        Thread {
            val status = File(filesDir, "engine-openvpn.status")
            try {
                val m = Modules.catalog.first { it.id == "openvpn" }
                val inst = ModuleLoader.load(this, m)
                inst.javaClass.getMethod("startTun", Any::class.java,
                    String::class.java, String::class.java, String::class.java)
                    .invoke(inst, this, profile, "", "")
                val ok = inst.javaClass.getMethod("awaitConnected", Long::class.javaPrimitiveType)
                    .invoke(inst, 120_000L) as Boolean
                if (ok) status.writeText("OK:tun")
                else if (!status.exists() || !status.readText().startsWith("OK"))
                    status.writeText("ERR:OpenVPN وصل نشد؛ لاگ را ببین")
            } catch (e: Exception) {
                status.writeText("ERR:${e.cause?.message ?: e.message}")
            }
            stopSelf()
        }.start()
        return START_NOT_STICKY
    }
    override fun onDestroy() { ModuleLoader.stop(); super.onDestroy() }
}

class OpenConnectVpnService : VpnService() {
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == EngineService.ACTION_STOP) {
            ModuleLoader.stop(); stopSelf(); return START_NOT_STICKY
        }
        val arg = intent?.getStringExtra(EngineService.EXTRA_ARG).orEmpty()
        Thread {
            val status = File(filesDir, "engine-openconnect.status")
            try {
                val m = Modules.catalog.first { it.id == "openconnect" }
                val inst = ModuleLoader.load(this, m)
                Thread {
                    repeat(300) {
                        val up = runCatching {
                            inst.javaClass.getMethod("isTunUp").invoke(inst) as Boolean
                        }.getOrDefault(false)
                        if (up) { status.writeText("OK:tun"); return@Thread }
                        Thread.sleep(200)
                    }
                }.start()
                val r = inst.javaClass.getMethod("startVpn", VpnService::class.java, String::class.java)
                    .invoke(inst, this, arg)
                if (!status.exists() || !status.readText().startsWith("OK"))
                    status.writeText("DONE:$r")
            } catch (e: Exception) {
                status.writeText("ERR:${e.cause?.message ?: e.message}")
            }
            stopSelf()
        }.start()
        return START_NOT_STICKY
    }
    override fun onDestroy() { ModuleLoader.stop(); super.onDestroy() }
}
