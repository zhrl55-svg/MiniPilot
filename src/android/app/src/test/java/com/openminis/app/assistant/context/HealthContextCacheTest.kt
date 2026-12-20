package com.openminis.app.assistant.context

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Duration

/**
 * [PLAN-health-connect v2 Step 6] TTL cache hit/expiry logic for
 * steps/sleep, modeled on WeatherContextCache. Pure/JVM: no Context, no
 * coroutine, no Health Connect -- [HealthContextCache.primeForTest] injects
 * a value directly so the cache read path is tested without touching
 * [HealthContextCache.refreshAsync] at all.
 */
class HealthContextCacheTest {

    // ── isFresh: the TTL boundary itself ─────────────────────────────────────────────────────\n
    @Test
    fun `fresh immediately after fetch`() {
        assertEquals(true, HealthContextCache.isFresh(fetchedAtMs = 1_000L, nowMs = 1_000L, ttlMs = 60_000L))
    }

    @Test
    fun `still fresh one millisecond before the TTL expires`() {
        assertEquals(true, HealthContextCache.isFresh(fetchedAtMs = 1_000L, nowMs = 60_999L, ttlMs = 60_000L))
    }

    @Test
    fun `exactly at the TTL boundary counts as fresh (inclusive)`() {
        assertEquals(true, HealthContextCache.isFresh(fetchedAtMs = 1_000L, nowMs = 61_000L, ttlMs = 60_000L))
    }

    @Test
    fun `one millisecond past the TTL is expired`() {
        assertEquals(false, HealthContextCache.isFresh(fetchedAtMs = 1_000L, nowMs = 61_001L, ttlMs = 60_000L))
    }

    @Test
    fun `never fetched (timestamp 0) is never fresh`() {
        assertEquals(false, HealthContextCache.isFresh(fetchedAtMs = 0L, nowMs = 0L, ttlMs = 60_000L))
    }

    @Test
    fun `a clock that appears to have gone backwards is treated as not fresh`() {
        // fetchedAtMs in the "future" relative to now -- defensive, should
        // never crash or claim freshness for a clearly bogus timestamp pair.
        assertEquals(false, HealthContextCache.isFresh(fetchedAtMs = 10_000L, nowMs = 5_000L, ttlMs = 60_000L))
    }

    // ── cachedStepsLine / cachedSleepLine: hit vs. expired, via primeForTest ──────────\n
    @Test
    fun `a freshly primed value is returned`() {
        val now = 1_000_000L
        HealthContextCache.primeForTest(
            steps = "8,432 steps", stepsAtMs = now - 1_000L,
            sleep = "6h 42m", sleepAtMs = now - 1_000L,
        )
        assertEquals("8,432 steps", HealthContextCache.cachedStepsLine(now))
        assertEquals("6h 42m", HealthContextCache.cachedSleepLine(now))
    }

    @Test
    fun `an expired value is omitted, not returned stale`() {
        val now = 1_000_000L
        val twentyFiveMinutesAgo = now - 25 * 60_000L
        HealthContextCache.primeForTest(
            steps = "8,432 steps", stepsAtMs = twentyFiveMinutesAgo,
            sleep = "6h 42m", sleepAtMs = twentyFiveMinutesAgo,
        )
        // 25 minutes > the 20-minute TTL.
        assertNull(HealthContextCache.cachedStepsLine(now))
        assertNull(HealthContextCache.cachedSleepLine(now))
    }

    @Test
    fun `steps and sleep expire independently`() {
        val now = 1_000_000L
        HealthContextCache.primeForTest(
            steps = "8,432 steps", stepsAtMs = now - 25 * 60_000L, // stale
            sleep = "6h 42m", sleepAtMs = now - 1_000L, // fresh
        )
        assertNull(HealthContextCache.cachedStepsLine(now))
        assertEquals("6h 42m", HealthContextCache.cachedSleepLine(now))
    }

    @Test
    fun `nothing primed yet returns null, not a crash`() {
        HealthContextCache.primeForTest(steps = null, stepsAtMs = 0L, sleep = null, sleepAtMs = 0L)
        assertNull(HealthContextCache.cachedStepsLine(1_000L))
        assertNull(HealthContextCache.cachedSleepLine(1_000L))
    }

    // ── Formatting ────────────────────────────────────────────────────────────────\n
    @Test
    fun `steps are thousands-grouped`() {
        assertEquals("8,432 steps", HealthContextCache.formatSteps(8432))
        assertEquals("0 steps", HealthContextCache.formatSteps(0))
    }

    @Test
    fun `sleep formats hours and minutes, dropping the hour when zero`() {
        assertEquals("6h 42m", HealthContextCache.formatSleep(Duration.ofMinutes(402)))
        assertEquals("45m", HealthContextCache.formatSleep(Duration.ofMinutes(45)))
        assertEquals("0m", HealthContextCache.formatSleep(Duration.ZERO))
    }
}
