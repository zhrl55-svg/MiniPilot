package com.openminis.app.assistant.execution

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class MorningBriefFetcherTest {

    @Test
    fun `sina s_ and gb_ lines parse into a_share and us blocks`() {
        val raw = """
            var hq_str_s_sh000001="上证指数,3624.2613,4.5213,0.12,1000,2000";
            var hq_str_gb_dji="道琼斯,49799.8281,0.45,49799.8281,49799.8281,2026-12-22 05:44:04";
            var hq_str_gb_ixic="纳斯达克,25017.2838,0.52,25017.2838,25017.2838,2026-12-22 06:30:00";
        """.trimIndent()
        val out = MorningBriefFetcher.parseSinaMarket(raw)
        val a = out.getJSONObject("a_share").getJSONObject("s_sh000001")
        assertEquals("上证指数", a.getString("name"))
        assertEquals("3624.2613", a.getString("price"))
        assertEquals("4.5213", a.getString("chg"))
        assertEquals("0.12", a.getString("pct"))
        val us = out.getJSONObject("us").getJSONObject("gb_dji")
        assertEquals("道琼斯", us.getString("name"))
        assertEquals("49799.8281", us.getString("price"))
        assertEquals("0.45", us.getString("pct"))
        assertEquals("2026-12-22 05:44:04", us.getString("time"))
        assertEquals("25017.2838", out.getJSONObject("us").getJSONObject("gb_ixic").getString("price"))
    }

    @Test
    fun `empty or malformed response parses to empty object`() {
        val out = MorningBriefFetcher.parseSinaMarket("not a quote")
        assertEquals(0, out.length())
        assertFalse(out.has("a_share"))
        assertFalse(out.has("us"))
    }

    @Test
    fun `news block keeps reachable categories and drops unreachable ones`() {
        fun item(title: String) = com.openminis.app.tools.NewsSearchTool.NewsItem(
            title = title, source = "s", link = "", publishedAt = 0L, description = "",
        )
        val out = MorningBriefFetcher.newsBlock(listOf(item("国内一")), null, listOf(item("财经一")))!!
        assertEquals("国内一", out.getJSONArray("domestic").getJSONObject(0).getString("title"))
        assertEquals("财经一", out.getJSONArray("finance").getJSONObject(0).getString("title"))
        assertFalse(out.has("intl"))
    }

    @Test
    fun `news block is null when every category is unreachable or empty`() {
        assertEquals(null, MorningBriefFetcher.newsBlock(null, null, null))
        assertEquals(null, MorningBriefFetcher.newsBlock(emptyList(), null, emptyList()))
    }

    @Test
    fun `fetch merges available sources and omits failed ones`() = runBlocking {
        val now = LocalDate.of(2026, 12, 23).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val w = JSONObject("""{"data":{"city":"张掖市"}}""")
        val m = JSONObject("""{"a_share":{"s_sh000001":{"name":"上证指数"}}}""")
        val out = MorningBriefFetcher.fetch(
            now = now,
            weather = { w },
            news = { null },
            market = { m },
            budgetMs = 5000L,
        )!!
        assertEquals("张掖市", out.getJSONObject("weather").getJSONObject("data").getString("city"))
        assertTrue(out.has("market"))
        assertFalse(out.has("news"))
        assertEquals("2026-12-23", out.getString("date"))
    }

    @Test
    fun `fetch returns null when every source fails`() = runBlocking {
        val out = MorningBriefFetcher.fetch(
            now = 0L,
            weather = { throw RuntimeException("boom") },
            news = { null },
            market = { null },
        )
        assertNull(out)
    }

    @Test
    fun `fetch respects the total budget`() = runBlocking {
        val start = System.currentTimeMillis()
        val out = MorningBriefFetcher.fetch(
            now = 0L,
            weather = { null },
            news = { delay(10_000); null },
            market = { null },
            budgetMs = 200L,
        )
        assertNull(out)
        assertTrue(System.currentTimeMillis() - start < 3_000)
    }
}
