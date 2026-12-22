package com.openminis.app.proactive

import org.junit.Assert.assertEquals
import org.junit.Test

class MorningDigestRunnerTest {
    @Test
    fun `dateLabel formats a yyyy-MM-dd date for the message title`() {
        assertEquals("12月22日", MorningDigestRunner.dateLabel("2026-12-22"))
        assertEquals("1月5日", MorningDigestRunner.dateLabel("2027-01-05"))
    }
}
