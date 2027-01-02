package com.openminis.app.llm.mnn

import com.openminis.app.assistant.routing.AssistantRoute
import com.openminis.app.assistant.routing.RouteMatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [m-20270102-003] P0-1：不对称置信门 + 有序规则表（纯逻辑）。
 *
 * 覆盖：两档门边界（硬门拒 / 软门放 / 高置信）、失败后的去向（换招 vs 回退）、
 * 换招候选挑选、R3 复核判断、trace 文本（真机日志靠它区分档位与规则序号）。
 */
class FastPathControllerTest {

    private fun match(capability: String, score: Int, id: String = "route.$capability"): RouteMatch =
        RouteMatch(
            route = AssistantRoute(
                id = id, label = id, capability = capability, action = "run",
            ),
            score = score,
            matchedKeywords = emptyList(),
            matchedPatterns = emptyList(),
        )

    @Test
    fun `hard gate rejects below the low gate`() {
        assertEquals(FastPathController.Gate.HARD_REJECT, FastPathController.gateFor(0))
        assertEquals(FastPathController.Gate.HARD_REJECT, FastPathController.gateFor(49))
    }

    @Test
    fun `soft gate allows from 50 up to below the high gate`() {
        assertEquals(FastPathController.Gate.SOFT, FastPathController.gateFor(50))
        assertEquals(FastPathController.Gate.SOFT, FastPathController.gateFor(51))
        assertEquals(FastPathController.Gate.SOFT, FastPathController.gateFor(80))
        assertEquals(FastPathController.Gate.SOFT, FastPathController.gateFor(84))
    }

    @Test
    fun `high gate starts at 85`() {
        assertEquals(85, FastPathController.GATE_HIGH)
        assertEquals(50, FastPathController.GATE_LOW)
        assertEquals(FastPathController.Gate.HIGH, FastPathController.gateFor(85))
        assertEquals(FastPathController.Gate.HIGH, FastPathController.gateFor(140))
    }

    @Test
    fun `soft gate failure carries on with an alternate tool`() {
        assertEquals(
            FastPathController.FailureRoute.CARRY_ON_SWITCH,
            FastPathController.failureRoute(routeScore = 62, hasAlternate = true),
        )
    }

    @Test
    fun `soft gate failure without an alternate falls back to cloud`() {
        assertEquals(
            FastPathController.FailureRoute.FALLBACK_CLOUD,
            FastPathController.failureRoute(routeScore = 62, hasAlternate = false),
        )
    }

    @Test
    fun `high gate failure goes straight to cloud even when an alternate exists`() {
        assertEquals(
            FastPathController.FailureRoute.FALLBACK_CLOUD,
            FastPathController.failureRoute(routeScore = 90, hasAlternate = true),
        )
    }

    @Test
    fun `hard reject falls back to cloud`() {
        assertEquals(
            FastPathController.FailureRoute.FALLBACK_CLOUD,
            FastPathController.failureRoute(routeScore = 30, hasAlternate = true),
        )
    }

    @Test
    fun `findAlternate picks the next ranked route above the low gate that has a tool`() {
        val ranked = listOf(
            match("file_write", 50),
            match("shell_execute", 47),   // below the low gate: skipped
            match("file_edit", 62),       // usable alternate
            match("memory_write", 70),
        )
        val tools = setOf("file_edit", "memory_write")
        val alt = FastPathController.findAlternate(ranked, setOf("file_write")) { cap ->
            cap.takeIf { it in tools }
        }
        assertNotNull(alt)
        assertEquals("file_edit", alt!!.first.route.capability)
        assertEquals(62, alt.first.score)
    }

    @Test
    fun `findAlternate skips tried capabilities and missing tools`() {
        val ranked = listOf(
            match("file_write", 50),
            match("file_write", 60, id = "route.file_write.2"),
            match("media", 70),           // no tool definition
            match("file_edit", 55),
        )
        val alt = FastPathController.findAlternate(ranked, setOf("file_write")) { cap ->
            cap.takeIf { it == "file_edit" }
        }
        assertEquals("file_edit", alt!!.first.route.capability)
        assertNull(
            FastPathController.findAlternate(ranked, setOf("file_write", "file_edit")) { cap ->
                cap.takeIf { it == "file_edit" }
            },
        )
        assertNull(FastPathController.findAlternate(emptyList(), emptySet()) { "x" })
    }

    @Test
    fun `r3 defers only when a newer user message is queued`() {
        assertEquals(false, FastPathController.shouldDeferForNewerUserMessage(0))
        assertEquals(true, FastPathController.shouldDeferForNewerUserMessage(1))
        assertEquals(true, FastPathController.shouldDeferForNewerUserMessage(3))
    }

    @Test
    fun `route trace names the gate and both thresholds`() {
        val soft = FastPathController.routeTrace(51)
        assertTrue(soft, soft.contains("score=51"))
        assertTrue(soft, soft.contains("low=50"))
        assertTrue(soft, soft.contains("high=85"))
        assertTrue(soft, soft.contains("gate=soft"))
        assertTrue(soft, soft.contains("soft-allow"))

        val hard = FastPathController.routeTrace(20)
        assertTrue(hard, hard.contains("gate=hard-reject"))
        assertTrue(hard, hard.contains("hard-reject(cloud)"))

        val high = FastPathController.routeTrace(90)
        assertTrue(high, high.contains("gate=high"))
        assertTrue(high, high.contains("continue-local(high-confidence)"))
    }

    @Test
    fun `failure trace carries the fallback flag and reason`() {
        val carry = FastPathController.failureTrace(
            62, FastPathController.FailureRoute.CARRY_ON_SWITCH, "low-confidence:missing-required", true,
        )
        assertTrue(carry, carry.contains("score=62"))
        assertTrue(carry, carry.contains("hasAlternate=true"))
        assertTrue(carry, carry.contains("route=CARRY_ON_SWITCH"))
        assertTrue(carry, carry.contains("fallback=false"))

        val fallback = FastPathController.failureTrace(
            90, FastPathController.FailureRoute.FALLBACK_CLOUD, "low-confidence:not-json", false,
        )
        assertTrue(fallback, fallback.contains("gate=high"))
        assertTrue(fallback, fallback.contains("route=FALLBACK_CLOUD"))
        assertTrue(fallback, fallback.contains("fallback=true"))
        assertTrue(fallback, fallback.contains("reason=low-confidence:not-json"))
    }

    @Test
    fun `rule trace shows the rule number so the log tells which rule fired`() {
        val r1 = FastPathController.ruleTrace(FastPathController.Rule.R1_FAILURE_NEXT, "from=a -> switch to=b")
        assertTrue(r1, r1.startsWith("rule[R1 failure-next]:"))
        val r2 = FastPathController.ruleTrace(FastPathController.Rule.R2_BLIND_OR_STALL, "state=BLIND")
        assertTrue(r2, r2.startsWith("rule[R2 blind-or-stall]:"))
        val r3 = FastPathController.ruleTrace(FastPathController.Rule.R3_RECHECK_LATEST, "1 newer")
        assertTrue(r3, r3.startsWith("rule[R3 recheck-latest]:"))
        val r4 = FastPathController.ruleTrace(FastPathController.Rule.R4_DONE_GATE, "bare done")
        assertTrue(r4, r4.startsWith("rule[R4 done-gate]:"))
        assertEquals("R1:failure-next", FastPathController.ruleHit(FastPathController.Rule.R1_FAILURE_NEXT))
        assertEquals("R3:recheck-latest", FastPathController.ruleHit(FastPathController.Rule.R3_RECHECK_LATEST))
    }
}
