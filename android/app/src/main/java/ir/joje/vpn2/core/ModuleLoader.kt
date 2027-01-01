package ir.joje.vpn2.core

import android.content.Context
import dalvik.system.DexClassLoader
import java.io.File
import java.util.zip.ZipFile

/**
 * Loads a downloaded engine module (zip: module.json + classes.dex +
 * native .so libs) in THIS process. Callers must run in a dedicated
 * android:process per engine family — gomobile AARs each embed a Go runtime
 * and collide with libbox in the main process (see ENGINES.md).
 * Entry class contract (reflection): no-arg ctor, int start(String arg)
 * returning local SOCKS5 port, void stop(), String version().
 */
object ModuleLoader {
    private var instance: Any? = null
    private var loadedId: String? = null

    fun entryClass(id: String) = when (id) {
        "xray" -> "ir.joje.module.xray.XrayModule"
        "warp" -> "ir.joje.module.warp.WarpModule"
        "amneziawg" -> "ir.joje.module.amneziawg.AmneziaWgModule"
        "tor" -> "ir.joje.module.tor.TorModule"
        "dns" -> "ir.joje.module.dns.DnsModule"
        "firefox" -> "ir.joje.module.firefox.FirefoxModule"
        "thefeed" -> "ir.joje.module.thefeed.ThefeedModule"
        "mihomo" -> "ir.joje.module.mihomo.MihomoModule"
        "psiphon" -> "ir.joje.module.psiphon.PsiphonModule"
        "openvpn" -> "ir.joje.module.openvpn.OpenVpnModule"
        "openconnect" -> "ir.joje.module.openconnect.OpenConnectModule"
        "strongswan" -> "ir.joje.module.strongswan.StrongSwanModule"
        else -> null
    }

    /** Unzip module, mark dex read-only (Android 14+), load entry class. */
    fun load(ctx: Context, m: Modules.Module): Any {
        if (loadedId == m.id && instance != null) return instance!!
        val zip = File(Modules.dir(ctx), m.file)
        require(zip.exists()) { "ماژول ${m.fa} نصب نیست" }
        val out = File(ctx.filesDir, "modules/${m.id}").apply { mkdirs() }
        ZipFile(zip).use { z ->
            val entries = z.entries()
            while (entries.hasMoreElements()) {
                val e = entries.nextElement()
                if (e.isDirectory) continue
                val target = File(out, e.name)
                require(target.canonicalPath.startsWith(out.canonicalPath)) { "مسیر نامعتبر در ماژول" }
                target.parentFile?.mkdirs()
                z.getInputStream(e).use { input -> target.outputStream().use { input.copyTo(it) } }
            }
        }
        val dex = File(out, "classes.dex")
        dex.setReadOnly()
        val nativeDir = File(out, "lib/arm64-v8a").absolutePath
        val loader = DexClassLoader(dex.absolutePath, null, nativeDir, ctx.classLoader)
        val cls = loader.loadClass(entryClass(m.id) ?: error("ماژول ناشناخته"))
        instance = cls.getDeclaredConstructor().newInstance()
        runCatching { instance!!.javaClass.getMethod("setContext", Context::class.java).invoke(instance, ctx) }
        loadedId = m.id
        return instance!!
    }

    fun start(ctx: Context, m: Modules.Module, arg: String): Int {
        val inst = load(ctx, m)
        return inst.javaClass.getMethod("start", String::class.java).invoke(inst, arg) as Int
    }

    /** Reflective no-arg call on loaded module (e.g. firefox proxyAddress). */
    fun call(method: String): Any? =
        instance?.javaClass?.getMethod(method)?.invoke(instance)

    fun stop() {
        try { instance?.javaClass?.getMethod("stop")?.invoke(instance) } catch (e: Exception) { }
    }
}
