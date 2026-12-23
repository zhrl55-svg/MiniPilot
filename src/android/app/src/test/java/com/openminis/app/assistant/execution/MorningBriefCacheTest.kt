package com.openminis.app.assistant.execution

import org.junit.Assert.assertEquals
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
}
