package ir.joje.vpn2.core

/**
 * OpenVPN native bridge (Phase 1, core B).
 *
 * MLM VPN uses official OpenVPN 3 (MPL-2.0) via JNI in its own service.
 * Neither openvpn3 nor ics-openvpn publishes a stable Maven artifact, so
 * the AAR is built/vendored in CI (see workflow) and dropped into app/libs/.
 * This bridge detects it by reflection and validates profiles deeply in
 * the meantime — it never fakes a tunnel.
 *
 * Known entry points checked:
 *  - net.openvpn.ovpn3.OpenVPNClient        (openvpn3 Android AAR)
 *  - de.blinkt.openvpn.core.OpenVPNService  (ics-openvpn, GPLv2)
 */
object OpenVpnBridge {
    private val ENTRY_POINTS = listOf(
        "net.openvpn.ovpn3.OpenVPNClient",
        "de.blinkt.openvpn.core.OpenVPNService",
    )

    fun bundledEntryPoint(): String? = ENTRY_POINTS.firstOrNull {
        try { Class.forName(it); true } catch (e: Throwable) { false }
    }

    fun isBundled(): Boolean = bundledEntryPoint() != null

    data class Validation(val ok: Boolean, val problems: List<String>, val summary: String)

    /** Deep .ovpn validation: what a native core would reject, caught early. */
    fun validate(raw: String): Validation {
        val lines = raw.lines().map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith(";") }
        val problems = mutableListOf<String>()
        fun has(prefix: String) = lines.any { it == prefix || it.startsWith("$prefix ") }
        if (!has("client") && !has("tls-client")) problems += "client نیست"
        val remote = lines.firstOrNull { it.startsWith("remote ") }
        if (remote == null) problems += "remote نیست"
        if (!has("dev") && !lines.any { it.startsWith("dev-type") }) problems += "dev مشخص نیست"
        val hasCa = raw.contains("<ca>") || has("ca")
        if (!hasCa) problems += "گواهی CA نیست (<ca> یا ca)"
        val hasAuth = raw.contains("<cert>") || has("cert") || has("auth-user-pass")
        if (!hasAuth) problems += "احراز هویت نیست (cert یا auth-user-pass)"
        val proto = lines.firstOrNull { it.startsWith("proto ") }?.substringAfter("proto ") ?: "udp(پیش‌فرض)"
        val summary = "remote=${remote?.removePrefix("remote ") ?: "?"} proto=$proto"
        return Validation(problems.isEmpty(), problems, summary)
    }
}
