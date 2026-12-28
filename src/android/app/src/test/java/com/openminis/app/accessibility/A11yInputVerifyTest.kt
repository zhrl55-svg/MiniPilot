package com.openminis.app.accessibility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [A11yInputVerify] — read-back verification rules for `input text` / `input clear`. */
class A11yInputVerifyTest {

    @Test
    fun exactChineseReadBackVerifies() {
        assertTrue(A11yInputVerify.textMatches("早上好，测试", "早上好，测试", false))
    }

    @Test
    fun partialOrExtraTextDoesNotVerify() {
        assertFalse(A11yInputVerify.textMatches("早上好", "早上", false))
        assertFalse(A11yInputVerify.textMatches("早上好", "早上好！", false))
    }

    @Test
    fun unreadableFieldIsNeverVerified() {
        assertFalse(A11yInputVerify.textMatches("x", null, false))
        assertFalse(A11yInputVerify.clearMatches(null, false))
    }

    @Test
    fun hintTextCountsAsEmpty() {
        assertFalse(A11yInputVerify.textMatches("x", "请输入", true))
        assertTrue(A11yInputVerify.clearMatches("提示", true))
    }

    @Test
    fun clearRequiresEmptyField() {
        assertTrue(A11yInputVerify.clearMatches("", false))
        assertFalse(A11yInputVerify.clearMatches("残留", false))
    }

    @Test
    fun previewIsBoundedAndHidesHint() {
        assertEquals(81, A11yInputVerify.preview("a".repeat(200), false).length)
        assertEquals("", A11yInputVerify.preview("请输入", true))
    }

    @Test
    fun pollUntilWaitsForTheFieldToCatchUp() {
        val reads = ArrayDeque(listOf("old", "old", "新文本"))
        val value = A11yInputVerify.pollUntil(1_000, 5, { reads.removeFirst() }) { it == "新文本" }
        assertEquals("新文本", value)
    }

    @Test
    fun pollUntilReturnsLastValueWhenNeverMatched() {
        var calls = 0
        val value = A11yInputVerify.pollUntil(60, 10, { calls++; "stale" }) { it == "never" }
        assertEquals("stale", value)
        assertTrue(calls >= 2)
    }
}
