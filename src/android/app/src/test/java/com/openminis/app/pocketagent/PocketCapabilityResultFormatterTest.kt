package com.openminis.app.pocketagent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [P1-1/P1-2 pocket_capability] Output rules from design §5.6 plus review
 * rulings #3/#4: an empty result is a valid successful query, and `time_range`
 * is accepted but explicitly reported as not applied.
 */
class PocketCapabilityResultFormatterTest {

    private fun format(
        rows: List<TicketRow>,
        maxResults: Int = 8,
        timeRange: String? = null,
    ) = PocketCapabilityResultFormatter.format(
        rows = rows,
        from = "北京南",
        to = "上海虹桥",
        date = "2026-12-05",
        maxResults = maxResults,
        timeRange = timeRange,
    )

    @Test
    fun `rows of the same train merge their seat classes into one line`() {
        val rows = listOf(
            TicketRow("G1", linkedMapOf("二等座" to SeatPrice("123", "有"))),
            TicketRow("G1", linkedMapOf("一等座" to SeatPrice("196", "5"))),
            TicketRow("D2", linkedMapOf("二等座" to SeatPrice("99", "无"))),
        )

        val result = format(rows)

        assertTrue(result.success)
        // One numbered line per train, not per input row.
        assertEquals(1, Regex("(?m)^\\d+\\. G1 ").findAll(result.output).count())
        val line = result.output.lineSequence().first { it.contains("G1") }
        assertTrue("merged line must keep 二等座: $line", line.contains("二等座 123元/有"))
        assertTrue("merged line must add 一等座: $line", line.contains("一等座 196元/5张"))
        // The second train keeps its own line.
        assertTrue(result.output.contains("D2"))
        assertTrue(result.output.contains("二等座 99元/无"))
    }

    @Test
    fun `empty result is a successful query with explicit wording`() {
        val result = format(emptyList())

        assertTrue("empty is a valid result, not a governance failure", result.success)
        assertTrue(result.output.contains("没有查到符合条件的车次"))
        assertTrue(result.output.contains("北京南"))
        assertTrue(result.output.contains("上海虹桥"))
    }

    @Test
    fun `supplied time range is reported as not applied`() {
        val rows = listOf(TicketRow("G1", linkedMapOf("二等座" to SeatPrice("123", "有"))))

        val result = format(rows, timeRange = "08:00-10:00")

        assertTrue(result.success)
        assertTrue(
            "output must say the window was not filtered on: ${result.output}",
            result.output.contains("未按 08:00-10:00 筛选"),
        )
    }

    @Test
    fun `absent time range adds no not-applied note`() {
        val rows = listOf(TicketRow("G1", linkedMapOf("二等座" to SeatPrice("123", "有"))))

        val result = format(rows, timeRange = null)

        assertFalse(result.output.contains("未按"))
    }

    @Test
    fun `more trains than max results are truncated with a remaining count`() {
        val rows = listOf(
            TicketRow("G1", linkedMapOf("二等座" to SeatPrice("123", "有"))),
            TicketRow("G2", linkedMapOf("二等座" to SeatPrice("130", "有"))),
            TicketRow("G3", linkedMapOf("二等座" to SeatPrice("140", "有"))),
        )

        val result = format(rows, maxResults = 2)

        assertTrue(result.success)
        assertTrue(result.output.contains("G1"))
        assertTrue(result.output.contains("G2"))
        assertTrue("truncation must say how many were hidden: ${result.output}",
            result.output.contains("其余 1 趟未展开"))
        assertFalse("the third train must not be printed", result.output.contains("G3"))
    }
}
