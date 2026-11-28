package app.wacr.core

import java.time.Instant
import java.time.ZoneId

data class RateState(val lastSendMs: Long = 0, val day: String = "", val count: Int = 0)

interface RateStore {
    fun load(): RateState
    fun save(s: RateState)
}

class MemoryRateStore(private var s: RateState = RateState()) : RateStore {
    override fun load() = s
    override fun save(s: RateState) {
        this.s = s
    }
}

sealed class RateDecision {
    object Ok : RateDecision()
    data class Denied(val error: String, val retryAfterS: Long) : RateDecision()
}

/**
 * Sends are slow on purpose: a minimum gap between sends and a daily cap. WhatsApp restricts accounts
 * that look automated, so these are on by default and cannot be set to zero from the API.
 */
class RateLimiter(
    private val store: RateStore,
    private val minGapS: () -> Long,
    private val dailyCap: () -> Int,
    private val clock: () -> Long = System::currentTimeMillis,
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    private fun today(): String = Instant.ofEpochMilli(clock()).atZone(zone).toLocalDate().toString()

    @Synchronized
    fun check(): RateDecision {
        val s = store.load()
        val now = clock()
        val gapMs = maxOf(minGapS(), MIN_GAP_FLOOR_S) * 1000
        val since = now - s.lastSendMs
        if (s.lastSendMs > 0 && since < gapMs) {
            return RateDecision.Denied("SEND_TOO_SOON", (gapMs - since + 999) / 1000)
        }
        val count = if (s.day == today()) s.count else 0
        val cap = dailyCap().coerceAtLeast(1)
        if (count >= cap) {
            val nextDay = Instant.ofEpochMilli(now).atZone(zone).toLocalDate().plusDays(1).atStartOfDay(zone)
            return RateDecision.Denied("DAILY_CAP", (nextDay.toInstant().toEpochMilli() - now + 999) / 1000)
        }
        return RateDecision.Ok
    }

    @Synchronized
    fun record() {
        val s = store.load()
        val d = today()
        store.save(RateState(clock(), d, if (s.day == d) s.count + 1 else 1))
    }

    @Synchronized
    fun status(): Map<String, Any> {
        val s = store.load()
        val gapMs = maxOf(minGapS(), MIN_GAP_FLOOR_S) * 1000
        val wait = if (s.lastSendMs == 0L) 0 else maxOf(0, (gapMs - (clock() - s.lastSendMs) + 999) / 1000)
        return mapOf(
            "min_send_gap_s" to maxOf(minGapS(), MIN_GAP_FLOOR_S),
            "daily_cap" to dailyCap().coerceAtLeast(1),
            "sent_today" to (if (s.day == today()) s.count else 0),
            "next_send_in_s" to wait,
        )
    }

    companion object {
        /** Hard floor regardless of settings. */
        const val MIN_GAP_FLOOR_S = 10L
    }
}
