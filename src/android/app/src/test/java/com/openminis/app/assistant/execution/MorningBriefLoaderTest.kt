package com.openminis.app.assistant.execution

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

class MorningBriefLoaderTest {
    private val dir = Files.createTempDirectory("morning-loader-test").toFile()

    /** 完整缓存：天气 + 国内/国际新闻。 */
    private val valid =
        """{"date":"2026-12-23","weather":{"data":{"city":"张掖市"}},"news":{"domestic":[{"title":"a"}],"intl":[{"title":"b"}]}}"""

    /** 2026-12-29 的现场：新闻全超时，只剩天气和行情。 */
    private val partial =
        """{"date":"2026-12-23","weather":{"data":{"city":"张掖市"}}}"""

    @Before
    fun resetLoaderState() {
        // 重试冷却是进程级状态，别让它从一个用例漏到下一个。
        MorningBriefLoader.resetRetryState()
    }

    /** org.json 的键序不定，比内容不比字符串。 */
    private fun sameJson(a: String?, b: String): Boolean =
        JSONObject(a!!).toString() == JSONObject(b).toString()

    @Test
    fun `valid cache is reused without calling fetch`() = runBlocking {
        MorningBriefCache.write(dir, "2026-12-23", valid)
        val calls = AtomicInteger()
        val r = MorningBriefLoader.loadOrFetch(dir, "2026-12-23") {
            calls.incrementAndGet()
            JSONObject("""{"weather":{}}""")
        }
        assertTrue(sameJson(r.json, valid))
        assertFalse(r.fetched)
        assertEquals(0, calls.get())
    }

    @Test
    fun `cache without news is refetched and the news is merged in`() = runBlocking {
        MorningBriefCache.write(dir, "2026-12-23", partial)
        val calls = AtomicInteger()
        val r = MorningBriefLoader.loadOrFetch(dir, "2026-12-23") {
            calls.incrementAndGet()
            JSONObject(
                """{"date":"2026-12-23","news":{"domestic":[{"title":"a"}],"intl":[{"title":"b"}]}}""",
            )
        }
        assertEquals(1, calls.get())
        assertTrue(r.fetched)
        val merged = JSONObject(r.json!!)
        assertEquals("张掖市", merged.getJSONObject("weather").getJSONObject("data").getString("city"))
        assertEquals("a", merged.getJSONObject("news").getJSONArray("domestic").getJSONObject(0).getString("title"))
        assertEquals("b", merged.getJSONObject("news").getJSONArray("intl").getJSONObject(0).getString("title"))
    }

    @Test
    fun `a failed refetch keeps the old partial cache`() = runBlocking {
        MorningBriefCache.write(dir, "2026-12-23", partial)
        val r = MorningBriefLoader.loadOrFetch(dir, "2026-12-23") { null }
        assertEquals(partial, r.json)
        assertFalse(r.fetched)
        assertEquals(partial, MorningBriefCache.read(dir, "2026-12-23"))
    }

    @Test
    fun `corrupt cache triggers fetch and overwrites`() = runBlocking {
        MorningBriefCache.write(dir, "2026-12-23", "{half")
        val r = MorningBriefLoader.loadOrFetch(dir, "2026-12-23") { JSONObject(valid) }
        assertTrue(r.fetched)
        assertTrue(sameJson(r.json, valid))
        assertTrue(sameJson(MorningBriefCache.read(dir, "2026-12-23"), valid))
    }

    @Test
    fun `fetch returning null writes nothing and reports not fetched`() = runBlocking {
        val r = MorningBriefLoader.loadOrFetch(dir, "2026-12-23") { null }
        assertNull(r.json)
        assertFalse(r.fetched)
        assertFalse(File(dir, "2026-12-23.json").exists())
    }

    @Test
    fun `concurrent callers fetch once and share the result`() = runBlocking {
        val calls = AtomicInteger()
        val results = (1..2).map {
            async(Dispatchers.IO) {
                MorningBriefLoader.loadOrFetch(dir, "2026-12-24") {
                    calls.incrementAndGet()
                    delay(50)
                    JSONObject(valid)
                }
            }
        }.awaitAll()
        assertEquals(1, calls.get())
        assertTrue(results.all { sameJson(it.json, valid) })
    }
}
