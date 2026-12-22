package com.openminis.app.proactive

import org.junit.Assert.assertEquals
import org.junit.Test

class MorningDigestStoreCodecTest {
    @Test
    fun `items round trip through json`() {
        val items = listOf(DigestItem("交电费", "今天截止", "sms", "15:00"), DigestItem("牙医"))
        assertEquals(items, MorningDigestStore.decodeItems(MorningDigestStore.encodeItems(items)))
        assertEquals(emptyList<DigestItem>(), MorningDigestStore.decodeItems("broken"))
    }

    @Test
    fun `pruneDates keeps seven days including today`() {
        val dates = setOf("2026-12-15", "2026-12-16", "2026-12-22", "2026-12-23")
        assertEquals(
            setOf("2026-12-16", "2026-12-22"),
            MorningDigestStore.pruneDates(dates, today = "2026-12-22", keepDays = 7),
        )
    }
}
