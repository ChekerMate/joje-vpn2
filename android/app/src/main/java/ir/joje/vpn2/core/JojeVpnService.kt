package ir.joje.vpn2.core

import android.content.Intent
import android.net.VpnService

/**
 * TUN owner for sing-box (libbox). Pattern from MLM reverse engineering:
 * engine gets TUN fd via PlatformInterface.openTun, sockets protect()ed
 * via autoDetectInterfaceControl. WireGuard runs its own VpnService.
 */
class JojeVpnService : VpnService() {
    companion object {
        const val ACTION_START_SINGBOX = "ir.joje.vpn2.START_SINGBOX"
        const val ACTION_STOP = "ir.joje.vpn2.STOP"
        const val EXTRA_CONFIG = "config"
        @Volatile var lastStatus: String = ""
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_SINGBOX -> {
                val config = intent.getStringExtra(EXTRA_CONFIG).orEmpty()
                Thread {
                    lastStatus = LibboxBridge.start(this, config)
                    if (!LibboxBridge.isBundled()) stopSelf()
                }.start()
            }
            ACTION_STOP -> { LibboxBridge.stop(); stopSelf() }
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onRevoke() { LibboxBridge.stop(); super.onRevoke() }
    override fun onDestroy() { LibboxBridge.stop(); super.onDestroy() }
}
