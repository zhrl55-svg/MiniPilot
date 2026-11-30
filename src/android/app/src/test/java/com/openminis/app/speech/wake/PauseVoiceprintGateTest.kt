package com.openminis.app.speech.wake

import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-voice-pause-voiceprint] Source guards for the pause-word voiceprint gate.
 *
 * The gate is deliberately a plain function on WakeWordService (Context +
 * engine + DB make it impractical to instantiate in a JVM test), so these
 * guards pin the four decisions that matter: clean-audio-only gate, no
 * template fail-open, short sample fail-open, and score threshold in the log.
 */
class PauseVoiceprintGateTest {

    private val src by lazy { ProductionSources.read("speech/wake/WakeWordService.kt") }

    private fun functionBody(signature: String): String {
        val start = src.indexOf(signature)
        require(start >= 0) { "missing $signature" }
        var depth = 0
        var i = src.indexOf('{', start)
        val open = i
        while (i < src.length) {
            when (src[i]) { '{' -> depth++; '}' -> if (--depth == 0) return src.substring(open, i + 1) }
            i++
        }
        error("unbalanced $signature")
    }

    @Test fun `pause hit captures the audio snapshot before dispatch`() {
        val body = functionBody("private fun onWakeHit(word: String)")
        assertTrue(body.contains("KwsKeywords.isPausePhrase(word)"))
        assertTrue(body.contains("engine?.recentAudio(WAKE_ENROLL_WINDOW_MS)"))
        assertTrue(body.contains("onPausePhraseHit(word, snapshot)"))
    }

    @Test fun `pause gate only runs when nothing is being spoken`() {
        val body = functionBody("private suspend fun onPausePhraseHit(word: String, snapshot: ShortArray)")
        val gate = body.indexOf("passesPauseVoiceprint(snapshot)")
        val speaking = body.indexOf("VoiceOutputState.isSpeaking.value")
        assertTrue(speaking > 0)
        assertTrue(gate > speaking)
        assertFalse("barge-in path must stay outside the gate", body.indexOf("VoiceOutputState.isSpeaking.value", gate) > 0)
    }

    @Test fun `no template and short audio fail open with distinct logs`() {
        val body = functionBody("private fun passesPauseVoiceprint(pcm: ShortArray)")
        assertTrue(body.contains("!gate.hasTemplate()"))
        assertTrue(body.contains("暂停词声纹无模板，放行"))
        assertTrue(body.contains("seconds < WAKE_ENROLL_MIN_SECONDS"))
        assertTrue(body.contains("暂停词声纹跳过"))
        assertTrue(body.contains("val score = synchronized(voiceprintLock) { gate.verify(pcm) }"))
        assertTrue(body.contains("WakeWordSettings.voiceprintThreshold.value"))
    }

    @Test fun `a rejected pause logs the verdict and does not cancel the session`() {
        val body = functionBody("private suspend fun onPausePhraseHit(word: String, snapshot: ShortArray)")
        val gate = body.indexOf("if (!passesPauseVoiceprint(snapshot))")
        val cancel = body.indexOf("SessionActivityTracker.cancelSession(sessionId)")
        assertTrue(gate > 0)
        assertTrue(cancel > gate)
        assertTrue(body.contains("暂停词声纹未通过，忽略"))
    }

    @Test fun `wake threshold and enrol flow are untouched`() {
        val body = functionBody("private fun passesWakeVoiceprint(pcm: ShortArray)")
        assertTrue(body.contains("WakeWordSettings.voiceprintThreshold.value"))
        assertTrue(body.contains("WakeWordSettings.voiceprintEnabled.value"))
        assertEquals(5, Regex("WakeWordSettings\\.voiceprintThreshold\\.value").findAll(src).count())
    }
}
