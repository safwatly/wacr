package app.wacr.android

import android.content.Context
import android.content.SharedPreferences
import app.wacr.core.BindHosts
import app.wacr.core.RelayUrl
import app.wacr.core.WA_PKGS
import java.security.SecureRandom

/** All user settings. Nothing here ships with a value that points at a real host, number or key. */
class Config(ctx: Context) {
    private val p: SharedPreferences = ctx.getSharedPreferences("wacr", Context.MODE_PRIVATE)

    var webhookUrl: String
        get() = p.getString("webhook_url", "") ?: ""
        set(v) {
            val t = v.trim()
            val ok = t.isEmpty() || t.startsWith("https://") || t.startsWith("http://")
            p.edit().putString("webhook_url", if (ok) t else "").apply()
        }
    var webhookKey: String
        get() = p.getString("webhook_key", "") ?: ""
        set(v) = p.edit().putString("webhook_key", v.trim()).apply()
    /** Empty means the phone does not dial out. No environment override. */
    var relayUrl: String
        get() = p.getString("relay_url", "") ?: ""
        set(v) = p.edit().putString("relay_url", RelayUrl.normalize(v)).apply()
    /** 127.0.0.1 by default: only apps on the phone can reach the API until you choose an interface. */
    var bindHost: String
        get() = BindHosts.normalize(p.getString("bind_host", "127.0.0.1"))
        set(v) = p.edit().putString("bind_host", BindHosts.normalize(v)).apply()
    var port: Int
        get() = p.getInt("port", 8765)
        set(v) = p.edit().putInt("port", v.coerceIn(1024, 65535)).apply()
    var minSendGapS: Long
        get() = p.getLong("min_send_gap_s", 90)
        set(v) = p.edit().putLong("min_send_gap_s", v.coerceAtLeast(10)).apply()
    var dailyCap: Int
        get() = p.getInt("daily_cap", 30)
        set(v) = p.edit().putInt("daily_cap", v.coerceIn(1, 500)).apply()
    /** Comma separated digits. Empty = any number. */
    var allowedTargets: List<String>
        get() = split(p.getString("allowed_targets", ""))
        set(v) = p.edit().putString("allowed_targets", v.joinToString(",")).apply()
    var denylist: List<String>
        get() = split(p.getString("denylist", ""))
        set(v) = p.edit().putString("denylist", v.joinToString(",")).apply()
    /** Your own number, used for contact "self". */
    var selfNumber: String
        get() = p.getString("self_number", "") ?: ""
        set(v) = p.edit().putString("self_number", v.filter { it.isDigit() }).apply()
    var waPackage: String
        get() = p.getString("wa_package", "com.whatsapp") ?: "com.whatsapp"
        set(v) {
            val t = v.trim()
            p.edit().putString("wa_package", if (t in WA_PKGS) t else "com.whatsapp").apply()
        }

    /** Bearer token for the local API, made on first run. Only shown inside the app. */
    val token: String
        get() = p.getString("api_token", null) ?: regenerateToken()

    fun regenerateToken(): String {
        val b = ByteArray(24)
        SecureRandom().nextBytes(b)
        val t = b.joinToString("") { "%02x".format(it) }
        p.edit().putString("api_token", t).commit()
        return t
    }

    private fun split(s: String?) = (s ?: "").split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }
}
