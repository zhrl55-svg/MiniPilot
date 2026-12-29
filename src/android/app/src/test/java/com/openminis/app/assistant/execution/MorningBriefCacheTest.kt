package com.openminis.app.assistant.execution

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class MorningBriefCacheTest {
    private val dir = Files.createTempDirectory("morning-brief-test").toFile()

    @Test
    fun `write then read round trips and leaves no tmp file`() {
        MorningBriefCache.write(dir, "2026-12-23", """{"date":"2026-12-23"}""")
        assertEquals("""{"date":"2026-12-23"}""", MorningBriefCache.read(dir, "2026-12-23"))
        assertTrue(dir.listFiles()!!.none { it.name.endsWith(".tmp") })
    }

    @Test
    fun `missing date returns null and yesterday is not reused`() {
        MorningBriefCache.write(dir, "2026-12-22", """{"date":"2026-12-22"}""")
        assertNull(MorningBriefCache.read(dir, "2026-12-23"))
    }

    @Test
    fun `corrupt json is treated as missing`() {
        MorningBriefCache.write(dir, "2026-12-23", "{half")
        assertNull(MorningBriefCache.read(dir, "2026-12-23"))
    }

    @Test
    fun `cache with domestic and intl news counts as complete`() {
        assertTrue(
            MorningBriefCache.isComplete(
                """{"date":"2026-12-23","news":{"domestic":[{"title":"a"}],"intl":[{"title":"b"}]}}""",
            ),
        )
    }

    @Test
    fun `cache without news is not complete`() {
        // 2026-12-29 的现场：天气和行情抓到了，三条新闻全超时 → 这份缓存不能再算命中。
        assertFalse(
            MorningBriefCache.isComplete(
                """{"date":"2026-12-29","weather":{"data":{"city":"甘州区"}},"market":{"a_share":{}}}""",
            ),
        )
    }

    @Test
    fun `cache missing either news category is not complete`() {
        assertFalse(
            MorningBriefCache.isComplete(
                """{"date":"2026-12-29","news":{"domestic":[{"title":"a"}]}}""",
            ),
        )
        assertFalse(
            MorningBriefCache.isComplete(
                """{"date":"2026-12-29","news":{"intl":[{"title":"b"}]}}""",
            ),
        )
        assertFalse(
            MorningBriefCache.isComplete(
                """{"date":"2026-12-29","news":{"domestic":[],"intl":[]}}""",
            ),
        )
    }

    @Test
    fun `broken or missing json is not complete`() {
        assertFalse(MorningBriefCache.isComplete(null))
        assertFalse(MorningBriefCache.isComplete(""))
        assertFalse(MorningBriefCache.isComplete("{half"))
    }

    @Test
    fun `merge keeps the old fields the new fetch did not provide`() {
        val old = """{"date":"2026-12-29","weather":{"data":{"city":"甘州区"}},"market":{"a_share":{}}}"""
        val fresh = """{"date":"2026-12-29","news":{"domestic":[{"title":"a"}],"intl":[{"title":"b"}]}}"""
        val merged = JSONObject(MorningBriefCache.merge(old, fresh))
        assertEquals("甘州区", merged.getJSONObject("weather").getJSONObject("data").getString("city"))
        assertTrue(merged.has("market"))
        assertEquals("a", merged.getJSONObject("news").getJSONArray("domestic").getJSONObject(0).getString("title"))
    }
}
