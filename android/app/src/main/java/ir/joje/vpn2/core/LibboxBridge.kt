package ir.joje.vpn2.core

import android.net.VpnService
import android.os.ParcelFileDescriptor
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/**
 * sing-box libbox bridge (Phase 1, core A).
 *
 * Architecture learned from MLM VPN reverse engineering (GPLv3, mlmvpn):
 * one TUN, engine receives the TUN fd directly, and every engine socket is
 * protect()ed via callback or traffic loops into its own TUN.
 *
 * libbox has no official Maven artifact; libbox.aar is built with gomobile
 * in CI (see .github/workflows/build-apk.yml) and dropped into app/libs/.
 * This bridge talks to it by reflection so the app compiles and runs
 * honestly (config-only) when the AAR is absent, and connects for real
 * when it is present — no code change needed.
 *
 * Upstream API (SagerNet/sing-box experimental/libbox, verified 2026-12-31):
 *   Libbox.setup(SetupOptions)
 *   Libbox.newCommandServer(handler, platformInterface) -> CommandServer
 *   commandServer.startOrReloadService(configJson, OverrideOptions())
 *   commandServer.closeService(); commandServer.close()
 *   PlatformInterface.openTun(TunOptions) -> int (fd)
 *   PlatformInterface.autoDetectInterfaceControl(fd) -> protect(fd)
 */
object LibboxBridge {
    private const val PKG = "io.nekohasekai.libbox"

    @Volatile var lastError: String? = null
        private set

    fun isBundled(): Boolean = try {
        Class.forName("$PKG.Libbox"); true
    } catch (e: Throwable) { false }

    private var commandServer: Any? = null
    private var tunFd: ParcelFileDescriptor? = null

    /** Start sing-box inside [service] (the TUN owner). Returns Persian status. */
    @Synchronized
    fun start(service: VpnService, configJson: String): String {
        if (!isBundled()) return "هسته بومی libbox داخل این APK نیست"
        return try {
            stopLocked()
            val libbox = Class.forName("$PKG.Libbox")
            // Libbox.setup(SetupOptions{basePath, workingPath, tempPath})
            runCatching {
                val optsCls = Class.forName("$PKG.SetupOptions")
                val opts = optsCls.getDeclaredConstructor().newInstance()
                val base = service.filesDir.absolutePath
                optsCls.getMethod("setBasePath", String::class.java).invoke(opts, base)
                optsCls.getMethod("setWorkingPath", String::class.java).invoke(opts, base)
                optsCls.getMethod("setTempPath", String::class.java).invoke(opts, service.cacheDir.absolutePath)
                libbox.getMethod("setup", optsCls).invoke(null, opts)
            }
            val handler = proxy("$PKG.CommandServerHandler") { _, method, _ ->
                when (method.name) {
                    "serviceStop" -> { stopLocked(); null }
                    "getSystemProxyStatus" -> null
                    else -> defaultFor(method.returnType)
                }
            }
            val platform = proxy("$PKG.PlatformInterface") { _, method, args ->
                when (method.name) {
                    // LOAD-BEARING: true => core calls autoDetectInterfaceControl,
                    // which protect()s its sockets. False = tunnel with 0 traffic.
                    "usePlatformAutoDetectInterfaceControl" -> true
                    "autoDetectInterfaceControl" -> {
                        val fd = (args?.get(0) as? Number)?.toInt() ?: -1
                        if (fd >= 0 && !service.protect(fd)) throw Exception("protect($fd) failed")
                        null
                    }
                    "openTun" -> openTun(service, args?.get(0))
                    "underNetworkExtension", "underAppStore", "includeAllNetworks",
                    "usePlatformShell", "usePlatformBridge", "usePlatformAutoRedirect" -> false
                    "deviceHostname" -> android.os.Build.MODEL ?: "joje"
                    else -> defaultFor(method.returnType)
                }
            }
            val server = libbox.getMethod(
                "newCommandServer",
                Class.forName("$PKG.CommandServerHandler"),
                Class.forName("$PKG.PlatformInterface"),
            ).invoke(null, handler, platform)
            commandServer = server
            val overrideCls = Class.forName("$PKG.OverrideOptions")
            server.javaClass.getMethod("startOrReloadService", String::class.java, overrideCls)
                .invoke(server, configJson, overrideCls.getDeclaredConstructor().newInstance())
            lastError = null
            "sing-box وصل شد ✅ (هسته libbox داخل برنامه)"
        } catch (e: Throwable) {
            val cause = generateSequence(e) { it.cause }.last()
            lastError = cause.message ?: cause.javaClass.simpleName
            stopLocked()
            "sing-box وصل نشد: $lastError"
        }
    }

