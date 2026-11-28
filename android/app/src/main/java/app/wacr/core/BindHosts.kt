package app.wacr.core

import java.net.Inet6Address
import java.net.InetAddress

/** Bind addresses the local API may listen on. Hostnames are refused so a value cannot trigger DNS. */
object BindHosts {
    private val V4 = Regex(
        """^((25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)\.){3}(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)$""",
    )

    fun isAllowed(raw: String?): Boolean {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return false
        if (s.equals("localhost", ignoreCase = true)) return true
        return isNumericAddress(s)
    }

    /** Empty or illegal values fall back to loopback. */
    fun normalize(raw: String?): String {
        val s = raw?.trim().orEmpty()
        return if (isAllowed(s)) s else "127.0.0.1"
    }

    internal fun isNumericAddress(s: String): Boolean {
        if (s in setOf("0.0.0.0", "127.0.0.1", "::", "::1")) return true
        if (V4.matches(s)) return true
        if (':' !in s) return false
        if (s.any { it !in "0123456789abcdefABCDEF:" }) return false
        return try {
            InetAddress.getByName(s) is Inet6Address
        } catch (_: Exception) {
            false
        }
    }
}
