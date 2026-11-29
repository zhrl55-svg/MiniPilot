package com.openminis.app.speech.wake

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The keyword line format is consumed by sherpa's native KWS parser, so a
 * formatting change must be caught here rather than on a device.
 */
class KwsKeywordsTest {

    @Test
    fun defaultWakeWordUsesPrecomputedTonalPinyin() {
        assertEquals(
            "n ǐ h ǎo m ǐ n í s ī @你好米尼斯",
            KwsKeywords.line("你好米尼斯"),
        )
    }

    @Test
    fun shortWakeWordHasZeroInitialHandling() {
        assertEquals("x iǎo m ǐn @小敏", KwsKeywords.line("小敏"))
    }

    @Test
    fun pausePhrasesUsePrecomputedTonalPinyin() {
        assertEquals("t íng y ī x ià @停一下", KwsKeywords.line("停一下"))
        assertEquals("x iān t íng @先停", KwsKeywords.line("先停"))
        assertEquals("t íng zh ù @停住", KwsKeywords.line("停住"))
    }

    @Test
    fun pausePhraseTokensAllExistInBundledModel() {
        // A keyword line is only usable when every syllable is a token the
        // bundled KWS model can emit; otherwise it loads but never matches.
        val tokens = java.io.File("src/main/assets/kws/tokens.txt")
            .readLines()
            .mapNotNull { it.substringBefore(' ').trim().takeIf(String::isNotEmpty) }
            .toSet()
        for (phrase in KwsKeywords.PAUSE_PHRASES) {
            val line = requireNotNull(KwsKeywords.line(phrase))
            val syllables = line.substringBefore('@').trim().split(Regex("\\s+"))
            assertEquals(
                "所有音节都必须在 tokens.txt 中：$phrase",
                emptySet<String>(),
                syllables.filterNot { it in tokens }.toSet(),
            )
        }
    }

    @Test
    fun pausePhraseLabelsAreRecognised() {
        org.junit.Assert.assertTrue(KwsKeywords.isPausePhrase("停一下"))
        org.junit.Assert.assertTrue(KwsKeywords.isPausePhrase("先停下来"))
        org.junit.Assert.assertFalse(KwsKeywords.isPausePhrase("小派"))
    }

    @Test
    fun blankAndDuplicateWordsAreDropped() {
        assertNull(KwsKeywords.line(" "))
        assertEquals(
            listOf("x iǎo m ǐn @小敏"),
            KwsKeywords.lines(listOf("小敏", " ", "小敏")),
        )
    }
}
