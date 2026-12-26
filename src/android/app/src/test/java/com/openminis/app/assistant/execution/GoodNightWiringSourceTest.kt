package com.openminis.app.assistant.execution

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 晚安链路的接线契约（跨模块纯源码断言，避免为 ChatViewModel/ReadAloudPlayer 起 Android 环境）。
 * 读文件统一归一化 CRLF。
 */
class GoodNightWiringSourceTest {

    private fun read(relative: String): String {
        val f = File("src/main/java/$relative")
        assertTrue("missing $relative (${f.absolutePath})", f.isFile)
        return f.readText(Charsets.UTF_8).replace("\r\n", "\n")
    }

    @Test
    fun `executor dispatches good_night and morning brief uses volume and music policy`() {
        val src = read("com/openminis/app/assistant/execution/LocalCapabilityExecutor.kt")
        assertTrue(src.contains("\"good_night\" -> goodNight("))

        val start = src.indexOf("private suspend fun morningBrief(")
        val end = src.indexOf("private suspend fun fallbackReminderLines(", start)
        assertTrue(start >= 0 && end > start)
        val morning = src.substring(start, end)
        assertTrue(morning.contains("MorningBriefComposer.VOLUME_PERCENT"))
        assertTrue(morning.contains("MorningBriefComposer.musicRequest"))
    }

    @Test
    fun `announceSummary exposes onFinished callback`() {
        val src = read("com/openminis/app/ui/chat/voice/LocalActionVoiceConfirmer.kt")
        assertTrue(src.contains("fun announceSummary(text: String, onFinished: () -> Unit = {})"))
        val idx = src.indexOf("fun announceSummary(text: String, onFinished: () -> Unit = {})")
        val tail = src.substring(idx, minOf(src.length, idx + 3500))
        assertTrue(tail.contains("onFinished()"))
    }

    @Test
    fun `chat view model hooks good night completion callback`() {
        val src = read("com/openminis/app/ui/chat/ChatViewModel.kt")
        val idx = src.indexOf("localActionVoice.announceSummary(")
        assertTrue(idx >= 0)
        val window = src.substring(
            maxOf(0, idx - 400),
            minOf(src.length, idx + 900),
        )
        assertTrue(window.contains("good_night"))
        assertTrue(window.contains("GoodNightCoordinator"))
        assertTrue(window.contains("onFinished"))
    }

    @Test
    fun `silent dnd in coordinator never opens system settings page`() {
        val f = File("src/main/java/com/openminis/app/assistant/execution/GoodNightCoordinator.kt")
        assertTrue(f.isFile)
        val src = f.readText(Charsets.UTF_8).replace("\r\n", "\n")
        assertFalse(src.contains("openSettings("))
        assertFalse(src.contains("SystemSettingsBridge.write"))
        assertTrue(src.contains("currentInterruptionFilter"))
        assertTrue(src.contains("setInterruptionFilter"))
        assertFalse(src.contains("startActivity("))
        assertTrue(src.contains("set_dnd"))
        assertTrue(src.contains("scheduleSleepTimer"))
    }

    @Test
    fun `toggle resume cancels sleep timer like resume does`() {
        val src = read("com/openminis/app/media/music/MusicPlayerController.kt")
        val start = src.indexOf("fun toggle() {")
        val end = src.indexOf("fun pause() {", start)
        assertTrue(start >= 0 && end > start)
        assertTrue(src.substring(start, end).contains("sleepTimer.cancel()"))
    }
}
