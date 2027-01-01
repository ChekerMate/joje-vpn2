package ir.joje.vpn2.core

import android.content.Context
import android.content.Intent
import android.util.Base64
import com.jcraft.jsch.ChannelDirectTCPIP
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.UIKeyboardInteractive
import com.jcraft.jsch.UserInfo
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * SSH engine (bundled, pure Java JSch mwiede fork — no Go-runtime clash with
 * libbox, see ENGINES.md). SSH gives TCP only, so the shape mirrors
 * [ModuleCore]: JSch session -> our own local SOCKS5 dynamic forwarder
 * (127.0.0.1, ephemeral port) -> sing-box owns the TUN and outbounds to that
 * SOCKS5 via [XrayConfig.singBoxSocksConfig]. DNS still resolves through the
 * sing-box DoH detour in that config; UDP apps cannot work over SSH
 * (direct-tcpip is TCP-only) and SOCKS5 UDP ASSOCIATE is refused honestly.
 *
 * Host keys are trust-on-first-use but never silent: with no stored key (or a
 * changed key) the connection is aborted, [pendingHostKey] holds the
 * fingerprint for the UI to show, and nothing is stored until the user
 * approves via [hostKeyDecision] (synchronous callback, IO thread) or
 * [trustPendingHostKey] + retry. StrictHostKeyChecking stays "yes".
 */
object SshCore {

    data class SshProfile(
        val host: String,
        val port: Int = 22,
        val user: String,
        val password: String? = null,
        /** PEM private key text (OpenSSH or PKCS#8/PKCS#1 as JSch accepts). */
        val privateKeyPem: String? = null,
        val passphrase: String? = null,
        val remark: String = "",
    )

    /** A host key waiting for the user's explicit trust decision. */
    data class PendingHostKey(
        val host: String,
        val port: Int,
        val keyType: String,
        /** OpenSSH-style "SHA256:…" fingerprint to show/compare out of band. */
        val fingerprint: String,
        /** false = first use; true = key CHANGED vs stored (possible MITM). */
        val changed: Boolean,
    )

    @Volatile var state: CoreState = CoreState.STOPPED
        private set
    /** Local SOCKS5 port while running, -1 otherwise. */
    @Volatile var socksPort: Int = -1
        private set
    @Volatile var connectedHostPort: String? = null
        private set
    @Volatile var pendingHostKey: PendingHostKey? = null
        private set

    /**
     * Optional synchronous trust prompt. Called on the IO thread during
     * [start] when a first-use/changed host key appears; return true to store
     * it and retry once. Null (default) = abort and surface [pendingHostKey].
     */
    @Volatile var hostKeyDecision: ((PendingHostKey) -> Boolean)? = null

    private var pendingKeyBytes: ByteArray? = null
    @Volatile private var session: Session? = null
    @Volatile private var socks: Socks5Server? = null

    fun isRunning(): Boolean = session?.isConnected == true && socks != null

    // ------------------------------------------------------------------ parse

    fun isSshLink(raw: String): Boolean = raw.trim().startsWith("ssh://", ignoreCase = true)

    /**
     * Accepts:
     *  - `ssh://user:pass@host:port#remark` (user/pass percent-encoded,
     *    IPv6 as `[::1]:22`, optional `?password=…&passphrase=…`)
     *  - field lines: `host=… port=… user=… password=… passphrase=…`
     *    (also `key: value`), with an optional PEM private-key block anywhere
     *  - `user@host[:port]` (password/key must then come from field lines)
     * @throws IllegalArgumentException with a Persian message.
     */
    fun parse(raw: String): SshProfile {
        val t = raw.trim()
        if (t.isEmpty()) throw IllegalArgumentException("کانفیگ SSH خالی است")
        val p = when {
            isSshLink(t) -> parseLink(t)
            t.contains('=') || t.contains("-----BEGIN") || t.lines().size > 1 -> parseFields(t)
            t.contains('@') -> parseLink("ssh://$t")
            else -> throw IllegalArgumentException(
                "فرمت SSH شناخته نشد؛ ssh://user:pass@host:port یا خط‌های host=/user=/password= بده")
        }
        if (p.host.isBlank() || p.host.any { it.isWhitespace() })
            throw IllegalArgumentException("هاست SSH خالی یا خراب است")
        if (p.port !in 1..65535) throw IllegalArgumentException("پورت SSH خراب است: ${p.port}")
        if (p.user.isBlank()) throw IllegalArgumentException("نام کاربری SSH خالی است")
        if (p.password.isNullOrEmpty() && p.privateKeyPem.isNullOrBlank())
            throw IllegalArgumentException("برای SSH رمز یا کلید خصوصی لازم است")
        return p
    }

