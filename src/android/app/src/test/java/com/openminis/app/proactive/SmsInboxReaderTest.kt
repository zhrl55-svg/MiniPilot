package com.openminis.app.proactive

import org.junit.Assert.assertEquals
import org.junit.Test

class SmsInboxReaderTest {
    @Test
    fun `toCandidates filters by cutoff, sorts newest first, truncates and caps`() {
        val messages = listOf(
            SmsInput(1, "10086", "old", 999),
            SmsInput(2, "10010", "a".repeat(600), 2_000),
            SmsInput(3, "95588", "at-cutoff", 1_000),
            SmsInput(4, "1069", "newest", 3_000),
        )
        val out = SmsInboxReader.toCandidates(messages, cutoffMs = 1_000, limit = 2, maxBodyChars = 500)
        assertEquals(listOf(4L, 2L), out.map { it.id })
        assertEquals(500, out[1].body.length)
        assertEquals(3_000L, out[0].dateMs)
        assertEquals("1069", out[0].address)
    }
}
