package com.openminis.app.assistant.execution

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 新闻源的「主源 + 国内直连兜底」选择逻辑。
 *
 * 背景：2026-12-29 晨报里 Google News RSS 三条查询同时 SocketTimeoutException，
 * 播报稿只剩天气和行情（`MorningBriefFetcher rss 国内新闻 failed`）。中新网 RSS
 * 国内直连稳定，所以每个类别都多备一个源。
 */
class MorningBriefNewsFallbackTest {

    private fun item(title: String) = com.openminis.app.tools.NewsSearchTool.NewsItem(
        title = title, source = "s", link = "", publishedAt = 0L, description = "",
    )

    private val primary = MorningBriefFetcher.RssSource("https://primary", 24 * 60 * 60 * 1000L)
    private val fallback = MorningBriefFetcher.RssSource("https://fallback", 48 * 60 * 60 * 1000L)

    @Test
    fun `primary result wins when it has items`() = runBlocking {
        val out = MorningBriefFetcher.firstNonEmpty(listOf(primary, fallback), 300L) { src ->
            listOf(item("来自 ${src.url}"))
        }
        assertEquals("来自 https://primary", out!!.items.single().title)
    }

    @Test
    fun `fallback is used when the primary fails`() = runBlocking {
        val out = MorningBriefFetcher.firstNonEmpty(listOf(primary, fallback), 300L) { src ->
            if (src.url == "https://primary") null else listOf(item("兜底新闻"))
        }
        assertEquals("兜底新闻", out!!.items.single().title)
    }

    @Test
    fun `fallback is used when the primary returns no items`() = runBlocking {
        val out = MorningBriefFetcher.firstNonEmpty(listOf(primary, fallback), 300L) { src ->
            if (src.url == "https://primary") emptyList() else listOf(item("兜底新闻"))
        }
        assertEquals("兜底新闻", out!!.items.single().title)
    }

    @Test
    fun `both sources failing yields null`() = runBlocking {
        val out = MorningBriefFetcher.firstNonEmpty(listOf(primary, fallback), 300L) { null }
        assertNull(out)
    }

    @Test
    fun `a throwing source does not stop the other one`() = runBlocking {
        val out = MorningBriefFetcher.firstNonEmpty(listOf(primary, fallback), 300L) { src ->
            if (src.url == "https://primary") throw RuntimeException("boom") else listOf(item("兜底新闻"))
        }
        assertEquals("兜底新闻", out!!.items.single().title)
    }

    @Test
    fun `the winner does not wait for the slower source`() = runBlocking {
        val start = System.currentTimeMillis()
        val out = MorningBriefFetcher.firstNonEmpty(listOf(primary, fallback), 300L) { src ->
            if (src.url == "https://primary") {
                delay(50)
                listOf(item("主源"))
            } else {
                delay(10_000)
                listOf(item("慢兜底"))
            }
        }
        val elapsed = System.currentTimeMillis() - start
        assertEquals("主源", out!!.items.single().title)
        assertTrue("winner should not wait for the slow source", elapsed < 5_000)
    }

    @Test
    fun `every category has a domestic fallback source`() {
        val byKey = MorningBriefFetcher.NEWS_CATEGORIES.associateBy { it.key }
        assertEquals(setOf("domestic", "intl", "finance"), byKey.keys)
        byKey.values.forEach { category ->
            assertTrue(
                "fallback of ${category.key} must be a domestic host",
                category.fallbackUrl.startsWith("https://www.chinanews.com.cn/rss/"),
            )
            assertTrue("google query of ${category.key} must not be blank", category.googleQuery.isNotBlank())
        }
    }

    @Test
    fun `a story present in two categories is only kept in the specialised one`() {
        // 兜底源里「特朗普再施压古巴」既在滚动流（国内）也在国际专频里。
        val shared = item("特朗普再施压古巴：如果不能给出满意答复")
        val domesticOnly = item("注意防风保暖 元旦假期天气情况最新预报")
        val (d, i, f) = MorningBriefFetcher.dedupeAcrossCategories(
            listOf(shared, domesticOnly),
            listOf(shared),
            listOf(),
        )
        assertEquals(listOf("注意防风保暖 元旦假期天气情况最新预报"), d!!.map { it.title })
        assertEquals(listOf("特朗普再施压古巴：如果不能给出满意答复"), i!!.map { it.title })
        assertNull(f)
    }

    @Test
    fun `titles differing only in whitespace count as the same story`() {
        val a = item("超级工厂助力中国绿色能源装备丰富全球供给")
        val b = item("超级工厂助力中国绿色能源 装备丰富全球供给")
        // 专频优先：国际先收，国内那条被当成同一件事去掉；但国内不能因此整段为空，
        // 保留原始条目（宁可跨类重复一条标题）。
        val (d, i, _) = MorningBriefFetcher.dedupeAcrossCategories(listOf(a), listOf(b), null)
        assertEquals(listOf(a.title), d!!.map { it.title })
        assertEquals(listOf(b.title), i!!.map { it.title })
    }

    @Test
    fun `domestic is never wiped when its feed collides with intl`() {
        // 2027-01-02 现场：中新网 scroll-news.xml（国内兜底）与 world.xml（国际兜底）
        // 前 6 条完全相同，按 intl→finance→domestic 去重后 domestic 为空，
        // news.domestic 整个键消失。国内抓到过就必须留在结果里。
        val a = item("特朗普宣布对伊朗发动新一轮打击")
        val b = item("委内瑞拉总统称已做好准备")
        val c = item("日本本州岛附近发生地震")
        val (d, i, f) = MorningBriefFetcher.dedupeAcrossCategories(
            listOf(a, b, c),
            listOf(a, b, c),
            null,
        )
        assertEquals(listOf(a.title, b.title, c.title), d!!.map { it.title })
        assertEquals(listOf(a.title, b.title, c.title), i!!.map { it.title })
        assertNull(f)
    }

    @Test
    fun `blank titles are ignored so a category with only junk stays absent`() {
        val (d, i, _) = MorningBriefFetcher.dedupeAcrossCategories(
            listOf(item("   ")),
            listOf(item("正常标题")),
            null,
        )
        assertNull(d)
        assertEquals(listOf("正常标题"), i!!.map { it.title })
    }
}
