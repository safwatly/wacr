package app.wacr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.ZoneOffset

class QueueAndRateTest {
    private var now = 1_000_000L

    @Test fun retryBackoffAndDrop() {
        val q = RetryQueue(MemoryQueueStore(), { now }, maxAttempts = 3, baseDelayMs = 1000)
        val it1 = q.enqueue("a")
        assertEquals(1, q.due().size)
        assertTrue(q.markFailed(it1.id))
        assertEquals(0, q.due().size)
        now += 1000
        assertEquals(1, q.due().size)
        assertTrue(q.markFailed(it1.id)) // attempts=2, wait 2s
        now += 1999
        assertEquals(0, q.due().size)
        now += 1
        assertFalse(q.markFailed(it1.id)) // attempts=3 -> dropped
        assertEquals(0, q.size())
    }

    @Test fun okRemovesAndSizeBounded() {
        val q = RetryQueue(MemoryQueueStore(), { now }, maxItems = 2)
        val a = q.enqueue("a"); q.enqueue("b"); q.enqueue("c")
        assertEquals(listOf("b", "c"), q.due().map { it.body })
        q.markOk(a.id) // already evicted: no-op
        q.markOk(q.due()[0].id)
        assertEquals(1, q.size())
    }

    @Test fun backoffCapped() {
        val q = RetryQueue(MemoryQueueStore(), { now }, baseDelayMs = 15_000, maxDelayMs = 60_000)
        assertEquals(15_000, q.backoff(1))
        assertEquals(60_000, q.backoff(10))
    }

    @Test fun fileStoreSurvivesRestart() {
        val f = File.createTempFile("wacrq", ".json"); f.delete()
        RetryQueue(FileQueueStore(f), { now }).enqueue("{\"event\":\"unread\"}")
        val q2 = RetryQueue(FileQueueStore(f), { now })
        assertEquals("{\"event\":\"unread\"}", q2.due().single().body)
        f.delete()
    }

    @Test fun rateGapAndDailyCap() {
        val store = MemoryRateStore()
        val r = RateLimiter(store, { 90 }, { 2 }, { now }, ZoneOffset.UTC)
        assertEquals(RateDecision.Ok, r.check())
        r.record()
        val d = r.check() as RateDecision.Denied
        assertEquals("SEND_TOO_SOON", d.error)
        assertEquals(90, d.retryAfterS)
        now += 90_000
        assertEquals(RateDecision.Ok, r.check())
        r.record()
        now += 90_000
        assertEquals("DAILY_CAP", (r.check() as RateDecision.Denied).error)
        now += 86_400_000
        assertEquals(RateDecision.Ok, r.check())
    }

    @Test fun gapHasFloor() {
        val r = RateLimiter(MemoryRateStore(), { 0 }, { 0 }, { now }, ZoneOffset.UTC)
        r.record()
        assertEquals("SEND_TOO_SOON", (r.check() as RateDecision.Denied).error)
        now += RateLimiter.MIN_GAP_FLOOR_S * 1000
        // cap floor is 1 and one send happened today
        assertEquals("DAILY_CAP", (r.check() as RateDecision.Denied).error)
    }
}