    private fun parseLink(t: String): SshProfile {
        val remark = pctDecode(t.substringAfter('#', ""))
        val rest = t.substringBefore('#').substringAfter("://")
        val query = rest.substringAfter('?', "")
        val main = rest.substringBefore('?')
        val params = query.split('&').filter { it.contains('=') }
            .associate { it.substringBefore('=') to pctDecode(it.substringAfter('=')) }
        val userInfo = main.substringBeforeLast('@', "")
        val hostPort = main.substringAfterLast('@')
        val user = pctDecode(userInfo.substringBefore(':'))
        val pass = userInfo.substringAfter(':', "").takeIf { it.isNotEmpty() }?.let { pctDecode(it) }
        val (host, port) = splitHostPort(hostPort, 22)
        return SshProfile(
            host = host, port = port, user = user,
            password = pass ?: params["password"] ?: params["pass"],
            passphrase = params["passphrase"],
            remark = remark,
        )
    }

    private fun parseFields(t: String): SshProfile {
        // Pull a PEM block out first so its lines are not parsed as fields.
        var pem: String? = null
        var body = t
        val begin = t.indexOf("-----BEGIN")
        if (begin >= 0) {
            val endMarker = "-----END"
            val end = t.indexOf(endMarker, begin)
            if (end >= 0) {
                val close = t.indexOf("-----", end + endMarker.length)
                if (close >= 0) {
                    pem = t.substring(begin, close + 5).trim()
                    body = t.removeRange(begin, close + 5)
                }
            }
        }
        val fields = HashMap<String, String>()
        for (line in body.lines()) {
            val s = line.trim()
            if (s.isEmpty() || s.startsWith("#")) continue
            val sep = s.indexOfFirst { it == '=' || it == ':' }
            if (sep <= 0) continue
            fields[s.substring(0, sep).trim().lowercase()] = s.substring(sep + 1).trim()
        }
        fun f(vararg keys: String) = keys.firstNotNullOfOrNull { fields[it]?.takeIf { v -> v.isNotEmpty() } }
        val keyField = f("privatekey", "private_key", "key", "identity")
            ?.replace("\\n", "\n")?.takeIf { it.contains("-----BEGIN") }
        return SshProfile(
            host = f("host", "server", "address") ?: "",
            port = f("port")?.toIntOrNull() ?: 22,
            user = f("user", "username", "login") ?: "",
            password = f("password", "pass", "passwd"),
            privateKeyPem = pem ?: keyField,
            passphrase = f("passphrase", "keypassphrase"),
            remark = f("remark", "name") ?: "",
        )
    }

    private fun splitHostPort(hostPort: String, defaultPort: Int): Pair<String, Int> {
        val s = hostPort.trim().removeSuffix("/")
        if (s.startsWith("[")) { // [IPv6]:port
            val close = s.indexOf(']')
            if (close < 0) throw IllegalArgumentException("آدرس IPv6 خراب است")
            val host = s.substring(1, close)
            val port = s.substring(close + 1).removePrefix(":").toIntOrNull() ?: defaultPort
            return host to port
        }
        val idx = s.lastIndexOf(':')
        if (idx < 0) return s to defaultPort
        val port = s.substring(idx + 1).toIntOrNull() ?: return s to defaultPort
        return s.substring(0, idx) to port
    }

