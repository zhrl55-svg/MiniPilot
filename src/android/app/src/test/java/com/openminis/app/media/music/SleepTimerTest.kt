package com.openminis.app.media.music

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SleepTimerTest {

    @Test
    fun `expires after duration and invokes callback once`() = runTest {
        var fired = 0
        val timer = SleepTimer(this)
        timer.start(900_000L) { fired++ }

        assertTrue(timer.isActive)
        advanceTimeBy(899_999)
        assertTrue(timer.isActive)
        assertEquals(0, fired)

        advanceTimeBy(1)
        runCurrent()
        assertEquals(1, fired)
        assertFalse(timer.isActive)

        advanceTimeBy(1_000_000)
        assertEquals(1, fired)
    }

    @Test
    fun `restart resets the deadline`() = runTest {
        var fired = 0
        val timer = SleepTimer(this)
        timer.start(10_000L) { fired++ }
        advanceTimeBy(8_000)
        timer.start(10_000L) { fired++ }

        advanceTimeBy(5_000)
        assertEquals(0, fired)
        assertTrue(timer.isActive)

        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(1, fired)
        assertFalse(timer.isActive)
    }

    @Test
    fun `cancel prevents expiry and is idempotent`() = runTest {
        var fired = 0
        val timer = SleepTimer(this)
        timer.start(20_000L) { fired++ }
        timer.cancel()
        timer.cancel()

        assertFalse(timer.isActive)
        advanceTimeBy(30_000)
        assertEquals(0, fired)
    }
}