    @Synchronized
    fun stop(): String {
        val was = commandServer != null
        stopLocked()
        return if (was) "sing-box قطع شد" else "sing-box در حال اجرا نیست"
    }

    private fun stopLocked() {
        commandServer?.let { s ->
            runCatching { s.javaClass.getMethod("closeService").invoke(s) }
            runCatching { s.javaClass.getMethod("close").invoke(s) }
        }
        commandServer = null
        runCatching { tunFd?.close() }; tunFd = null
    }

    /** Build the Android TUN from libbox TunOptions and hand back its fd. */
    private fun openTun(service: VpnService, options: Any?): Int {
        val b = service.Builder()
            .setSession("Joje VPN (sing-box)")
            .setBlocking(true)
        fun call(name: String): Any? =
            options?.let { runCatching { it.javaClass.getMethod(name).invoke(it) }.getOrNull() }
        (call("getMTU") as? Number)?.toInt()?.takeIf { it > 0 }?.let { b.setMtu(it) }
        var addedAddress = false
        for (prefix in iteratorItems(call("getInet4Address"))) {
            val addr = prefix.javaClass.getMethod("getAddress").invoke(prefix) as String
            val bits = (prefix.javaClass.getMethod("getPrefix").invoke(prefix) as Number).toInt()
            b.addAddress(addr, bits); addedAddress = true
        }
        for (prefix in iteratorItems(call("getInet6Address"))) {
            val addr = prefix.javaClass.getMethod("getAddress").invoke(prefix) as String
            val bits = (prefix.javaClass.getMethod("getPrefix").invoke(prefix) as Number).toInt()
            runCatching { b.addAddress(addr, bits) }
        }
        if (!addedAddress) b.addAddress("172.19.0.1", 30)
        var addedRoute = false
        for (name in listOf("getInet4RouteAddress", "getInet4RouteRange")) {
            for (prefix in iteratorItems(call(name))) {
                val addr = prefix.javaClass.getMethod("getAddress").invoke(prefix) as String
                val bits = (prefix.javaClass.getMethod("getPrefix").invoke(prefix) as Number).toInt()
                runCatching { b.addRoute(addr, bits); addedRoute = true }
            }
        }
        if (!addedRoute) b.addRoute("0.0.0.0", 0)
        val dns = iteratorItems(call("getDNSServerAddress")).map { it.toString() }
        (dns.ifEmpty { listOf("1.1.1.1") }).forEach { runCatching { b.addDnsServer(it) } }
        // Never route our own app through the tunnel (protect() is the main
        // guard; this is belt-and-braces for the UI process).
        runCatching { b.addDisallowedApplication(service.packageName) }
        val pfd = b.establish() ?: throw Exception("TUN ساخته نشد (اجازه VPN؟)")
        tunFd = pfd
        return pfd.fd
    }

    /** gomobile iterators: hasNext()/next(). Also accepts plain arrays/lists. */
    private fun iteratorItems(it: Any?): List<Any> {
        if (it == null) return emptyList()
        if (it is Iterable<*>) return it.filterNotNull()
        if (it.javaClass.isArray) return (0 until java.lang.reflect.Array.getLength(it))
            .mapNotNull { i -> java.lang.reflect.Array.get(it, i) }
        val out = mutableListOf<Any>()
        val hasNext = runCatching { it.javaClass.getMethod("hasNext") }.getOrNull() ?: return out
        val next = runCatching { it.javaClass.getMethod("next") }.getOrNull() ?: return out
        while (hasNext.invoke(it) == true) next.invoke(it)?.let { v -> out.add(v) }
        return out
    }

    private fun proxy(ifaceName: String, handler: (Any, Method, Array<Any?>?) -> Any?): Any {
        val iface = Class.forName(ifaceName)
        return Proxy.newProxyInstance(iface.classLoader, arrayOf(iface),
            InvocationHandler { p, m, a -> handler(p, m, a) })
    }

    private fun defaultFor(t: Class<*>): Any? = when (t) {
        java.lang.Boolean.TYPE -> false
        java.lang.Integer.TYPE, java.lang.Long.TYPE, java.lang.Short.TYPE, java.lang.Byte.TYPE -> 0
        java.lang.Double.TYPE, java.lang.Float.TYPE -> 0.0
        String::class.java -> ""
        else -> null
    }
}
