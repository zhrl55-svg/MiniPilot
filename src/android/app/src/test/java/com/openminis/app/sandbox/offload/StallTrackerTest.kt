package com.openminis.app.sandbox.offload

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [m-20270101-001] Stall detection counts consecutive *action* steps that
 * leave the screen unchanged; a change resets the streak.
 *
 * NOTE: needs a PC-side run (`gradlew.bat test`) — no Android toolchain on
 * the cloud VM, so this was written but not executed there.
 */
class StallTrackerTest {

    @Test
    fun `reaches threshold after K consecutive unchanged steps`() {
        val tracker = StallTracker(3)
        assertFalse(tracker.observe(changed = false))
        assertFalse(tracker.observe(changed = false))
        assertTrue(tracker.observe(changed = false))
    }

    @Test
    fun `a change resets the streak`() {
        val tracker = StallTracker(3)
        assertFalse(tracker.observe(changed = false))
        assertFalse(tracker.observe(changed = false))
        assertFalse(tracker.observe(changed = true))
        assertFalse(tracker.observe(changed = false))
        assertFalse(tracker.observe(changed = false))
        assertTrue(tracker.observe(changed = false))
    }

    @Test
    fun `threshold of one stalls on the first unchanged step`() {
        val tracker = StallTracker(1)
        assertTrue(tracker.observe(changed = false))
    }
}
