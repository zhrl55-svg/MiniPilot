package com.openminis.app.ui.chat.voice

import com.openminis.app.ProductionSources
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-hold-to-talk-soft-gate] Source guards for the hold-to-talk voiceprint fix.
 *
 * Real-device evidence (ELS-AN00, 2026-12-01): short hold-to-talk utterances
 * scored 0.19–0.40 against a 0.30 threshold. Every sub-0.30 sentence was
 * hard-rejected and silently dropped, so "测试短句" never appeared in the
 * chat. The fix makes the gate advisory in the user-initiated hold path and
 * guarantees a visible notice when speech was heard but nothing recognisable
 * came back — while the background wake chain keeps its hard gate.
 *
 * HoldToTalkController needs a Context + the 28 MB speaker model, so the
 * decision is pinned by source guards rather than instantiated here (same
 * pattern as PauseVoiceprintGateTest).
 */
class HoldToTalkVoiceprintGateTest {

    private val src by lazy { ProductionSources.read("ui/chat/voice/HoldToTalkController.kt") }
    private val wakeSrc by lazy { ProductionSources.read("speech/wake/WakeWordService.kt") }

    private fun functionBody(text: String, signature: String): String {
        val start = text.indexOf(signature)
        require(start >= 0) { "missing $signature" }
        var depth = 0
        val open = text.indexOf('{', start)
        var i = open
        while (i < text.length) {
            when (text[i]) {
                '{' -> depth++
                '}' -> if (--depth == 0) return text.substring(open, i + 1)
            }
            i++
        }
        error("unbalanced $signature")
    }

    @Test fun `hold voiceprint never rejects a sentence`() {
        val body = functionBody(src, "private fun passesVoiceprint(pcm: ShortArray)")
        assertTrue("hold gate must log an advisory pass", body.contains("放行（按住说话不拦截）"))
        assertTrue("hold gate must always return true", body.contains("return true"))
        assertFalse("hold gate must no longer reject on the threshold", body.contains("拒绝"))
    }

    @Test fun `onSegment no longer drops a rejected sentence`() {
        val body = functionBody(
            src,
            "private suspend fun onSegment(pcm: ShortArray, currentSession: Int)",
        )
        assertFalse("the reject-and-return path must be gone", body.contains("声纹不通过，忽略这句话"))
        assertFalse("no early return on a failed voiceprint", body.contains("if (!accepted)"))
        assertTrue("voiceprint must still be scored (advisory)", body.contains("passesVoiceprint(pcm)"))
    }

    @Test fun `a heard-but-unrecognised hold surfaces a visible notice`() {
        val settle = functionBody(src, "private fun settle()")
        assertTrue("settle must check whether speech was heard", settle.contains("heardSpeech"))
        assertTrue("settle must surface a visible notice", settle.contains("onNotice?.invoke("))
        assertTrue("notice text must be user-facing", settle.contains("没听清"))
    }

    @Test fun `heardSpeech is tracked across one hold`() {
        val start = functionBody(src, "suspend fun start()")
        assertTrue("a VAD segment marks speech as heard", start.contains("heardSpeech = true"))
        assertTrue("each hold starts with no speech heard", start.contains("heardSpeech = false"))
    }

    @Test fun `the background wake gate still enforces the threshold`() {
        val body = functionBody(wakeSrc, "private fun passesVoiceprint(pcm: ShortArray)")
        assertTrue("wake gate must keep the threshold compare", body.contains("WakeWordSettings.voiceprintThreshold.value"))
        assertTrue("wake gate must reject below threshold", body.contains("val ok = score >= threshold"))
        assertTrue("wake gate must still return the verdict", body.contains("return ok"))
    }
}
