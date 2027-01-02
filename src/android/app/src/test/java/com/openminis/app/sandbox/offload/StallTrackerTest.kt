package com.openminis.app.sandbox.offload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [m-20270102-004] P1-2：StallTracker 两级判定（重复动作+结果且屏幕内容不变）。
 *
 * 覆盖：连续重复（第 2 次重复警告、第 4 次重复停）、界面变化/不同动作/非连续
 * 单步不变不误报、两步重复窗口、错误计数与无变化/重复计数分开、豁免条件、
 * 自定义阈值。
 */
class StallTrackerTest {

    private fun step(
        action: String,
        result: String = "ok",
        screen: String = "H1",
        changed: Boolean = false,
        ok: Boolean = true,
    ) = StallTracker.Step(
        actionHash = StallTracker.hash(action),
        resultHash = StallTracker.hash(result),
        screenHash = screen,
        changed = changed,
        ok = ok,
    )

    private fun StallTracker.obs(action: String, screen: String = "H1", changed: Boolean = false) =
        observe(step(action, screen = screen, changed = changed))

    @Test
    fun `second repeated step only warns and the fourth stalls`() {
        val t = StallTracker()
        // 第 1 次出现：还没有可比的上一窗口
        assertEquals(StallTracker.Verdict.OK, t.obs("inputText:zzq", changed = true))
        // 重复 1
        assertEquals(StallTracker.Verdict.OK, t.obs("inputText:zzq"))
        // 重复 2 → 只警告，不中断
        assertEquals(StallTracker.Verdict.WARN, t.obs("inputText:zzq"))
        // 重复 3 → 仍只警告
        assertEquals(StallTracker.Verdict.WARN, t.obs("inputText:zzq"))
        // 重复 4 → STALLED（调用方停）
        assertEquals(StallTracker.Verdict.STALLED, t.obs("inputText:zzq"))
        val s = t.snapshot()
        assertEquals(4, s.repeats)
        assertEquals(4, s.unchangedStreak)
        assertEquals(0, s.errors)
        assertEquals(2, s.warnings)
    }

    @Test
    fun `a screen change resets the repetition streak`() {
        val t = StallTracker()
        assertEquals(StallTracker.Verdict.OK, t.obs("inputText:zzq", screen = "H1", changed = true))
        assertEquals(StallTracker.Verdict.OK, t.obs("inputText:zzq", screen = "H1"))
        // 界面真的变了（有新内容）→ 进度，不是停滞
        assertEquals(StallTracker.Verdict.OK, t.obs("inputText:zzq", screen = "H2", changed = true))
        assertEquals(0, t.snapshot().repeats)
        // 重新计数：新屏幕上的第 1 次重复不警告
        assertEquals(StallTracker.Verdict.OK, t.obs("inputText:zzq", screen = "H2"))
        assertEquals(StallTracker.Verdict.WARN, t.obs("inputText:zzq", screen = "H2"))
        assertEquals(StallTracker.Verdict.WARN, t.obs("inputText:zzq", screen = "H2"))
        assertEquals(StallTracker.Verdict.STALLED, t.obs("inputText:zzq", screen = "H2"))
    }

    @Test
    fun `different actions on an unchanged screen do not count as a repeat`() {
        // 旧逻辑只看「屏幕连续 3 步不变」会在这里报 STALLED；新逻辑要求 (动作+结果)
        // 重复才计数 —— 三个不同的动作都没改界面，但这不是停滞。
        val t = StallTracker()
        assertEquals(StallTracker.Verdict.OK, t.obs("tapText:蓝牙", changed = true))
        assertEquals(StallTracker.Verdict.OK, t.obs("tapText:搜索查询"))
        assertEquals(StallTracker.Verdict.OK, t.obs("tapFingerprint:abc123"))
        assertEquals(StallTracker.Verdict.OK, t.obs("tapText:蓝牙"))
        val s = t.snapshot()
        assertEquals(0, s.repeats)
        assertEquals(0, s.warnings)
        assertEquals(3, s.unchangedStreak) // 无变化步数照常统计，但不决定 STALLED
    }

    @Test
    fun `non-consecutive occasional unchanged steps never stall`() {
        val t = StallTracker()
        assertEquals(StallTracker.Verdict.OK, t.obs("tapText:A", screen = "H1", changed = true))
        assertEquals(StallTracker.Verdict.OK, t.obs("tapText:B", screen = "H1", changed = false))
        assertEquals(StallTracker.Verdict.OK, t.obs("tapText:C", screen = "H2", changed = true))
        assertEquals(StallTracker.Verdict.OK, t.obs("tapText:D", screen = "H2", changed = false))
        assertEquals(StallTracker.Verdict.OK, t.obs("tapText:E", screen = "H3", changed = true))
        val s = t.snapshot()
        assertEquals(0, s.repeats)
        assertEquals(0, s.warnings)
    }

