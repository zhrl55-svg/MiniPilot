package com.openminis.app.proactive

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MorningDigestSummarizerTest {
    @Test
    fun `walk falls through throwing and null candidates to the first usable result`() = runBlocking {
        val calls = mutableListOf<Int>()
        val result = MorningDigestSummarizer.walk(listOf(1, 2, 3, 4)) { entry ->
            calls += entry
            when (entry) {
                1 -> throw IllegalStateException("boom")
                2 -> null
                else -> listOf(DigestItem("hit$entry"))
            }
        }
        assertEquals(listOf(DigestItem("hit3")), result)
        assertEquals(listOf(1, 2, 3), calls)
    }

    @Test
    fun `walk returns null when every candidate fails`() = runBlocking {
        assertNull(MorningDigestSummarizer.walk(listOf(1, 2)) { null })
    }
}
