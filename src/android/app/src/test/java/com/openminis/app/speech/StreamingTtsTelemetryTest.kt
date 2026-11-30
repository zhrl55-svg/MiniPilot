package com.openminis.app.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-android-tts-stream-warmup] 流式朗读时间戳自证的判定逻辑。
 *
 * 验收要求「首句可发声时刻 < 整段完成时刻，差值 >= 1 秒」，且
 * 「引擎就绪早于首句」。本类让这两条判定可被单测验证，而不是靠
 * 看日志主观感受。
 */
class StreamingTtsTelemetryTest {

    @Test
    fun `lead is the gap between first sentence and stream end`() {
        val t = StreamingTtsTelemetry()
        t.beginTurn(1000L, "sid#0")
        t.engineReady(1400L)
        t.firstSpeakable(2000L)
        t.streamEnd(5000L)
        assertEquals(3000L, t.leadMs())
        assertEquals(400L, t.warmupDurationMs())
        assertTrue(t.warmedBeforeFirstSentence())
    }

    @Test
    fun `first sentence before stream end by at least one second passes`() {
        val t = StreamingTtsTelemetry()
        t.beginTurn(0L, "sid#1")
        t.firstSpeakable(1000L)
        t.streamEnd(2000L)
        assertTrue("差值恰好 1 秒应达标", t.leadMs() >= 1000L)
    }

    @Test
    fun `first sentence after stream end fails the lead check`() {
        val t = StreamingTtsTelemetry()
        t.beginTurn(0L, "sid#2")
        t.streamEnd(2000L)
        t.firstSpeakable(2100L)
        assertEquals(-100L, t.leadMs())
        assertFalse(t.leadMs() >= 1000L)
    }

    @Test
    fun `engine warmup after first sentence is detected`() {
        val t = StreamingTtsTelemetry()
        t.beginTurn(0L, "sid#3")
        t.firstSpeakable(1000L)
        t.engineReady(1500L)
        assertFalse("冷启动慢于首句，预热没生效", t.warmedBeforeFirstSentence())
    }

    @Test
    fun `turn start resets all previous timestamps`() {
        val t = StreamingTtsTelemetry()
        t.beginTurn(0L, "old")
        t.engineReady(500L)
        t.firstSpeakable(1000L)
        t.streamEnd(2000L)
        t.beginTurn(3000L, "new")
        assertEquals(0L, t.engineReadyMs)
        assertEquals(0L, t.firstSpeakableMs)
        assertEquals(0L, t.streamEndMs)
        assertEquals(-1L, t.leadMs())
        assertEquals("new", t.turnId)
    }

    @Test
    fun `stream end is recorded once per turn`() {
        val t = StreamingTtsTelemetry()
        t.beginTurn(1000L, "sid#10")
        assertTrue("本轮第一次结束应记录", t.streamEnd(2000L))
        assertFalse("同一轮重复结束不得再记录/再打印", t.streamEnd(9000L))
        assertEquals(2000L, t.streamEndMs)
    }

    @Test
    fun `wake turn without beginTurn never records a stale end`() {
        val t = StreamingTtsTelemetry()
        t.beginTurn(1000L, "sid#10")
        t.streamEnd(2000L)
        // 唤醒语音回合跳过 warmTtsForTurn（不调 beginTurn），它的每一轮
        // stream 结束都只看到上一轮的值 —— 必须一个都不记录。
        assertFalse(t.streamEnd(3000L))
        assertFalse(t.streamEnd(4000L))
        assertEquals(2000L, t.streamEndMs)
        assertEquals("sid#10", t.turnId)
    }

    @Test
    fun `summary contains all four timestamps and both derived values`() {
        val t = StreamingTtsTelemetry()
        t.beginTurn(100L, "abc#2")
        t.engineReady(300L)
        t.firstSpeakable(500L)
        t.streamEnd(2500L)
        val line = t.summary()
        assertTrue(line.contains("turn=abc#2"))
        assertTrue(line.contains("turnStart=100"))
        assertTrue(line.contains("engineReady=300"))
        assertTrue(line.contains("firstSpeakable=500"))
        assertTrue(line.contains("streamEnd=2500"))
        assertTrue(line.contains("warmupMs=200"))
        assertTrue(line.contains("leadMs=2000"))
    }
}
