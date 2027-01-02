package com.openminis.app.sandbox.offload

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [m-20270101-003] 任务 A：a11y 计划记录的纯函数部分。
 *
 * 只测不碰 Android 的部分（编解码、id、精确匹配、合并与上限、损坏容忍）。
 * 涉及真机（无障碍服务、前台包名）的重放与快路径触发，走 PC 侧验收。
 */
class A11yPlanStoreTest {

    private fun stepsJson(): JSONArray = JSONArray(
        """[{"op":"waitText","text":"早安"},{"op":"tapText","text":"签到"},{"op":"assertText","text":"已签到"}]""",
    )

    private fun plan(goal: String = "微信早安", pkg: String = "com.tencent.mm"): A11yPlan {
        val now = 1_700_000_000_000L
        return A11yPlan(
            id = A11yPlan.idFor(goal, pkg),
            goal = goal,
            appPackage = pkg,
            steps = stepsJson(),
            fingerprint = "abc123",
            successCount = 1,
            totalMs = 1234L,
            createdAt = now,
            lastUsedAt = now,
        )
    }

    @Test
    fun `toJson fromJson round trip keeps steps and fingerprint`() {
        val p = plan()
        val decoded = A11yPlan.fromJson(p.toJson())
        assertEquals(p.id, decoded?.id)
        assertEquals(p.goal, decoded?.goal)
        assertEquals(p.appPackage, decoded?.appPackage)
        assertEquals(3, decoded?.steps?.length())
        assertEquals("tapText", decoded?.steps?.optJSONObject(1)?.optString("op"))
        assertEquals("abc123", decoded?.fingerprint)
        assertEquals(1, decoded?.successCount)
        assertEquals(1234L, decoded?.totalMs)
    }

    @Test
    fun `id is stable for the same goal and package`() {
        assertEquals(
            A11yPlan.idFor("微信早安", "com.tencent.mm"),
            A11yPlan.idFor("微信早安", "com.tencent.mm"),
        )
        assertNotEquals(
            A11yPlan.idFor("微信早安", "com.tencent.mm"),
            A11yPlan.idFor("微信早安", "com.tencent.xin"),
        )
        assertNotEquals(
            A11yPlan.idFor("微信早安", "com.tencent.mm"),
            A11yPlan.idFor("微信晚安", "com.tencent.mm"),
        )
    }

    @Test
    fun `fromJson rejects a mismatched id`() {
        val json = plan().toJson().put("id", "0000000000000000")
        assertNull(A11yPlan.fromJson(json))
    }

    @Test
    fun `fromJson rejects missing goal package or steps`() {
        val base = plan().toJson()
        val noGoal = JSONObject(base.toString()).also { it.remove("goal") }
        assertNull(A11yPlan.fromJson(noGoal))
        val noPackage = JSONObject(base.toString()).also { it.remove("package") }
        assertNull(A11yPlan.fromJson(noPackage))
        val noSteps = JSONObject(base.toString()).also { it.remove("steps") }
        assertNull(A11yPlan.fromJson(noSteps))
        assertNull(A11yPlan.fromJson(JSONObject(base.toString()).put("goal", "  ")))
    }

    @Test
    fun `decodeRoot accepts a valid file and skips one bad record`() {
        val good = plan()
        val bad = JSONObject().put("id", "x").put("goal", "坏的").put("package", "com.x")
        val text = JSONObject().put("version", 1).put(
            "plans",
            JSONArray().put(good.toJson()).put(bad),
        ).toString()
        val decoded = A11yPlanStore.decodeRoot(text)
        assertEquals(1, decoded?.size)
        assertEquals(good.id, decoded?.firstOrNull()?.id)
    }

    @Test
    fun `decodeRoot tolerates blank corrupt and wrong-version files`() {
        assertEquals(emptyList<A11yPlan>(), A11yPlanStore.decodeRoot(""))
        assertEquals(emptyList<A11yPlan>(), A11yPlanStore.decodeRoot("   \n "))
        assertNull(A11yPlanStore.decodeRoot("not json at all"))
        assertNull(A11yPlanStore.decodeRoot("""{"version": 99, "plans": []}"""))
        assertNull(A11yPlanStore.decodeRoot("""{"version": 1}"""))
    }

    @Test
    fun `encodeRoot decodeRoot round trip`() {
        val plans = listOf(plan(), plan("小浣熊签到", "com.example.app"))
        val decoded = A11yPlanStore.decodeRoot(A11yPlanStore.encodeRoot(plans))
        assertEquals(2, decoded?.size)
        assertEquals(plans.map { it.id }.toSet(), decoded?.map { it.id }?.toSet())
    }

    @Test
    fun `find needs exact goal and package`() {
        val plans = listOf(plan())
        assertEquals("com.tencent.mm", A11yPlanStore.find(plans, "微信早安", "com.tencent.mm")?.appPackage)
        assertNull(A11yPlanStore.find(plans, "微信早安", "com.tencent.xin"))
        assertNull(A11yPlanStore.find(plans, "微信晚安", "com.tencent.mm"))
        assertNull(A11yPlanStore.find(plans, "", "com.tencent.mm"))
        assertNull(A11yPlanStore.find(plans, "微信早安", ""))
    }

    @Test
    fun `find trims surrounding whitespace before matching`() {
        val plans = listOf(plan())
        assertEquals(
            "com.tencent.mm",
            A11yPlanStore.find(plans, "  微信早安  ", "  com.tencent.mm  ")?.appPackage,
        )
    }

    @Test
    fun `findByGoal matches any package`() {
        val plans = listOf(plan(), plan("小浣熊签到", "com.example.app"))
        assertEquals("com.tencent.mm", A11yPlanStore.findByGoal(plans, "微信早安")?.appPackage)
        assertEquals("com.example.app", A11yPlanStore.findByGoal(plans, "小浣熊签到")?.appPackage)
        assertNull(A11yPlanStore.findByGoal(plans, "没有这个目标"))
        assertNull(A11yPlanStore.findByGoal(plans, "  "))
    }

    @Test
    fun `upsert updates the same id and appends a new one`() {
        val p = plan()
        val updated = p.copy(successCount = 2, lastUsedAt = p.lastUsedAt + 1000)
        val merged = A11yPlanStore.upsert(listOf(p), updated)
        assertEquals(1, merged.size)
        assertEquals(2, merged.first().successCount)
        val other = plan("小浣熊签到", "com.example.app")
        val grown = A11yPlanStore.upsert(merged, other)
        assertEquals(2, grown.size)
        assertTrue(grown.first().lastUsedAt >= grown.last().lastUsedAt)
    }

    @Test
    fun `upsert caps the store at fifty plans newest first`() {
        val many = (0 until 60).map { i ->
            plan("目标$i", "com.example.app").copy(lastUsedAt = 1_700_000_000_000L + i)
        }
        var store: List<A11yPlan> = emptyList()
        many.forEach { store = A11yPlanStore.upsert(store, it) }
        assertEquals(50, store.size)
        assertEquals("目标59", store.first().goal)
        assertTrue(store.none { it.goal == "目标0" })
    }
}
