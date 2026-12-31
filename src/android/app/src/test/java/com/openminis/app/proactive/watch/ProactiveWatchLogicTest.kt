package com.openminis.app.proactive.watch

import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.ZoneOffset

class ProactiveWatchLogicTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val zone = ZoneOffset.ofHours(8)
    private val now = 1_798_761_600_000L // 2027-01-01T00:00:00Z = 08:00 +08:00

    private fun iso(ms: Long) = WatchSchedule.formatCheckedAt(ms, zone)

    private val watchlistJson = """
        {
          "version": 1,
          "updated": "2026-12-31T22:55:00+08:00",
          "items": [
            {
              "id": "minimax-signin",
              "title": "MiniMax 每日签到",
              "watch": "签到脚本是否能恢复",
              "check": "看当天日志",
              "frequency": "daily",
              "change_rule": "从失败变成功",
              "status": "active",
              "last_state": "failing",
              "last_checked": "2026-12-31T09:20:00+08:00"
            },
            {
              "id": "probe-file",
              "title": "探针文件",
              "frequency": "hourly",
              "change_rule": "出现『已恢复』",
              "status": "active",
              "last_state": "",
              "last_checked": "",
              "probe": { "kind": "file", "path": "/var/minis/shared/proactive/probe.txt", "mode": "contains", "pattern": "状态：(已恢复|未恢复)" }
            }
          ]
        }
    """.trimIndent()

    @Test
    fun `parse reads items probes and report session`() {
        val snap = WatchlistCodec.parse(watchlistJson)
        assertNull(snap.parseError)
        assertEquals(2, snap.items.size)
        assertFalse("natural-language-only item is not checkable", snap.items[0].isCheckable)
        assertTrue(snap.items[1].isCheckable)
        assertEquals("file", snap.items[1].probe?.kind)
        assertEquals("contains", snap.items[1].probe?.mode)
        assertEquals(WatchlistCodec.DEFAULT_REPORT_SESSION_ID, snap.reportSessionId)
    }

    @Test
    fun `parse honours notify_session override and rejects broken json`() {
        val snap = WatchlistCodec.parse("""{"notify_session":"abc-123","items":[]}""")
        assertEquals("abc-123", snap.reportSessionId)
        assertNotNull(WatchlistCodec.parse("{not json").parseError)
    }

    @Test
    fun `updateItem writes last_state and last_checked back leaving other fields intact`() {
        val out = WatchlistCodec.updateItem(
            watchlistJson, "probe-file",
            lastState = "match:已恢复",
            lastChecked = "2027-01-01T08:00:00+08:00",
            nowIso = "2027-01-01T08:00:00+08:00",
        )
        assertNotNull(out)
        val reread = WatchlistCodec.parse(out!!)
        assertEquals("match:已恢复", reread.items[1].lastState)
        assertEquals("2027-01-01T08:00:00+08:00", reread.items[1].lastChecked)
        assertEquals("MiniMax 每日签到", reread.items[0].title)
        assertEquals("failing", reread.items[0].lastState)
        assertNull(WatchlistCodec.updateItem(watchlistJson, "nope", "x", "y", "z"))
    }

    @Test
    fun `updateItem with null lastState only advances last_checked`() {
        val out = WatchlistCodec.updateItem(watchlistJson, "minimax-signin", null, "2027-01-01T08:00:00+08:00", "t")!!
        val item = WatchlistCodec.parse(out).items[0]
        assertEquals("failing", item.lastState)
        assertEquals("2027-01-01T08:00:00+08:00", item.lastChecked)
    }

    @Test
    fun `frequency windows drive due and next due`() {
        assertEquals(WatchSchedule.HOURLY_MS, WatchSchedule.intervalMs("hourly"))
        assertEquals(WatchSchedule.DAILY_MS, WatchSchedule.intervalMs("daily"))
        assertEquals(WatchSchedule.WEEKLY_MS, WatchSchedule.intervalMs("weekly"))
        assertEquals(WatchSchedule.DAILY_MS, WatchSchedule.intervalMs("whatever"))

        val hourly = WatchItem("a", "A", "", "", "hourly", "", "active", "s", iso(now - 59 * 60_000L), null)
        val daily = WatchItem("b", "B", "", "", "daily", "", "active", "s", iso(now - 60_000L), null)
        assertFalse(WatchSchedule.isDue(hourly, now))
        assertEquals(now + 60_000L, WatchSchedule.dueAtMs(hourly, now))
        assertFalse(WatchSchedule.isDue(daily, now))

        val fresh = WatchItem("c", "C", "", "", "weekly", "", "active", "", "", null)
        assertEquals("no last_checked is due immediately", now, WatchSchedule.dueAtMs(fresh, now))
        assertTrue(WatchSchedule.isDue(fresh, now))
    }

    @Test
    fun `nextDue only considers active checkable items`() {
        val probe = WatchProbe(WatchProbe.KIND_FILE, WatchProbe.MODE_EXISTS, path = "/var/minis/shared/x")
        val checkable = WatchItem("a", "A", "", "", "hourly", "", "active", "s", iso(now - 30 * 60_000L), probe)
        val untyped = WatchItem("b", "B", "", "", "hourly", "", "active", "s", "", null)
        val dropped = WatchItem("c", "C", "", "", "hourly", "", "dropped", "s", "", probe)
        val due = WatchSchedule.nextDueMs(listOf(untyped, dropped, checkable), now)
        assertEquals(now + 30 * 60_000L, due)
        assertNull(WatchSchedule.nextDueMs(listOf(untyped, dropped), now))
    }

    @Test
    fun `parseCheckedAt tolerates bad values and formatCheckedAt round trips`() {
        assertNull(WatchSchedule.parseCheckedAt(""))
        assertNull(WatchSchedule.parseCheckedAt("not a date"))
        val s = iso(now)
        assertEquals("2027-01-01T08:00:00+08:00", s)
        assertEquals(now, WatchSchedule.parseCheckedAt(s))
    }

    @Test
    fun `classify baseline unchanged changed`() {
        assertEquals(WatchSchedule.Transition.BASELINE, WatchSchedule.classify("", "match"))
        assertEquals(WatchSchedule.Transition.BASELINE, WatchSchedule.classify(null, "match"))
        assertEquals(WatchSchedule.Transition.UNCHANGED, WatchSchedule.classify("match", " Match "))
        assertEquals(WatchSchedule.Transition.UNCHANGED, WatchSchedule.classify("3  expired", "3 expired"))
        assertEquals(WatchSchedule.Transition.CHANGED, WatchSchedule.classify("failing", "match"))
    }

    @Test
    fun `resolveHostPath maps global mounts and refuses escapes`() {
        val filesDir = tmp.newFolder("files")
        assertEquals(
            File(filesDir, "minis-global/shared/proactive/watchlist.json").path,
            WatchProbeEvaluator.resolveHostPath(filesDir, "/var/minis/shared/proactive/watchlist.json")?.path,
        )
        assertEquals(
            File(filesDir, "minis-global/memory/2027-01-01.md").path,
            WatchProbeEvaluator.resolveHostPath(filesDir, "/var/minis/memory/2027-01-01.md")?.path,
        )
        assertNull(WatchProbeEvaluator.resolveHostPath(filesDir, "/var/minis/shared/../secret"))
        assertNull(WatchProbeEvaluator.resolveHostPath(filesDir, "/etc/passwd"))
    }

    @Test
    fun `file probe sha256 contains exists and missing`() {
        val filesDir = tmp.newFolder("files")
        val dir = File(filesDir, "minis-global/shared/proactive").apply { mkdirs() }
        val probeFile = File(dir, "probe.txt").apply { writeText("状态：未恢复\n", Charsets.UTF_8) }

        val contains = WatchProbe(WatchProbe.KIND_FILE, WatchProbe.MODE_CONTAINS, path = "/var/minis/shared/proactive/probe.txt", pattern = "状态：(已恢复|未恢复)")
        assertEquals("match:未恢复", WatchProbeEvaluator.evaluate(contains, filesDir, now, zone))

        probeFile.writeText("状态：已恢复\n", Charsets.UTF_8)
        assertEquals("match:已恢复", WatchProbeEvaluator.evaluate(contains, filesDir, now, zone))

        val noMatch = contains.copy(pattern = "绝不匹配的字符串")
        assertEquals("no-match", WatchProbeEvaluator.evaluate(noMatch, filesDir, now, zone))

        val sha = WatchProbe(WatchProbe.KIND_FILE, WatchProbe.MODE_SHA256, path = "/var/minis/shared/proactive/probe.txt")
        val first = WatchProbeEvaluator.evaluate(sha, filesDir, now, zone)
        assertTrue(first.startsWith("sha256:"))
        assertEquals(7 + 12, first.length)
        probeFile.writeText("changed\n", Charsets.UTF_8)
        assertTrue(first != WatchProbeEvaluator.evaluate(sha, filesDir, now, zone))

        val exists = WatchProbe(WatchProbe.KIND_FILE, WatchProbe.MODE_EXISTS, path = "/var/minis/shared/proactive/probe.txt")
        assertEquals("present", WatchProbeEvaluator.evaluate(exists, filesDir, now, zone))
        probeFile.delete()
        assertEquals("missing", WatchProbeEvaluator.evaluate(exists, filesDir, now, zone))
        assertEquals("missing", WatchProbeEvaluator.evaluate(contains, filesDir, now, zone))
        assertEquals("missing", WatchProbeEvaluator.evaluate(sha, filesDir, now, zone))
    }

    @Test
    fun `file probe expands date placeholder and picks newest glob match`() {
        val filesDir = tmp.newFolder("files")
        val mem = File(filesDir, "minis-global/memory").apply { mkdirs() }
        File(mem, "2027-01-01.md").writeText("今天的日志：MiniMax 签到 成功\n", Charsets.UTF_8)
        File(mem, "2026-12-31.md").writeText("昨天：失败\n", Charsets.UTF_8)
        val dateProbe = WatchProbe(WatchProbe.KIND_FILE, WatchProbe.MODE_CONTAINS, path = "/var/minis/memory/{date}.md", pattern = "MiniMax 签到 (成功|失败)")
        assertEquals("match:成功", WatchProbeEvaluator.evaluate(dateProbe, filesDir, now, zone))

        val older = File(mem, "2026-12-30.md").apply { writeText("glob older\n", Charsets.UTF_8) }
        older.setLastModified(now - 200_000L)
        // 2026-12-31.md already exists; make it the newest so the glob picks it.
        File(mem, "2026-12-31.md").apply { writeText("glob newest\n", Charsets.UTF_8); setLastModified(now - 10_000L) }
        val globProbe = WatchProbe(WatchProbe.KIND_FILE, WatchProbe.MODE_CONTAINS, path = "/var/minis/memory/2026-12-3*.md", pattern = "glob (\\w+)")
        assertEquals("match:newest", WatchProbeEvaluator.evaluate(globProbe, filesDir, now, zone))
        // The {date} placeholder must not be affected by the glob rewrite above.
        File(mem, "2027-01-01.md").writeText("今天的日志：MiniMax 签到 成功\n", Charsets.UTF_8)
    }

    @Test
    fun `http probe contains and sha256 use injected fetcher`() {
        val filesDir = tmp.newFolder("files")
        val body = "status: restored".toByteArray()
        val contains = WatchProbe(WatchProbe.KIND_HTTP, WatchProbe.MODE_CONTAINS, url = "https://example.invalid/x", pattern = "status: (\\w+)")
        assertEquals(
            "match:restored",
            WatchProbeEvaluator.evaluate(contains, filesDir, now, zone) { _, _ -> body },
        )
        val sha = WatchProbe(WatchProbe.KIND_HTTP, WatchProbe.MODE_SHA256, url = "https://example.invalid/x")
        assertEquals(
            WatchProbeEvaluator.sha256Prefix(body).let { "sha256:$it" },
            WatchProbeEvaluator.evaluate(sha, filesDir, now, zone) { _, _ -> body },
        )
        var caught: Throwable? = null
        try {
            WatchProbeEvaluator.evaluate(contains, filesDir, now, zone) { _, _ -> throw java.io.IOException("HTTP 500") }
        } catch (t: Throwable) {
            caught = t
        }
        assertTrue(caught is java.io.IOException)
    }

    @Test
    fun `probe support validation`() {
        assertTrue(WatchProbe(WatchProbe.KIND_FILE, WatchProbe.MODE_SHA256, path = "/var/minis/shared/a").supported)
        assertFalse(WatchProbe(WatchProbe.KIND_FILE, WatchProbe.MODE_SHA256, path = "").supported)
        assertFalse(WatchProbe(WatchProbe.KIND_FILE, WatchProbe.MODE_CONTAINS, path = "/var/minis/shared/a").supported)
        assertFalse(WatchProbe("shell", WatchProbe.MODE_SHA256, path = "/x").supported)
        assertTrue(WatchProbe(WatchProbe.KIND_HTTP, WatchProbe.MODE_CONTAINS, url = "https://e/x", pattern = "a").supported)
        assertFalse(WatchProbe(WatchProbe.KIND_HTTP, WatchProbe.MODE_EXISTS, url = "https://e/x").supported)
    }

    @Test
    fun `watchlist checker sources do not depend on minis-scheduled`() {
        val files = listOf(
            "proactive/watch/WatchlistModel.kt",
            "proactive/watch/WatchlistStore.kt",
            "proactive/watch/ProactiveWatchEngine.kt",
            "proactive/watch/ProactiveWatchScheduler.kt",
            "proactive/watch/ProactiveWatchAlarmReceiver.kt",
            "proactive/watch/ProactiveWatchNotifier.kt",
        )
        val forbidden = listOf("ScheduledTaskManager", "ScheduledAgentRunner", "HeadlessChatRunner", "ScheduledTaskStore")
        for (f in files) {
            // Comments may explain what this module deliberately does NOT use;
            // only executable lines count.
            val code = ProductionSources.read(f).lineSequence()
                .filterNot { line ->
                    val t = line.trimStart()
                    t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")
                }
                .joinToString("\n")
            for (word in forbidden) {
                assertFalse("$f must not reference $word", code.contains(word))
            }
            // Device is Android 12 (API 31): InputStream.readNBytes is API 33+
            // and throws NoSuchMethodError there (observed on-device 2026-12-31).
            assertFalse("$f must not call API-33 readNBytes", code.contains("readNBytes("))
        }
    }
}
