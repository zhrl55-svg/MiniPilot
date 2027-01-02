package com.openminis.app.ui.chat.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-voice-announce-timeout] 结果播报等待上限随文本量增长。
 *
 * 2027-01-02 现场：晨报 930 字 / 20 句，provider TTS 实测 ~8.4s/句，念完要 170s 以上；
 * 旧实现固定 60s 上限，每天 08:28 的播报都在 ~59s 处被 `reader.stop()` 掐断
 * （ReadAloudFocus 日志 `abandon (released)`），只念出前三分之一。
 */
class AnnounceTimeoutTest {

    @Test
    fun `short announcements keep the original 60 second budget`() {
        assertEquals(60_000L, LocalActionVoiceConfirmer.announceTimeoutMs(""))
        assertEquals(60_000L, LocalActionVoiceConfirmer.announceTimeoutMs("已取消"))
        assertEquals(60_000L, LocalActionVoiceConfirmer.announceTimeoutMs("找".repeat(83)))
    }

    @Test
    fun `the morning brief gets far more than its measured read time`() {
        val brief = "早".repeat(930)
        val timeout = LocalActionVoiceConfirmer.announceTimeoutMs(brief)
        // 20 句 × ~8.4s ≈ 170s 实测；上限必须留出充足余量。
        assertTrue("930-char brief timeout $timeout must exceed 170s", timeout > 170_000L)
        assertTrue("930-char brief timeout $timeout should be at least 5 minutes", timeout >= 300_000L)
    }

    @Test
    fun `longer text never gets a shorter timeout`() {
        var previous = 0L
        for (len in intArrayOf(0, 50, 100, 200, 500, 930, 1500)) {
            val current = LocalActionVoiceConfirmer.announceTimeoutMs("字".repeat(len))
            assertTrue("timeout must not shrink at len=$len", current >= previous)
            previous = current
        }
    }

    @Test
    fun `a wedged engine is still reclaimed within fifteen minutes`() {
        assertEquals(15 * 60_000L, LocalActionVoiceConfirmer.announceTimeoutMs("字".repeat(100_000)))
    }
}
