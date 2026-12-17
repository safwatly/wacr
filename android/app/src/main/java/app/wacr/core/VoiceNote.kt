package app.wacr.core

import java.time.Instant
import java.time.ZoneId

/** One file in WhatsApp's voice-note directory. [path] is set by the Android reader. */
data class VoiceFile(val name: String, val mtimeMs: Long, val path: String = "")

/**
 * Picks a voice bubble. [bubbles] may be in any order. Index 0 is the newest on screen
 * (largest [VoiceBubble.top]). [time] keeps only bubbles whose displayed time equals it.
 */
object VoiceNotePicker {
    fun pick(bubbles: List<VoiceBubble>, index: Int, time: String?): VoiceBubble? {
        if (index < 0) return null
        val pool = if (time.isNullOrBlank()) bubbles else bubbles.filter { it.time.trim() == time.trim() }
        val ordered = pool.sortedBy { it.top }
        if (index >= ordered.size) return null
        return ordered[ordered.size - 1 - index]
    }
}

/**
 * Best-effort match of a file in the shared voice-note folder to a bubble.
 * The folder is not per chat, so this stays narrow: with a clock, the newest file whose
 * local time-of-day is within 2 minutes; with no clock, only a file touched in the last 3 minutes.
 */
object VoiceFileMatch {
    private val CLOCK = Regex("""(\d{1,2}):(\d{2})(?::\d{2})?\s*(am|pm)?""", RegexOption.IGNORE_CASE)
    private const val SLOP_MIN = 2
    private const val FRESH_MS = 3 * 60 * 1000L

    fun pick(files: List<VoiceFile>, bubbleTime: String?, nowMs: Long, zone: ZoneId): VoiceFile? {
        val pool = files.filter { it.mtimeMs <= nowMs + 5 * 60 * 1000 }
        if (pool.isEmpty()) return null
        val want = bubbleTime?.let { minutesOf(it) }
        if (want == null) {
            return pool.filter { nowMs - it.mtimeMs in 0..FRESH_MS }.maxByOrNull { it.mtimeMs }
        }
        return pool.filter { file ->
            val z = Instant.ofEpochMilli(file.mtimeMs).atZone(zone)
            val got = z.hour * 60 + z.minute
            val diff = kotlin.math.abs(got - want)
            minOf(diff, 24 * 60 - diff) <= SLOP_MIN
        }.maxByOrNull { it.mtimeMs }
    }

    fun minutesOf(text: String): Int? {
        val m = CLOCK.find(text.trim()) ?: return null
        var h = m.groupValues[1].toIntOrNull() ?: return null
        val min = m.groupValues[2].toIntOrNull() ?: return null
        if (min !in 0..59 || h !in 0..23) return null
        when (m.groupValues[3].lowercase()) {
            "pm" -> if (h < 12) h += 12
            "am" -> if (h == 12) h = 0
        }
        return h * 60 + min
    }
}

/**
 * One in-flight voice share. An offer is kept only while [arm] is waiting, and only the first one.
 * A share that arrives with nothing waiting is dropped.
 */
class VoiceSlot {
    private var waiting = false
    private var pending: Pair<ByteArray, String>? = null

    @Synchronized
    fun arm() {
        waiting = true
        pending = null
    }

    @Synchronized
    fun isArmed(): Boolean = waiting

    @Synchronized
    fun offer(bytes: ByteArray, mime: String): Boolean {
        if (!waiting || pending != null || bytes.isEmpty()) return false
        pending = bytes to mime
        (this as java.lang.Object).notifyAll()
        return true
    }

    @Synchronized
    fun peek(): Pair<ByteArray, String>? = pending

    /** Returns the accepted audio, or null on timeout or [cancel]. Clears the arm either way. */
    @Synchronized
    fun await(timeoutMs: Long): Pair<ByteArray, String>? {
        val end = System.currentTimeMillis() + timeoutMs
        while (waiting && pending == null) {
            val left = end - System.currentTimeMillis()
            if (left <= 0) break
            (this as java.lang.Object).wait(left)
        }
        val got = pending
        waiting = false
        pending = null
        return got
    }

    @Synchronized
    fun cancel() {
        waiting = false
        (this as java.lang.Object).notifyAll()
    }
}
