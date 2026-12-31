package com.openminis.app.ui.components

import com.openminis.app.proactive.watch.WatchRuntime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

class ProactiveWatchStatusTextTest {

    private val zone = ZoneOffset.ofHours(8)
    private val now = 1_798_765_200_000L // 2027-01-01T09:00:00+08:00

    @Test
    fun `pending status names the module and item count`() {
        val text = formatWatchStatusText(WatchRuntime(activeItems = 2), now, zone)
        assertEquals("关注检查 · 2 项 · 待检查", text)
    }

    @Test
    fun `finished run shows last check changed count and next due`() {
        val runtime = WatchRuntime(
            lastRunAtMs = now - 10 * 60_000L,
            lastChecked = 1,
            lastChanged = 1,
            activeItems = 2,
            nextDueAtMs = now + 50 * 60_000L,
        )
        assertEquals("关注检查 · 2 项 · 上次 08:50 发现变化 1 · 下次 09:50", formatWatchStatusText(runtime, now, zone))
    }

    @Test
    fun `next due on another day includes the date`() {
        val runtime = WatchRuntime(
            lastRunAtMs = now,
            activeItems = 1,
            nextDueAtMs = now + 20 * 3_600_000L,
        )
        val text = formatWatchStatusText(runtime, now, zone)
        assertTrue(text, text.contains("下次 01-02 05:00"))
    }
}
