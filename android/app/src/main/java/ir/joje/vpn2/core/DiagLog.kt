package ir.joje.vpn2.core

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** In-app diagnostics ring buffer (راهنما page, copy button).
 *  NEVER log config contents, keys, or full subscription URLs (they carry
 *  UUIDs) — callers pass only event names, counts and error messages. */
object DiagLog {
    private val lines = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
    @Volatile var lastError: String = ""
        private set

    @Synchronized
    fun log(msg: String) {
        lines.addLast("[${fmt.format(Date())}] $msg")
        while (lines.size > 120) lines.removeFirst()
    }

    @Synchronized
    fun error(msg: String) {
        lastError = msg
        log("❌ $msg")
    }

    @Synchronized
    fun dump(): String =
        if (lines.isEmpty()) "(هنوز لاگی نیست)" else lines.joinToString("\n")

    /** Mask anything URL-like / long-token-like before it reaches the log. */
    fun safe(s: String?): String {
        var t = (s ?: "").replace(Regex("https?://\\S+"), "<url>")
        t = t.replace(Regex("[A-Za-z0-9+/=_-]{32,}"), "<token>")
        return t.take(300)
    }
}
