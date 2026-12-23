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
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

class MorningBriefLoaderTest {
    private val dir = Files.createTempDirectory("morning-loader-test").toFile()
    private val valid = """{"date":"2026-12-23","weather":{"data":{"city":"张掖市"}}}"""

    @Test
    fun `valid cache is reused without calling fetch`() = runBlocking {
        MorningBriefCache.write(dir, "2026-12-23", valid)
        val calls = AtomicInteger()
        val r = MorningBriefLoader.loadOrFetch(dir, "2026-12-23") {
            calls.incrementAndGet()
            JSONObject("""{"weather":{}}""")
        }
        assertEquals(valid, r.json)
        assertFalse(r.fetched)
        assertEquals(0, calls.get())
    }

    @Test
    fun `corrupt cache triggers fetch and overwrites`() = runBlocking {
        MorningBriefCache.write(dir, "2026-12-23", "{half")
        val r = MorningBriefLoader.loadOrFetch(dir, "2026-12-23") { JSONObject(valid) }
        assertTrue(r.fetched)
        assertEquals(valid, r.json)
        assertEquals(valid, MorningBriefCache.read(dir, "2026-12-23"))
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
        assertTrue(results.all { it.json == valid })
    }
}