    @Test
    fun `two step repeated window is detected as a repeat`() {
        val t = StallTracker()
        // A,B,A,B —— 两步窗口精确重复且屏幕不变
        assertEquals(StallTracker.Verdict.OK, t.obs("tap:A", changed = true))
        assertEquals(StallTracker.Verdict.OK, t.obs("input:B"))
        assertEquals(StallTracker.Verdict.OK, t.obs("tap:A"))
        assertEquals(StallTracker.Verdict.OK, t.obs("input:B")) // 重复 1（窗口 [A,B]）
        assertEquals(StallTracker.Verdict.WARN, t.obs("tap:A")) // 重复 2 → 警告
        assertEquals(StallTracker.Verdict.WARN, t.obs("input:B")) // 重复 3 → 警告
        assertEquals(StallTracker.Verdict.STALLED, t.obs("tap:A")) // 重复 4 → 停
    }

    @Test
    fun `errors are counted separately from unchanged and repeat counters`() {
        val t = StallTracker()
        assertEquals(StallTracker.Verdict.OK, t.observe(step("inputText:zzq", screen = "H1", changed = false)))
        assertEquals(1, t.snapshot().unchangedStreak)
        // 失败的一步：只进 errors，不推进也不混入无变化/重复计数
        assertEquals(
            StallTracker.Verdict.OK,
            t.observe(step("inputText:zzq", result = "failed:timeout", screen = "H1", changed = false, ok = false)),
        )
        val afterError = t.snapshot()
        assertEquals(1, afterError.errors)
        assertEquals(0, afterError.repeats)
        assertEquals(2, afterError.unchangedStreak)
        // 失败步也断开了重复链：重新开始要再攒重复（unchangedStreak 与错误数各自独立）
        assertEquals(StallTracker.Verdict.OK, t.observe(step("inputText:zzq", screen = "H1", changed = false)))
        assertEquals(StallTracker.Verdict.OK, t.observe(step("inputText:zzq", screen = "H1", changed = false)))
        assertEquals(StallTracker.Verdict.WARN, t.observe(step("inputText:zzq", screen = "H1", changed = false)))
        val line = t.countersLine()
        assertTrue(line, line.contains("errors=1"))
        assertTrue(line, line.contains("repeats=2"))
        assertTrue(line, line.contains("unchangedStreak=5"))
    }

    @Test
    fun `exempt tracker never warns or stalls`() {
        val t = StallTracker(exempt = true, exemptReason = "user-repeat-request")
        repeat(8) { i ->
            assertEquals(StallTracker.Verdict.OK, t.obs("inputText:zzq", changed = i == 0))
        }
        val s = t.snapshot()
        assertEquals(0, s.repeats)
        assertEquals(0, s.warnings)
        assertEquals(0, s.errors)
        assertEquals("user-repeat-request", s.exemptReason)
        assertTrue(t.countersLine(), t.countersLine().contains("exempt=user-repeat-request"))
    }

    @Test
    fun `explicit repeat or polling requests are recognized`() {
        assertTrue(StallTracker.isRepeatRequested("重复刷新页面状态"))
        assertTrue(StallTracker.isRepeatRequested("轮询订单状态"))
        assertTrue(StallTracker.isRepeatRequested("每隔 5 秒刷新一次"))
        assertTrue(StallTracker.isRepeatRequested("poll the status every 5 seconds"))
        assertTrue(StallTracker.isRepeatRequested("keep refreshing until it changes"))
        assertFalse(StallTracker.isRepeatRequested("打开设置搜索蓝牙"))
        assertFalse(StallTracker.isRepeatRequested("replace the file"))
        assertFalse(StallTracker.isRepeatRequested(""))
    }

    @Test
    fun `thresholds are configurable and warn before stop`() {
        val t = StallTracker(warnAt = 1, stopAt = 2)
        assertEquals(StallTracker.Verdict.OK, t.obs("tap:A", changed = true))
        assertEquals(StallTracker.Verdict.WARN, t.obs("tap:A"))
        assertEquals(StallTracker.Verdict.STALLED, t.obs("tap:A"))
        // 默认阈值是手机场景初值 2/4
        assertEquals(2, StallTracker.DEFAULT_WARN_AT)
        assertEquals(4, StallTracker.DEFAULT_STOP_AT)
    }
}
