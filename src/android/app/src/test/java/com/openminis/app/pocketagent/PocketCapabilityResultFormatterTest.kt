package com.openminis.app.pocketagent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * [P1-1/P1-2 pocket_capability] Output rules from design §5.6 plus review
 * ruling #3: an empty result is a valid successful query. Departure windows
 * filter the rows and the remaining rows are ordered by departure time.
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
    fun `departure arrival and duration are printed for each train`() {
        val rows = listOf(
            TicketRow(
                trainNo = "G1",
                seats = linkedMapOf("二等座" to SeatPrice("123", "有")),
                startTime = "06:19",
                arriveTime = "12:16",
                duration = "05:57",
            ),
        )

        val result = format(rows)

        assertTrue(result.output, result.output.contains("G1  06:19→12:16（5时57分）"))
    }

    @Test
    fun `a departure window keeps only trains inside it and sorts them by departure`() {
        val rows = listOf(
            TicketRow(
                trainNo = "G9",
                seats = linkedMapOf(),
                startTime = "13:30",
            ),
            TicketRow(
                trainNo = "G2",
                seats = linkedMapOf(),
                startTime = "08:05",
            ),
            TicketRow(
                trainNo = "G1",
                seats = linkedMapOf(),
                startTime = "06:19",
            ),
        )

        val result = format(rows, timeRange = "06:00-12:00")

        assertTrue(result.success)
        assertTrue(result.output, result.output.contains("G1  06:19"))
        assertTrue(result.output, result.output.contains("G2  08:05"))
        assertFalse(result.output, result.output.contains("G9"))
        val trainOrder = Regex("""(?m)^\d+\. (\S+)""").findAll(result.output).map { it.groupValues[1] }.toList()
        assertEquals(listOf("G1", "G2"), trainOrder)
    }

    @Test
    fun `without a window trains are still listed by departure time`() {
        val rows = listOf(
            TicketRow("G9", linkedMapOf(), startTime = "13:30"),
            TicketRow("G1", linkedMapOf(), startTime = "06:19"),
            TicketRow("G5", linkedMapOf(), startTime = "09:05"),
        )

        val result = format(rows)

        val trainOrder = Regex("""(?m)^\d+\. (\S+)""").findAll(result.output).map { it.groupValues[1] }.toList()
        assertEquals(listOf("G1", "G5", "G9"), trainOrder)
    }

    @Test
    fun `a row without a departure time is labelled and sorted last`() {
        val rows = listOf(
            TicketRow("G1", linkedMapOf(), startTime = ""),
            TicketRow("G2", linkedMapOf(), startTime = "07:00"),
        )

        val result = format(rows)

        val trainOrder = Regex("""(?m)^\d+\. (\S+)""").findAll(result.output).map { it.groupValues[1] }.toList()
        assertEquals(listOf("G2", "G1"), trainOrder)
        assertTrue(result.output, result.output.contains("G1  时刻未知"))
    }

    @Test
    fun `a departure window with no matching train is still a successful empty result`() {
        val rows = listOf(
            TicketRow(
                trainNo = "G9",
                seats = linkedMapOf(),
                startTime = "13:30",
            ),
        )

        val result = format(rows, timeRange = "06:00-12:00")

        assertTrue(result.success)
        assertTrue(result.output, result.output.contains("没有查到符合条件的车次"))
    }

    @Test
    fun `rows without a departure time cannot satisfy a departure window`() {
        val rows = listOf(
            TicketRow("G1", linkedMapOf("二等座" to SeatPrice("123", "有"))),
        )

        try {
            format(rows, timeRange = "06:00-12:00")
            fail("a time window must not be silently applied to rows without a departure time")
        } catch (error: IllegalArgumentException) {
            assertTrue(error.message.orEmpty(), error.message!!.contains("start_time"))
        }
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
        assertTrue("truncation must be visible in the header: ${result.output}",
            result.output.contains("已截断：仅展开前 2 趟，共 3 趟"))
        assertFalse("the third train must not be printed", result.output.contains("G3"))
    }

    @Test
    fun `header reports returned rows merged trains and completeness`() {
        val rows = listOf(
            TicketRow("G1", linkedMapOf("二等座" to SeatPrice("123", "有"))),
            TicketRow("G1", linkedMapOf("一等座" to SeatPrice("196", "5"))),
            TicketRow("D2", linkedMapOf("二等座" to SeatPrice("99", "无"))),
        )

        val result = format(rows)

        assertTrue(result.output, result.output.contains("12306 本次返回 3 行，合并为 2 趟；未截断（上限 8）"))
    }

    @Test
    fun `footer points at the snapshot instead of inviting a browser recheck`() {
        val rows = listOf(TicketRow("G1", linkedMapOf("二等座" to SeatPrice("123", "有"))))

        val result = format(rows)

        assertTrue(result.output, result.output.contains("数据快照：见上查询时间；余票实时变化。"))
        assertFalse("must not invite the model to open the ticket page: ${result.output}",
            result.output.contains("请以购票页为准"))
    }
}