    /** Percent-decode only ('+' stays literal, unlike URLDecoder — passwords). */
    private fun pctDecode(s: String): String {
        if (!s.contains('%')) return s
        val out = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < s.length) {
            if (s[i] == '%' && i + 2 < s.length) {
                val v = s.substring(i + 1, i + 3).toIntOrNull(16)
                if (v != null) { out.write(v); i += 3; continue }
            }
            out.write(s[i].toString().toByteArray(Charsets.UTF_8)); i++
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    // ------------------------------------------------------------- host keys

    private fun prefs(context: Context) =
        context.getSharedPreferences("ssh_known_hosts", Context.MODE_PRIVATE)

    private fun storageKey(host: String, port: Int) = "${host.lowercase()}:$port"

    /** Stored fingerprint for UI display, or null if never trusted. */
    fun storedFingerprint(context: Context, host: String, port: Int): String? {
        val v = prefs(context).getString(storageKey(host, port), null) ?: return null
        val b64 = v.substringAfter(' ', "")
        if (b64.isEmpty()) return null
        return fingerprint(Base64.decode(b64, Base64.DEFAULT))
    }

    fun forgetHostKey(context: Context, host: String, port: Int) {
        prefs(context).edit().remove(storageKey(host, port)).apply()
    }

    /**
     * Store the pending first-use/changed key after the user approved it in
     * the UI. Caller then retries [start]. False if nothing is pending.
     */
    fun trustPendingHostKey(context: Context): Boolean {
        val p = pendingHostKey ?: return false
        val key = pendingKeyBytes ?: return false
        storeHostKey(context, p.host, p.port, p.keyType, key)
        pendingHostKey = null
        pendingKeyBytes = null
        DiagLog.log("SSH: کلید هاست ${p.host}:${p.port} با تأیید کاربر ذخیره شد (${p.fingerprint})")
        return true
    }

    private fun storeHostKey(context: Context, host: String, port: Int, type: String, key: ByteArray) {
        prefs(context).edit()
            .putString(storageKey(host, port),
                "$type ${Base64.encodeToString(key, Base64.NO_WRAP)}")
            .apply()
    }

    internal fun fingerprint(key: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(key)
        return "SHA256:" + Base64.encodeToString(digest, Base64.NO_WRAP).trimEnd('=')
    }

    /** Key algorithm name is the first length-prefixed string in the blob. */
    internal fun keyTypeOf(key: ByteArray): String {
        if (key.size < 4) return "unknown"
        val len = ((key[0].toInt() and 0xff) shl 24) or ((key[1].toInt() and 0xff) shl 16) or
            ((key[2].toInt() and 0xff) shl 8) or (key[3].toInt() and 0xff)
        if (len <= 0 || 4 + len > key.size) return "unknown"
        return String(key, 4, len, Charsets.US_ASCII)
    }

    /**
     * Single-server repository: identity is the profile's host:port (JSch's
     * host string varies with port/alias), comparison is on raw key bytes.
     * Unknown/changed keys are captured into [pendingHostKey] and refused.
     */
    private class PrefsHostKeyRepository(
        private val context: Context,
        private val profile: SshProfile,
        private val onCandidate: (PendingHostKey, ByteArray) -> Unit,
    ) : HostKeyRepository {
        override fun check(host: String, key: ByteArray): Int {
            val stored = prefsOf(context)
                .getString("${profile.host.lowercase()}:${profile.port}", null)
            val storedKey = stored?.substringAfter(' ', "")
                ?.takeIf { it.isNotEmpty() }
                ?.let { runCatching { Base64.decode(it, Base64.DEFAULT) }.getOrNull() }
            return when {
                storedKey == null -> {
                    onCandidate(pending(profile, key, changed = false), key)
                    HostKeyRepository.NOT_INCLUDED
                }
                storedKey.contentEquals(key) -> HostKeyRepository.OK
                else -> {
                    onCandidate(pending(profile, key, changed = true), key)
                    HostKeyRepository.CHANGED
                }
            }
        }

        override fun add(hostkey: HostKey, ui: UserInfo?) {
            // Only reached if JSch itself adds after a prompt; our prompt
            // always refuses, so this is a belt-and-braces store path.
            val key = runCatching { Base64.decode(hostkey.key, Base64.DEFAULT) }.getOrNull() ?: return
            prefsOf(context).edit()
                .putString("${profile.host.lowercase()}:${profile.port}",
                    "${hostkey.type} ${Base64.encodeToString(key, Base64.NO_WRAP)}")
                .apply()
        }

        override fun remove(host: String, type: String?) {
            prefsOf(context).edit()
                .remove("${profile.host.lowercase()}:${profile.port}").apply()
        }

        override fun remove(host: String, type: String?, key: ByteArray?) = remove(host, type)

        override fun getKnownHostsRepositoryID(): String = "joje-ssh-prefs"

        override fun getHostKey(): Array<HostKey> {
            val stored = prefsOf(context)
                .getString("${profile.host.lowercase()}:${profile.port}", null) ?: return emptyArray()
            val key = runCatching {
                Base64.decode(stored.substringAfter(' ', ""), Base64.DEFAULT)
            }.getOrNull() ?: return emptyArray()
            return arrayOf(HostKey(profile.host, key))
        }

        override fun getHostKey(host: String, type: String?): Array<HostKey> = getHostKey()

        private fun pending(p: SshProfile, key: ByteArray, changed: Boolean) = PendingHostKey(
            host = p.host, port = p.port, keyType = keyTypeOf(key),
            fingerprint = fingerprint(key), changed = changed,
        )

        private fun prefsOf(c: Context) =
            c.getSharedPreferences("ssh_known_hosts", Context.MODE_PRIVATE)
    }

    /** Password / keyboard-interactive answers; never approves a host key. */
    private class SshUserInfo(private val p: SshProfile) : UserInfo, UIKeyboardInteractive {
        override fun getPassphrase(): String? = p.passphrase
        override fun getPassword(): String? = p.password
        override fun promptPassword(message: String?): Boolean = !p.password.isNullOrEmpty()
        override fun promptPassphrase(message: String?): Boolean = !p.passphrase.isNullOrEmpty()
        override fun promptYesNo(message: String?): Boolean = false // TOFU is ours, above
        override fun showMessage(message: String?) {
            DiagLog.log("SSH سرور: ${DiagLog.safe(message)}")
        }
        override fun promptKeyboardInteractive(
            destination: String?, name: String?, instruction: String?,
            prompt: Array<out String>?, echo: BooleanArray?,
        ): Array<String>? {
            val pw = p.password ?: return null
            // PAM keyboard-interactive is how many servers ask for the password.
            return Array(prompt?.size ?: 1) { pw }
        }
    }

    // ----------------------------------------------------------------- start

    suspend fun start(context: Context, profile: Profile): String = start(context, profile.raw)

    suspend fun start(context: Context, raw: String): String {
        val p = try {
            parse(raw)
        } catch (e: IllegalArgumentException) {
            state = CoreState.ERROR
            return "کانفیگ SSH خراب است: ${e.message}"
        }
        return start(context, p)
    }

    suspend fun start(context: Context, p: SshProfile): String = withContext(Dispatchers.IO) {
        stopInternal()
        state = CoreState.STARTING
        pendingHostKey = null
        pendingKeyBytes = null
        DiagLog.log("SSH: اتصال به ${p.host}:${p.port} …")

        var sess: Session? = null
        var attempt = 0
        while (sess == null) {
            attempt++
            try {
                sess = connectSession(context, p)
            } catch (e: Exception) {
                val pending = pendingHostKey
                if (pending != null && attempt == 1) {
                    // First-use / changed host key: ask, never silently trust.
                    val decision = hostKeyDecision
                    if (decision != null && runCatching { decision(pending) }.getOrDefault(false)) {
                        trustPendingHostKey(context)
                        continue
                    }
                    state = CoreState.STOPPED
                    DiagLog.log("SSH: کلید هاست ${if (pending.changed) "عوض شده" else "ناشناخته"} — منتظر تأیید کاربر")
                    return@withContext hostKeyPromptMessage(pending)
                }
                state = CoreState.ERROR
                val msg = mapError(p, e)
                DiagLog.error(msg)
                return@withContext msg
            }
        }

        val connected = sess ?: return@withContext "اتصال SSH نشد" // loop only exits connected
        val server = try {
            Socks5Server(connected) { onSessionDead() }.also { it.start() }
        } catch (e: Exception) {
            runCatching { connected.disconnect() }
            state = CoreState.ERROR
            return@withContext "ساکس محلی SSH بالا نیامد: ${DiagLog.safe(e.message)}"
        }
        session = connected
        socks = server
        socksPort = server.port
        connectedHostPort = "${p.host}:${p.port}"
        val fp = runCatching { fingerprint(Base64.decode(connected.hostKey.key, Base64.DEFAULT)) }
            .getOrDefault("?")
        DiagLog.log("SSH: وصل شد، ساکس 127.0.0.1:${server.port}، کلید هاست $fp")

        // TUN via sing-box -> our SOCKS5 (same handoff as ModuleCore).
        JojeVpnService.lastStatus = ""
        context.startService(Intent(context, JojeVpnService::class.java).apply {
            action = JojeVpnService.ACTION_START_SINGBOX
            putExtra(JojeVpnService.EXTRA_CONFIG, XrayConfig.singBoxSocksConfig(server.port))
        })
        repeat(50) {
            if (JojeVpnService.lastStatus.isNotEmpty()) {
                val s = JojeVpnService.lastStatus
                if (s.contains("✅")) {
                    state = CoreState.RUNNING
                    return@withContext "SSH وصل شد ✅ (${p.host}:${p.port})"
                }
                // TUN failed (e.g. libbox not bundled): do not claim success,
                // and do not leave a dangling SSH session behind.
                stopInternal()
                state = CoreState.ERROR
                DiagLog.error("SSH: TUN بالا نیامد — $s")
                return@withContext "$s (SSH هم قطع شد)"
            }
            delay(200)
        }
        state = CoreState.STARTING
        "SSH وصل است (${p.host}:${p.port})؛ TUN در حال اتصال است…"
    }

    private fun hostKeyPromptMessage(p: PendingHostKey): String =
        if (p.changed)
            "⚠️ کلید هاست SSH عوض شده است (${p.host}:${p.port})! ممکن است حمله MITM باشد. " +
                "اثر انگشت جدید ${p.keyType} ${p.fingerprint} — اگر مطمئنی سرور عوض شده، تأییدش کن و دوباره وصل شو."
        else
            "کلید هاست SSH برای اولین بار دیده شد (${p.host}:${p.port}). " +
                "اثر انگشت ${p.keyType} ${p.fingerprint} — با سرور مقایسه و تأییدش کن، بعد دوباره وصل شو."

    private fun connectSession(context: Context, p: SshProfile): Session {
        val jsch = JSch()
        jsch.setHostKeyRepository(PrefsHostKeyRepository(context, p) { pending, key ->
            pendingHostKey = pending
            pendingKeyBytes = key.copyOf()
        })
        if (!p.privateKeyPem.isNullOrBlank()) {
            jsch.addIdentity(
                "joje-ssh",
                p.privateKeyPem.toByteArray(Charsets.UTF_8),
                null,
                p.passphrase?.toByteArray(Charsets.UTF_8),
            )
        }
        val sess = jsch.getSession(p.user, p.host, p.port)
        sess.setUserInfo(SshUserInfo(p))
        if (!p.password.isNullOrEmpty()) sess.setPassword(p.password.toByteArray(Charsets.UTF_8))
        sess.setConfig("StrictHostKeyChecking", "yes")
        sess.setConfig(
            "PreferredAuthentications",
            if (!p.privateKeyPem.isNullOrBlank())
                "publickey,password,keyboard-interactive"
            else
                "password,keyboard-interactive",
        )
        sess.setServerAliveInterval(30_000)
        sess.setServerAliveCountMax(3)
        sess.connect(15_000)
        return sess
    }

    private fun mapError(p: SshProfile, e: Exception): String {
        var cause: Throwable? = e
        while (cause != null) {
            when (cause) {
                is UnknownHostException ->
                    return "دامنه SSH پیدا نشد (${p.host})؛ اینترنت/فیلتر یا اشتباه تایپی."
                is SocketTimeoutException ->
                    return "اتصال SSH به ${p.host}:${p.port} تایم‌اوت شد؛ سرور یا پورت را چک کن."
                is java.net.ConnectException ->
                    return "سرور SSH رد کرد (${p.host}:${p.port})؛ پورت یا فایروال را چک کن."
            }
            cause = cause.cause
        }
        val m = e.message.orEmpty()
        return when {
            m.contains("Auth fail", ignoreCase = true) ->
                "ورود SSH رد شد؛ رمز/کلید یا نام کاربری اشتباه است (${p.host}:${p.port})."
            m.contains("privatekey", ignoreCase = true) || m.contains("invalid privatekey", true) ->
                "کلید خصوصی SSH خوانده نشد؛ فرمت کلید یا رمز کلید (passphrase) را چک کن."
            e is JSchException -> "خطای SSH: ${DiagLog.safe(m)}"
            else -> "اتصال SSH نشد: ${DiagLog.safe(m.ifEmpty { e.javaClass.simpleName })}"
        }
    }

    private fun onSessionDead() {
        if (state == CoreState.RUNNING || state == CoreState.STARTING) {
            state = CoreState.ERROR
            DiagLog.error("SSH: اتصال به سرور قطع شد؛ دوباره وصل شو")
        }
        stopInternal()
    }

    // ------------------------------------------------------------------ stop

    suspend fun stop(context: Context): String {
        stopInternal()
        context.startService(Intent(context, JojeVpnService::class.java).apply {
            action = JojeVpnService.ACTION_STOP
        })
        state = CoreState.STOPPED
        return "SSH قطع شد"
    }

    private fun stopInternal() {
        runCatching { socks?.close() }
        socks = null
        runCatching { session?.disconnect() }
        session = null
        socksPort = -1
        connectedHostPort = null
    }

    // ------------------------------------------------- SOCKS5 dynamic forward

    /**
     * Minimal SOCKS5 server (RFC 1928, CONNECT only, no-auth, loopback only)
     * forwarding each connection through an SSH direct-tcpip channel — the
     * dynamic-forwarding equivalent of `ssh -D`. Implemented here because
     * JSch's setPortForwardingL is a fixed host:port forward, not SOCKS.
     */
    private class Socks5Server(
        private val session: Session,
        private val onSessionDead: () -> Unit,
    ) {
        private val serverSocket = ServerSocket()
        val port: Int get() = serverSocket.localPort
        @Volatile private var closed = false
        private val pool = Executors.newCachedThreadPool(ThreadFactory { r ->
            Thread(r, "ssh-socks").apply { isDaemon = true }
        })

        fun start() {
            serverSocket.reuseAddress = true
            serverSocket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
            serverSocket.soTimeout = 1_000 // poll session liveness between accepts
            Thread({ acceptLoop() }, "ssh-socks-accept").apply { isDaemon = true }.start()
        }

        fun close() {
            closed = true
            runCatching { serverSocket.close() }
            pool.shutdownNow()
        }

        private fun acceptLoop() {
            while (!closed) {
                val client = try {
                    serverSocket.accept()
                } catch (e: SocketTimeoutException) {
                    if (!session.isConnected) {
                        if (!closed) onSessionDead()
                        return
                    }
                    continue
                } catch (e: IOException) {
                    if (!closed) DiagLog.log("SSH ساکس: accept خطا داد: ${DiagLog.safe(e.message)}")
                    return
                }
                runCatching { pool.execute { handle(client) } }
                    .onFailure { runCatching { client.close() } }
            }
        }

        private fun handle(client: Socket) {
            var channel: ChannelDirectTCPIP? = null
            try {
                client.soTimeout = 30_000 // handshake deadline; cleared after
                val input = client.getInputStream()
                val output = client.getOutputStream()

                // Greeting: VER, NMETHODS, METHODS…
                val head = readFully(input, 2)
                if (head[0].toInt() != 5) return
                val methods = readFully(input, head[1].toInt() and 0xff)
                if (methods.none { it.toInt() == 0 }) { // no-auth not offered
                    output.write(byteArrayOf(5, 0xFF.toByte())); output.flush(); return
                }
                output.write(byteArrayOf(5, 0)); output.flush()

                // Request: VER, CMD, RSV, ATYP, DST.ADDR, DST.PORT
                val req = readFully(input, 4)
                if (req[0].toInt() != 5) return
                val cmd = req[1].toInt()
                val atyp = req[3].toInt()
                val dstHost = when (atyp) {
                    1 -> InetAddress.getByAddress(readFully(input, 4)).hostAddress
                    3 -> String(readFully(input, input.read().also {
                        if (it < 0) throw IOException("eof")
                    }), Charsets.UTF_8)
                    4 -> InetAddress.getByAddress(readFully(input, 16)).hostAddress
                    else -> { reply(output, 8); return } // address type not supported
                }
                val portBytes = readFully(input, 2)
                val dstPort = ((portBytes[0].toInt() and 0xff) shl 8) or
                    (portBytes[1].toInt() and 0xff)
                if (cmd != 1) { // CONNECT only; UDP ASSOCIATE cannot ride SSH
                    reply(output, 7); return
                }
                if (!session.isConnected) { reply(output, 1); return }

                val ch = session.openChannel("direct-tcpip") as ChannelDirectTCPIP
                channel = ch
                ch.setHost(dstHost)
                ch.setPort(dstPort)
                ch.setOrgIPAddress(client.inetAddress?.hostAddress ?: "127.0.0.1")
                ch.setOrgPort(client.port)
                // Streams must be obtained before connect(); we pump ourselves
                // so the SOCKS reply precedes any remote banner bytes.
                val chanIn = ch.inputStream
                val chanOut = ch.outputStream
                try {
                    ch.connect(15_000)
                } catch (e: Exception) {
                    reply(output, 4) // host unreachable / channel open refused
                    return
                }
                reply(output, 0)
                client.soTimeout = 0

                val down = Thread {
                    try {
                        pump(chanIn, output)
                    } catch (e: Exception) { /* peer gone */ }
                    runCatching { client.shutdownOutput() }
                    runCatching { client.shutdownInput() } // unblock the up pump
                }.apply { isDaemon = true; start() }

                try {
                    pump(input, chanOut)
                } catch (e: Exception) { /* peer gone */ }
                runCatching { chanOut.close() } // SSH EOF, lets remote finish
                down.join(30_000)
            } catch (e: Exception) {
                // Handshake EOF/timeout or dead session: just drop the client.
            } finally {
                runCatching { channel?.disconnect() }
                runCatching { client.close() }
            }
        }

        private fun reply(output: OutputStream, code: Int) {
            // VER, REP, RSV, ATYP=IPv4, BND.ADDR 0.0.0.0, BND.PORT 0
            output.write(byteArrayOf(5, code.toByte(), 0, 1, 0, 0, 0, 0, 0, 0))
            output.flush()
        }

        private fun readFully(input: InputStream, n: Int): ByteArray {
            val buf = ByteArray(n)
            var off = 0
            while (off < n) {
                val r = input.read(buf, off, n - off)
                if (r < 0) throw IOException("eof")
                off += r
            }
            return buf
        }

        private fun pump(from: InputStream, to: OutputStream) {
            val buf = ByteArray(32 * 1024)
            while (true) {
                val r = from.read(buf)
                if (r < 0) break
                to.write(buf, 0, r)
                to.flush()
            }
        }
    }
}
