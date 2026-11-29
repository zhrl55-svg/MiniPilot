package com.openminis.app.speech

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-tts-single-entry] 朗读只有一个入口（[ReadAloudPlayer.speak] /
 * [ReadAloudPlayer.stream]），所有调用点的差异都收在 [SpeakPolicy] 里。
 *
 * 本类锁住三件事，它们以前散落在五个方法里、各写一遍：
 *  1. 普通回复朗读受「自动朗读回复」开关控制；
 *  2. 语音回答 / 本地公告不受该开关控制（问过就必须出声）；
 *  3. mute 对两种都生效。
 */
class SpeakPolicyTest {

    private val policyDefault = SpeakPolicy()

    @Test
    fun `normal reply is dropped when read-replies is off`() {
        assertFalse(speakAllowed(policyDefault, canPlay = false, muted = false))
    }

    @Test
    fun `normal reply plays when read-replies is on`() {
        assertTrue(speakAllowed(policyDefault, canPlay = true, muted = false))
    }

    @Test
    fun `voice answer plays even when read-replies is off`() {
        val voiceAnswer = SpeakPolicy(honorReadReplies = false)
        assertTrue(speakAllowed(voiceAnswer, canPlay = false, muted = false))
    }

    @Test
    fun `mute silences voice answers too`() {
        val voiceAnswer = SpeakPolicy(honorReadReplies = false)
        assertFalse(speakAllowed(voiceAnswer, canPlay = true, muted = true))
    }

    @Test
    fun `mute silences normal replies`() {
        assertFalse(speakAllowed(policyDefault, canPlay = true, muted = true))
    }
}
