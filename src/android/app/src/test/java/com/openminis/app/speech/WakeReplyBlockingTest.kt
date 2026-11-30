package com.openminis.app.speech

import com.openminis.app.ProductionSources
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-wake-reply-interrupt] 唤醒回复「阻塞朗读」的等待语义。
 *
 * 2026-11-29 真机日志：`回复未能播报` 在音频真正起播前 5 秒多就打了出来，
 * 音频其实播了 5.4 秒；随后打断检测被提前拆除，播报期间说「停一下」失效。
 *
 * 根因是 [ReadAloudPlayer.speak] 的前置 stop() 把 blockingStop 置位后无
 * 人清除，[ReadAloudPlayer.awaitDone] 一进循环就退出。本类把这几个
 * 承重行钉在源码里。
 */
class WakeReplyBlockingTest {

    private val player = ProductionSources.read("speech/ReadAloudPlayer.kt")
    private val wake = ProductionSources.read("speech/wake/WakeWordService.kt")

    @Test
    fun `speak clears the blocking stop left by its own pre-interrupt`() {
        val body = player
            .substringAfter("fun speak(text: String, policy: SpeakPolicy = SpeakPolicy()) {")
            .substringBefore("\n    }")
        assertTrue(body.contains("if (policy.interrupt) stop()"))
        assertTrue(
            "speak() 自己的 stop() 不能把 blockingStop 留给随后的 awaitDone",
            body.contains("blockingStop = false"),
        )
    }

    @Test
    fun `awaitDone waits for the queue and only a real stop ends it`() {
        val body = player
            .substringAfter("suspend fun awaitDone() {")
            .substringBefore("\n    }")
        assertTrue(body.contains("pending.get() > 0"))
        assertTrue(body.contains("!blockingStop"))
        assertTrue(
            "麦克风抢占不再作为提前退出条件（suspendForCapture 已把 pending 归零）",
            !body.contains("capturePaused"),
        )
    }

    @Test
    fun `spoken flag is set when audio really starts`() {
        val playBytes = player
            .substringAfter("private suspend fun playBytes(")
            .substringBefore("private suspend fun speakViaSystem")
        assertTrue("provider 音频起播即标记", playBytes.contains("mp.start()"))
        assertTrue(playBytes.contains("spokeSinceLastSpeak = true"))
        val system = player.substringAfter("private suspend fun speakViaSystem(")
        assertTrue(system.contains("if (!system.isSpeaking.value) return false"))
        assertTrue("系统引擎接受朗读即标记", system.contains("spokeSinceLastSpeak = true"))
    }

    @Test
    fun `wake reply logs both outcomes so the log can prove it spoke`() {
        assertTrue(wake.contains("回复未能播报"))
        assertTrue(wake.contains("回复已播报"))
    }
}