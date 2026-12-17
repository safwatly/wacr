package app.wacr.android

import android.content.Context
import android.net.Uri
import app.wacr.core.VoiceSlot
import java.io.ByteArrayOutputStream
import java.io.InputStream

/** Copies a shared voice note into memory while a voice_note call is armed. Drops anything else. */
object VoiceInbox {
    private val slot = VoiceSlot()
    const val MAX_BYTES = 8 * 1024 * 1024

    fun arm() = slot.arm()
    fun cancel() = slot.cancel()
    fun peek() = slot.peek()
    fun await(timeoutMs: Long) = slot.await(timeoutMs)

    fun accept(ctx: Context, uri: Uri?, mime: String?): Boolean {
        if (!slot.isArmed() || uri == null) return false
        val claimed = mime?.lowercase()?.takeIf { it.startsWith("audio/") }
        val bytes = try {
            ctx.contentResolver.openInputStream(uri)?.use { readLimited(it, MAX_BYTES) }
        } catch (_: Exception) {
            null
        } ?: return false
        val type = claimed ?: sniff(bytes) ?: return false
        return slot.offer(bytes, type)
    }

    fun sniff(bytes: ByteArray): String? {
        if (bytes.size >= 4 &&
            bytes[0] == 'O'.code.toByte() && bytes[1] == 'g'.code.toByte() &&
            bytes[2] == 'g'.code.toByte() && bytes[3] == 'S'.code.toByte()
        ) {
            return "audio/ogg"
        }
        if (bytes.size >= 3 && bytes[0] == 'I'.code.toByte() && bytes[1] == 'D'.code.toByte() && bytes[2] == '3'.code.toByte()) {
            return "audio/mpeg"
        }
        return null
    }

    private fun readLimited(input: InputStream, max: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > max) return null
            out.write(buf, 0, n)
        }
        return if (total == 0) null else out.toByteArray()
    }
}
