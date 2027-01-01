package com.openminis.app.proactive.patrol

import com.openminis.app.ProductionSources
import com.openminis.app.proactive.watch.WatchProbe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.ZoneOffset

class PatrolLogicTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val zone = ZoneOffset.ofHours(8)
    // 2027-01-01 08:00 +08:00
    private val now = 1_798_761_600_000L

    @Test
    fun `config defaults and overrides parse without recompiling`() {
        val def = PatrolConfigCodec.parse("{}")
        assertTrue(def.enabled)
        assertEquals(listOf("09:00", "21:00"), def.times)
        assertEquals(PatrolConfig.DEFAULT_REPORT_SESSION_ID, def.notifySession)
        assertEquals(PatrolConfig.DEFAULT_RULES_FILE, def.rulesFile)
        assertEquals(6, def.maxBodyLines)
        assertTrue(def.excludedTopics.contains("magpie"))

        val custom = PatrolConfigCodec.parse(
            """
            {
              "enabled": false,
              "times": ["21:30", "7:05", "bogus"],
              "notify_session": "abc-session",
              "rules_file": "/var/minis/shared/proactive/my-rules.md",
              "max_body_lines": 4,
              "excluded_topics": ["A股", "magpie"],
              "readonly_probes": [
                { "id": "status", "title": "状态页", "probe": { "kind": "http", "url": "https://example.invalid/status", "mode": "contains", "pattern": "ok" } },
                { "id": "bad", "title": "非法", "probe": { "kind": "http", "url": "https://example.invalid/x", "mode": "exists" } }
              ]
            }
            """.trimIndent(),
        )
        assertFalse(custom.enabled)
        assertEquals(listOf("7:05", "21:30"), custom.times)
        assertEquals("abc-session", custom.notifySession)
        assertEquals("/var/minis/shared/proactive/my-rules.md", custom.rulesFile)
        assertEquals(4, custom.maxBodyLines)
        assertEquals(listOf("A股", "magpie"), custom.excludedTopics)
        assertEquals(1, custom.readonlyProbes.size)
        assertEquals("status", custom.readonlyProbes[0].id)

        // Broken json falls back to defaults instead of crashing.
        assertEquals(PatrolConfig(), PatrolConfigCodec.parse("{not json"))
    }

    @Test
    fun `schedule picks next slot today or tomorrow`() {
        // 08:00 → today 09:00 (+1h)
        assertEquals(now + 3_600_000L, PatrolSchedule.nextDueMs(listOf("09:00", "21:00"), now, zone))
        // 22:00 → tomorrow 09:00
        val tenPm = now + 14 * 3_600_000L
        assertEquals(now + 25 * 3_600_000L, PatrolSchedule.nextDueMs(listOf("09:00", "21:00"), tenPm, zone))
        // exactly at a slot → that slot is not "next"; take the following one
        assertEquals(now + 13 * 3_600_000L, PatrolSchedule.nextDueMs(listOf("09:00", "21:00"), now + 3_600_000L, zone))
        // empty/invalid times fall back to +12h rather than never firing
        assertEquals(now + 12 * 3_600_000L, PatrolSchedule.nextDueMs(listOf("bad"), now, zone))
    }

    @Test
    fun `next trigger catches up a missed slot and otherwise waits for next`() {
        // last run 10h ago, slot 07:00 already passed at 08:00 → catch up near now
        val catchUp = PatrolScheduler.nextTriggerMs(listOf("07:00", "21:00"), now - 10 * 3_600_000L, now, zone)
        assertTrue("missed slot should catch up near now, got ${catchUp - now}", catchUp in (now + 1_000)..(now + 5_000))
        // already ran after the most recent slot → wait for the next one (21:00, ~13h away)
        val next = PatrolScheduler.nextTriggerMs(listOf("07:00", "21:00"), now - 60_000L, now, zone)
        assertTrue("next slot 21:00 should be ~13h away, got ${(next - now) / 3_600_000.0}h", next - now in 12 * 3_600_000L..13 * 3_600_000L)
        // first ever run (never ran) with a slot already passed today → catch up soon
        val first = PatrolScheduler.nextTriggerMs(listOf("07:00", "21:00"), 0L, now, zone)
        assertTrue(first in (now + 1_000)..(now + 5_000))
    }

    @Test
    fun `fail signal honours negation and clipping`() {
        assertTrue(PatrolDigestCodec.failHits("任务失败：脚本报错").contains("失败"))
        assertFalse(PatrolDigestCodec.failHits("无未完成事项，已全部成功").contains("未完成"))
        assertTrue(PatrolDigestCodec.failHits("NO-INBOUND 超时").contains("NO-INBOUND"))
        assertEquals("abc…", PatrolDigestCodec.clip("abc   def", 3))
        assertEquals("abc def", PatrolDigestCodec.clip("abc \n def", 20))
    }

    @Test
    fun `task lines mirror digest py shape with fail flag`() {
        val tasks = listOf(
            PatrolTaskInput("每日签到", now - 3_600_000L, "已全部成功", true),
            PatrolTaskInput("报告同步", now - 2 * 3_600_000L, "同步失败：网络超时", null),
            PatrolTaskInput("老任务", now - 50 * 3_600_000L, "旧结果", null),
            PatrolTaskInput("没跑过", null, "", null),
        )
        val lines = PatrolDigestCodec.taskLines(tasks, now, zone)
        assertEquals(4, lines.size)
        assertTrue(lines[0].contains("每日签到"))
        assertFalse(lines[0].contains("FAIL"))
        assertTrue(lines[1].contains("⚠FAIL信号"))
        assertTrue(lines[2].contains("(2 天前)"))
        assertFalse(lines[2].contains("旧结果"))
        assertTrue(lines[3].contains("从未触发"))
        assertEquals(listOf("  (无启用任务)"), PatrolDigestCodec.taskLines(emptyList(), now, zone))

        val failedRun = PatrolDigestCodec.taskLines(
            listOf(PatrolTaskInput("x", now - 1000, "ok", lastRunOk = false)), now, zone,
        )
        assertTrue(failedRun[0].contains("上次运行未成功"))
    }

    @Test
    fun `memory projects sessions readonly and excluded build the four block digest`() {
        val filesDir = tmp.newFolder("files")
        val mem = File(filesDir, "minis-global/memory").apply { mkdirs() }
        File(mem, "2027-01-01.md").writeText("# 日志\n## 签到\n## 巡检\n", Charsets.UTF_8)
        val shared = File(filesDir, "minis-global/shared").apply { mkdirs() }
        val fresh = File(shared, "proj-new").apply { mkdirs(); setLastModified(now - 3_600_000L) }
        val old = File(shared, "proj-old").apply { mkdirs(); setLastModified(now - 5 * 86_400_000L) }

        val memory = PatrolDigestCodec.memoryLines(filesDir, now, zone)
        assertEquals(2, memory.size)
        assertTrue(memory[0].contains("2027-01-01: 签到；巡检"))
        assertTrue(memory[1].contains("2026-12-31: (无日志)"))

        val projects = PatrolDigestCodec.projectLines(filesDir, now)
        assertEquals(1, projects.size)
        assertTrue(projects[0].contains("proj-new"))
        assertFalse(projects.joinToString().contains("proj-old"))
        assertTrue(fresh.exists() && old.exists())

        val sessions = PatrolDigestCodec.sessionLines(
            listOf(PatrolSessionInput("讨论巡检", now - 60_000L, "最后一句")), zone,
        )
        assertTrue(sessions[0].contains("讨论巡检"))
        assertTrue(sessions[0].contains("最后一句"))

        val roResults = PatrolInputGatherer.runReadonlyProbes(
            filesDir,
            listOf(PatrolReadonlyProbe("p1", "状态页", WatchProbe(WatchProbe.KIND_HTTP, WatchProbe.MODE_CONTAINS, url = "https://x", pattern = "ok"))),
            now, zone,
        ) { _, _, _, _ -> "match:ok" } + PatrolInputGatherer.runReadonlyProbes(
            filesDir,
            listOf(PatrolReadonlyProbe("p2", "坏链接", WatchProbe(WatchProbe.KIND_HTTP, WatchProbe.MODE_SHA256, url = "https://y"))),
            now, zone,
        ) { _, _, _, _ -> throw java.io.IOException("HTTP 500") }
        val base = PatrolDigestCodec.build(
            now, zone,
            tasks = listOf("  - t | 从未触发"),
            memory = memory,
            projects = projects,
            sessions = sessions,
            readonly = emptyList(),
            excluded = listOf("A股", "magpie"),
        )
        assertTrue(base.contains("[now] 2027-01-01 08:00"))
        assertTrue(base.contains("[tasks]"))
        assertTrue(base.contains("[memory]"))
        assertTrue(base.contains("[projects]"))
        assertTrue(base.contains("[sessions]"))
        assertTrue(base.contains("[excluded] 已有专门任务播报，禁止重复汇报：A股、magpie"))
        // without readonly the digest has no [readonly] section
        assertFalse(base.contains("[readonly]"))
        val withRo = PatrolInputGatherer.withReadonly(base, roResults)
        assertTrue(withRo.contains("[readonly]\n  - 状态页 | 检查结果：match:ok"))
        assertTrue(withRo.contains("坏链接 | 检查出错：HTTP 500"))
        assertTrue(withRo.indexOf("[readonly]") < withRo.indexOf("[excluded]"))
    }

    @Test
    fun `judge output parsing distinguishes silence from report and caps lines`() {
        val silent = PatrolJudge.parseDecision("巡检 21:00：无值得汇报的事项", 6)
        assertFalse(silent.report)
        assertEquals("巡检 21:00：无值得汇报的事项", silent.reason)

        val silentTight = PatrolJudge.parseDecision("巡检21:30: 无值得汇报的事项\n", 6)
        assertFalse(silentTight.report)

        val blank = PatrolJudge.parseDecision("   ", 6)
        assertFalse(blank.report)
        assertEquals("模型无输出", blank.reason)

        val report = PatrolJudge.parseDecision(
            "报告同步任务最近一次失败，今天仍会重跑\n- 证据：任务「报告同步」01-01 07:00 结果含 FAIL\n- 证据：会话「同步排查」\n建议：看一次同步日志",
            6,
        )
        assertTrue(report.report)
        assertEquals(4, report.lines.size)
        assertEquals("报告同步任务最近一次失败，今天仍会重跑", report.conclusion)

        val long = PatrolJudge.parseDecision((1..9).joinToString("\n") { "第${it}行" }, 6)
        assertTrue(long.report)
        assertEquals(6, long.lines.size)
        assertEquals(6, long.text.split('\n').size)
    }

    @Test
    fun `judge candidates prefer configured then agent loop then chat fallbacks`() {
        val visible = listOf(
            "p/speech-2.8-hd", "p/MiniMax-M4", "p/group/auto", "p/embed-1", "p/MiniMax-M3",
            "p/extra1", "p/extra2", "p/extra3", "p/extra4", "p/extra5", "p/extra6", "p/extra7",
        )
        val agentLoop = listOf("p/MiniMax-M3.1-Flash", "p/MiniMax-M4")
        val picked = PatrolJudge.candidates(visible, agentLoop, listOf("p/group/auto", "missing"), { it })
        assertEquals("p/group/auto", picked[0])       // configured first
        assertEquals("p/MiniMax-M3.1-Flash", picked[1]) // then agent loop
        assertEquals("p/MiniMax-M4", picked[2])       // deduped
        assertFalse(picked.contains("p/speech-2.8-hd"))
        assertFalse(picked.contains("p/embed-1"))
        assertTrue(picked.size <= 8)
        assertTrue(picked.contains("p/MiniMax-M3"))
        // without any config/agent-loop entries it still finds chat candidates
        val fallbackOnly = PatrolJudge.candidates(visible, emptyList(), emptyList(), { it })
        assertEquals(listOf("p/MiniMax-M4", "p/group/auto", "p/MiniMax-M3", "p/extra1", "p/extra2", "p/extra3"), fallbackOnly)
    }

    @Test
    fun `rules load from editable file and fall back to built-in`() {
        val filesDir = tmp.newFolder("rules-files")
        val dir = File(filesDir, "minis-global/shared/proactive").apply { mkdirs() }
        val fallback = PatrolRules.load(filesDir, "/var/minis/shared/proactive/prompt.md")
        assertFalse(fallback.fromFile)
        assertEquals(PatrolRules.BUILTIN_FALLBACK, fallback.text)

        File(dir, "prompt.md").writeText("规则 A：只说一件事", Charsets.UTF_8)
        val first = PatrolRules.load(filesDir, "/var/minis/shared/proactive/prompt.md")
        assertTrue(first.fromFile)
        assertEquals("规则 A：只说一件事", first.text)

        // Editing the file changes the loaded text + sha without any rebuild.
        File(dir, "prompt.md").writeText("规则 B：改成另一套\n第二行", Charsets.UTF_8)
        val second = PatrolRules.load(filesDir, "/var/minis/shared/proactive/prompt.md")
        assertTrue(second.fromFile)
        assertEquals("规则 B：改成另一套\n第二行", second.text)
        assertTrue(first.sha != second.sha)
        assertEquals(second.text.length, second.chars)
    }

    @Test
    fun `patrol sources do not depend on minis-scheduled runners or headless chat`() {
        val files = listOf(
            "proactive/patrol/PatrolConfig.kt",
            "proactive/patrol/PatrolDigest.kt",
            "proactive/patrol/PatrolJudge.kt",
            "proactive/patrol/ProactivePatrolEngine.kt",
            "proactive/patrol/PatrolScheduler.kt",
            "proactive/patrol/PatrolAlarmReceiver.kt",
            "proactive/patrol/PatrolNotifier.kt",
            "proactive/patrol/PatrolRuntimeStore.kt",
        )
        val forbidden = listOf("ScheduledTaskManager", "ScheduledAgentRunner", "HeadlessChatRunner")
        for (f in files) {
            val code = ProductionSources.read(f).lineSequence()
                .filterNot { line ->
                    val t = line.trimStart()
                    t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")
                }
                .joinToString("\n")
            for (word in forbidden) {
                assertFalse("$f must not reference $word", code.contains(word))
            }
            assertFalse("$f must not call API-33 readNBytes", code.contains("readNBytes("))
            // ScheduledTaskStore is only read for task results, never invoked as a runner.
            if (code.contains("ScheduledTaskStore") && f != "proactive/patrol/PatrolDigest.kt") {
                throw AssertionError("$f references ScheduledTaskStore outside the read-only digest gatherer")
            }
        }
        val digestCode = ProductionSources.read("proactive/patrol/PatrolDigest.kt")
        assertTrue(digestCode.contains("ScheduledTaskStore"))
        assertTrue(digestCode.contains("ScheduledTaskStore(app).all()"))
        // Judge reuses the in-app single-turn cloud call, not a scheduled runner.
        assertTrue(ProductionSources.read("proactive/patrol/PatrolJudge.kt").contains("MorningDigestSummarizer.walk"))
    }
}
