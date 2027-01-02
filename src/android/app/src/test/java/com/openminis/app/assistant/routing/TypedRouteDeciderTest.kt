package com.openminis.app.assistant.routing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [m-20270102-004] P1-1：有类型的两级路由（目的 → 动作）+ threshold_choice。
 *
 * 覆盖：目的组由注册表 readOnly 元数据推导；两级归一化（P(目的) × P(动作|目的)
 * = 叶子概率）；缺失分支 fail closed；最高叶子概率 < 阈值 → 固定 fallback 云端；
 * 阈值 0.50 的手机场景校准（默认路由 + 本仓语料）；trace 文本；MIN_SCORE /
 * MAX_AGENT_TURNS 未被本批改动。
 */
class TypedRouteDeciderTest {

    private fun match(id: String, capability: String, action: String, score: Int) = RouteMatch(
        route = AssistantRoute(id = id, label = id, capability = capability, action = action),
        score = score,
        matchedKeywords = emptyList(),
        matchedPatterns = emptyList(),
    )

    @Test
    fun `read-only capability maps to gather and write maps to work`() {
        val gather = TypedRouteDecider.decide(listOf(match("r.weather", "weather", "current", 50)))
        assertEquals(TypedRouteDecider.Purpose.GATHER, gather.purpose)
        assertFalse(gather.fallback)
        assertEquals(1.0, gather.top!!.leafProbability, 1e-9)
        assertEquals(1.0, gather.top!!.actionProbability, 1e-9)

        val work = TypedRouteDecider.decide(listOf(match("r.volume", "volume", "set", 50)))
        assertEquals(TypedRouteDecider.Purpose.WORK, work.purpose)
        assertFalse(work.fallback)
    }

    @Test
    fun `two level probabilities normalize purpose first then action within the group`() {
        // 明天下午3点安排会议，顺便提醒我带电脑 的三条候选（实测 2027-01-02）：
        // calendar/create 70 (WORK) + reminder/schedule 51 (WORK) 同组，calendar/list 58 (GATHER)。
        val ranked = listOf(
            match("calendar.create", "calendar", "create", 70),
            match("calendar.list", "calendar", "list", 58),
            match("reminder.schedule", "reminder", "schedule", 51),
        )
        val d = TypedRouteDecider.decide(ranked)
        val total = 70.0 + 58.0 + 51.0
        assertEquals(TypedRouteDecider.Purpose.WORK, d.purpose)
        // 组概率 = 组原始分 / 全部：组内 create 70 + schedule 51 = 121
        assertEquals(121.0 / total, d.purposeProbability, 1e-9)
        assertEquals(121.0 / total, d.purposeScores[TypedRouteDecider.Purpose.WORK]!!, 1e-9)
        assertEquals(58.0 / total, d.purposeScores[TypedRouteDecider.Purpose.GATHER]!!, 1e-9)
        assertEquals(0.0, d.purposeScores[TypedRouteDecider.Purpose.ANSWER]!!, 1e-9)
        assertEquals(0.0, d.purposeScores[TypedRouteDecider.Purpose.WAIT]!!, 1e-9)
        // 组内动作概率 = 70 / 121；叶子 = 组概率 × 组内概率 = 70 / 179
        assertEquals(70.0 / 121.0, d.top!!.actionProbability, 1e-9)
        assertEquals(70.0 / total, d.top!!.leafProbability, 1e-9)
        // 组内只剩 WORK 的两条动作，GATHER 的 calendar/list 不在动作候选里
        assertEquals(listOf("calendar.create", "reminder.schedule"), d.actions.map { it.routeId })
        // 70/179 = 0.391 < 0.50 → 固定 fallback 云端
        assertTrue(d.fallback)
        assertEquals("low-probability", d.fallbackReason)
    }

    @Test
    fun `cross purpose split normalizes each purpose group`() {
        val d = TypedRouteDecider.decide(
            listOf(
                match("volume.set", "volume", "set", 81), // WORK
                match("news.search", "news_search", "search", 62), // GATHER
            ),
        )
        assertEquals(TypedRouteDecider.Purpose.WORK, d.purpose)
        assertEquals(81.0 / 143.0, d.purposeProbability, 1e-9)
        assertEquals(62.0 / 143.0, d.purposeScores[TypedRouteDecider.Purpose.GATHER]!!, 1e-9)
        assertEquals(1.0, d.top!!.actionProbability, 1e-9)
        assertEquals(81.0 / 143.0, d.top!!.leafProbability, 1e-9)
        assertFalse(d.fallback) // 0.566 >= 0.50
    }

    @Test
    fun `exactly half is still accepted through the deterministic router tie break`() {
        val d = TypedRouteDecider.decide(
            listOf(
                match("calendar.update", "calendar", "update", 52),
                match("file.edit", "file_edit", "edit", 50),
            ),
        )
        assertEquals(52.0 / 102.0, d.top!!.leafProbability, 1e-9)
        assertFalse(d.fallback)
    }

    @Test
    fun `threshold choice falls back to cloud when the top holds under half the weight`() {
        // 实测：帮我查天气和新闻，再放首歌 → media/play 51 + news_search 50 + weather 50
        val d = TypedRouteDecider.decide(
            listOf(
                match("media.play", "media", "play", 51),
                match("news.search", "news_search", "search", 50),
                match("weather.current", "weather", "current", 50),
            ),
        )
        assertEquals(51.0 / 151.0, d.top!!.leafProbability, 1e-9)
        assertTrue(d.fallback)
        assertEquals("low-probability", d.fallbackReason)
    }

