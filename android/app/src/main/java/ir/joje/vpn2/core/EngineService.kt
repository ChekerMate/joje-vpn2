package ir.joje.vpn2.core

import android.app.Service
import android.content.Intent
import android.os.IBinder

/**
 * Hosts one downloaded engine module per process (:engine_xray / :engine_tor
 * in manifest). Engine exposes local SOCKS5; main process sing-box TUN points
 * its outbound at that SOCKS5. Status written to a file main process reads.
 */
open class EngineService : Service() {
    companion object {
        const val ACTION_START = "ir.joje.vpn2.ENGINE_START"
        const val ACTION_STOP = "ir.joje.vpn2.ENGINE_STOP"
        const val EXTRA_MODULE = "module"
        const val EXTRA_ARG = "arg"
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private var moduleId: String = ""

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val id = intent.getStringExtra(EXTRA_MODULE).orEmpty()
                moduleId = id
                val arg = intent.getStringExtra(EXTRA_ARG).orEmpty()
                Thread {
                    val status = try {
                        val m = Modules.catalog.first { it.id == id }
                        val port = ModuleLoader.start(this, m, arg)
                        "OK:$port"
                    } catch (e: Exception) {
                        "ERR:${e.cause?.message ?: e.message}"
                    }
                    java.io.File(filesDir, "engine-$id.status").writeText(status)
                }.start()
            }
            ACTION_STOP -> {
                if (moduleId == "tor") {
                    // tor_main cannot restart in the same process after
                    // it exits, so :engine_tor must die on stop; the
                    // next Tor start gets a fresh process.
                    Thread {
                        ModuleLoader.stop()
                        stopSelf()
                        android.os.Process.killProcess(android.os.Process.myPid())
                    }.start()
                } else { ModuleLoader.stop(); stopSelf() }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() { ModuleLoader.stop(); super.onDestroy() }
}

/** One service class per engine process: each gomobile module carries its
 *  own Go runtime, so Xray/WARP/AmneziaWG must never share a process with
 *  each other or with libbox (see ENGINES.md). Manifest assigns the
 *  android:process per subclass. */
class EngineServiceXray : EngineService()
class EngineServiceWarp : EngineService()
class EngineServiceAmneziaWg : EngineService()
class EngineServiceTor : EngineService()
class EngineServiceDns : EngineService()
