package com.openminis.app.tools

import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * [T-voice-translate-retry] 免 key 端点被限流（429）或网络失败时的重试与
 * 云端 LLM 兜底。重试核心用假 attempt 注入，不依赖真网络。
 */
class TranslateEndpointRetryTest {

    @Test
    fun `429 then success retries and returns the translation`() {
        val delays = mutableListOf<Long>()
        var calls = 0
        val out = TranslateEndpoint.translateWithRetry(
            "你好", "en",
            sleeper = { delays += it },
        ) { _, _ ->
            calls++
            if (calls == 1) throw TranslateHttpException(429) else "Hello"
        }
        assertEquals("Hello", out)
        assertEquals(2, calls)
        assertEquals(listOf(TranslateEndpoint.BACKOFF_MS[0]), delays)
    }

    @Test
    fun `persistent 429 exhausts attempts with exponential backoff`() {
        val delays = mutableListOf<Long>()
        var calls = 0
        val e = assertThrows(TranslateHttpException::class.java) {
            TranslateEndpoint.translateWithRetry(
                "你好", "en",
                sleeper = { delays += it },
            ) { _, _ ->
                calls++
                throw TranslateHttpException(429)
            }
        }
        assertEquals(429, e.status)
        assertEquals(TranslateEndpoint.BACKOFF_MS.size + 1, calls)
        assertEquals(TranslateEndpoint.BACKOFF_MS.toList(), delays)
    }

    @Test
    fun `client error is not retried`() {
        var calls = 0
        val e = assertThrows(TranslateHttpException::class.java) {
            TranslateEndpoint.translateWithRetry("你好", "en", sleeper = {}) { _, _ ->
                calls++
                throw TranslateHttpException(400)
            }
        }
        assertEquals(400, e.status)
        assertEquals(1, calls)
    }

    @Test
    fun `network errors are retried`() {
        var calls = 0
        val out = TranslateEndpoint.translateWithRetry("hello", "zh-CN", sleeper = {}) { _, _ ->
            calls++
            if (calls == 1) throw IOException("timeout") else "你好"
        }
        assertEquals("你好", out)
        assertEquals(2, calls)
    }

    @Test
    fun `fallback prompt names the target language`() {
        assertTrue(TranslateFallback.systemPrompt("ja").contains("Japanese"))
        assertTrue(TranslateFallback.systemPrompt("zh-CN").contains("Simplified Chinese"))
    }

    @Test
    fun `fallback result is still spoken by the cloud player`() {
        // [T-voice-translate-retry] 兜底只负责拿文本；朗读必须继续走云端。
        val wake = ProductionSources.read("speech/wake/WakeWordService.kt")
        val fn = wake.substringAfter("private suspend fun handleTranslateUtterance(")
            .substringBefore("private suspend fun appendTranslateTurn(")
        assertTrue("端点失败要尝试 LLM 兜底", fn.contains("TranslateFallback.translate"))
        assertTrue("兜底译文仍交给 speakCloud", fn.contains("speakCloud(spoken)"))
        assertTrue("翻译路径不得回退本地 TTS", !fn.contains("WakeConversation.speak"))
    }
}
