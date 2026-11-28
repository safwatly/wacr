package app.wacr.android

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.telephony.TelephonyManager
import app.wacr.core.CallGuard

/**
 * Busy when the phone has a cellular call (TelephonyManager) or any call-like audio session
 * (covers WhatsApp and other VoIP calls). Fails closed: without READ_PHONE_STATE it reports busy.
 */
class AndroidCallGuard(private val ctx: Context) : CallGuard {
    override fun busyReason(): String? {
        if (ctx.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            return "no_read_phone_state_permission"
        }
        val tm = ctx.getSystemService(TelephonyManager::class.java)
        @Suppress("DEPRECATION")
        val cs = try {
            tm?.callState ?: TelephonyManager.CALL_STATE_IDLE
        } catch (_: SecurityException) {
            return "call_state_unreadable"
        }
        if (cs != TelephonyManager.CALL_STATE_IDLE) return "call_state=$cs"
        val am = ctx.getSystemService(AudioManager::class.java)
        val mode = am?.mode ?: AudioManager.MODE_NORMAL
        if (mode != AudioManager.MODE_NORMAL) return "audio_mode=$mode"
        return null
    }
}
