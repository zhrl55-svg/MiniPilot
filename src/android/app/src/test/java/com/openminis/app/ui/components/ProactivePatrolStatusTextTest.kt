package com.openminis.app.ui.components

import com.openminis.app.proactive.patrol.PatrolRuntime
import com.openminis.app.proactive.patrol.ProactivePatrolEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

class ProactivePatrolStatusTextTest {

    private val zone = ZoneOffset.ofHours(8)
    private val now = 1_798_765_200_000L // 2027-01-01T09:00:00+08:00

    @Test
    fun `pending status names the module`() {
        assertEquals("主动巡检 · 待巡检", formatPatrolStatusText(PatrolRuntime(), now, zone))
    }

    @Test
    fun `silent run shows last time conclusion and next due`() {
        val runtime = PatrolRuntime(
            lastRunAtMs = now - 10 * 60_000L,
            lastDecision = ProactivePatrolEngine.DECISION_SILENT,
            lastConclusion = "巡检 08:50：无值得汇报的事项",
            nextDueAtMs = now + 12 * 3_600_000L,
        )
        assertEquals("主动巡检 · 上次 08:50 · 静默 · 下次 21:00", formatPatrolStatusText(runtime, now, zone))
    }

    @Test
    fun `reported and error decisions are visible and disabled hides next due`() {
        val reported = PatrolRuntime(
            lastRunAtMs = now,
            lastDecision = ProactivePatrolEngine.DECISION_REPORTED,
            nextDueAtMs = now + 20 * 3_600_000L,
        )
        val text = formatPatrolStatusText(reported, now, zone)
        assertTrue(text, text.contains("已汇报"))
        assertTrue(text, text.contains("下次 01-02 05:00"))

        val disabled = PatrolRuntime(lastRunAtMs = now, lastDecision = ProactivePatrolEngine.DECISION_DISABLED, enabled = false)
        assertEquals("主动巡检 · 已停用", formatPatrolStatusText(disabled, now, zone))
    }
}