    @Test
    fun `missing branch fails closed without guessing`() {
        // capability 不在注册表 → 没有本地分支
        val unknown = TypedRouteDecider.decide(listOf(match("x.unknown", "not_a_capability", "run", 99)))
        assertTrue(unknown.fallback)
        assertEquals("missing-branch", unknown.fallbackReason)
        assertNull(unknown.top)
        assertNull(unknown.purpose)

        // action 不存在 → 同样 fail closed
        val badAction = TypedRouteDecider.decide(listOf(match("x.bad", "weather", "bogus", 60)))
        assertTrue(badAction.fallback)
        assertEquals("missing-branch", badAction.fallbackReason)

        // 没有候选 → no-match
        val empty = TypedRouteDecider.decide(emptyList())
        assertTrue(empty.fallback)
        assertEquals("no-match", empty.fallbackReason)
    }

    @Test
    fun `threshold constant is calibrated at 050 for the phone scenario`() {
        assertEquals(0.50, TypedRouteDecider.LEAF_THRESHOLD, 0.0)
        // 本仓 121 条本地语料里实测最低叶子概率 0.5043（remind me every day to
        // drink water：58 vs 57）—— 阈值必须不高于它，否则既有语料会回退云端。
        assertTrue(TypedRouteDecider.LEAF_THRESHOLD <= 0.5043)
    }

    @Test
    fun `explicit tool commands stay local through the typed router`() {
        val router = AssistantRouter()
        val routes = DefaultAssistantRoutes.all
        val localSentences = listOf(
            "读一下 /tmp/a.txt",
            "把音量调到 30",
            "打开微信",
            "今天天气怎么样",
            "明天下午3点安排会议",
            "修改 /tmp/a.txt 里的 a 改成 b",
            "把 hello 写入 /tmp/a.txt",
            "运行 ls -la",
            "打开设置",
            "播放音乐",
            "明天早上7点设个闹钟",
            "记住我喜欢喝咖啡",
            "今天有什么科技新闻",
            "附近有超市吗",
            "取消闹钟",
        )
        for (s in localSentences) {
            val d = router.route(s, routes)
            assertTrue("expected local: $s -> $d", d is RouteDecision.Local)
            val typed = (d as RouteDecision.Local).typed
            assertNotNull("typed decision missing: $s", typed)
            assertFalse("typed must not fall back for: $s (${typed!!.traceLine()})", typed.fallback)
        }
    }

    @Test
    fun `complex multi-intent requests fall back to cloud and are not executed locally`() {
        val router = AssistantRouter()
        val routes = DefaultAssistantRoutes.all
        val complex = listOf(
            "明天下午3点安排会议，顺便提醒我带电脑",
            "帮我打开设置，然后播放音乐，再读一下 /tmp/a.txt",
            "帮我查天气和新闻，再放首歌",
            "把今天的会议安排发到远程电脑上并提醒我",
        )
        for (s in complex) {
            val d = router.route(s, routes)
            assertTrue("expected cloud: $s -> $d", d is RouteDecision.Cloud)
            d as RouteDecision.Cloud
            assertEquals("typed-low-probability", d.reason)
            assertNotNull(d.typed)
            assertTrue(d.typed!!.fallback)
            assertEquals("low-probability", d.typed!!.fallbackReason)
            assertTrue(d.typed!!.top!!.leafProbability < TypedRouteDecider.LEAF_THRESHOLD)
        }
    }

    @Test
    fun `trace line exposes decision type purpose probabilities threshold and reason`() {
        val local = TypedRouteDecider.decide(listOf(match("file.read", "file_read", "read", 51)))
        val localLine = local.traceLine()
        assertTrue(localLine, localLine.startsWith("typed: decision=local"))
        assertTrue(localLine, localLine.contains("purpose=gather"))
        assertTrue(localLine, localLine.contains("p=1.00"))
        assertTrue(localLine, localLine.contains("action=file_read/read"))
        assertTrue(localLine, localLine.contains("pAction=1.00"))
        assertTrue(localLine, localLine.contains("leaf=1.00"))
        assertTrue(localLine, localLine.contains("threshold=0.50"))
        assertTrue(localLine, localLine.contains("fallback=false"))
        assertTrue(localLine, localLine.contains("reason=ok"))

        val cloud = TypedRouteDecider.decide(
            listOf(
                match("media.play", "media", "play", 51),
                match("news.search", "news_search", "search", 50),
                match("weather.current", "weather", "current", 50),
            ),
        ).traceLine()
        assertTrue(cloud, cloud.startsWith("typed: decision=cloud"))
        assertTrue(cloud, cloud.contains("fallback=true"))
        assertTrue(cloud, cloud.contains("reason=low-probability"))
        assertTrue(cloud, cloud.contains("leaf=0.34"))
    }

    @Test
    fun `json summary carries typed fields for diagnostics`() {
        val json = TypedRouteDecider.decide(listOf(match("file.read", "file_read", "read", 51))).toJson()
        assertEquals("local", json.getString("decision"))
        assertEquals("gather", json.getString("purpose"))
        assertEquals("file_read/read", json.getString("action"))
        assertEquals(1.0, json.getDouble("leafP"), 1e-9)
        assertEquals(0.50, json.getDouble("threshold"), 0.0)
        assertFalse(json.getBoolean("fallback"))
        assertEquals("ok", json.getString("reason"))

        val fb = TypedRouteDecider.decide(emptyList()).toJson()
        assertEquals("cloud", fb.getString("decision"))
        assertTrue(fb.getBoolean("fallback"))
        assertEquals("no-match", fb.getString("reason"))
    }

    @Test
    fun `min score and max agent turns are untouched by P1-1`() {
        assertEquals(50, AssistantRouteMatcher.MIN_SCORE)
        assertEquals(500, com.openminis.app.agent.AgentLoopLimits.MAX_AGENT_TURNS)
    }
}
