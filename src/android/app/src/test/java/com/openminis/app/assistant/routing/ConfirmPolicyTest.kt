package com.openminis.app.assistant.routing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-low-risk-direct] 确认卡的口径：**确定性、可撤销、低风险的操作直接执行**。
 *
 * 2026-11-28 真机：「亮度调到 40%」弹确认卡。用户刚亲口说的、随手能改回去，
 * 卡比操作本身还费事。同时确认卡只该留给改不回来的动作（删除/覆盖/拨号/
 * 跑命令），这条边界不能被这次改动放宽。
 */
class ConfirmPolicyTest {

    private val router = AssistantRouter()

    private fun local(text: String): RouteDecision.Local =
        router.route(text, DefaultAssistantRoutes.all) as? RouteDecision.Local
            ?: error("expected a local route for: $text")

    @Test
    fun `reversible settings changes run without a confirmation card`() {
        listOf("亮度调到 40%", "亮度调到 50%", "打开勿扰模式", "关闭自动旋转").forEach { text ->
            val decision = local(text)
            assertEquals(text, "settings", decision.capability)
            assertFalse("must not ask: $text", decision.needsConfirmation)
        }
    }

    @Test
    fun `brightness extremes are deterministic instead of falling back to the cloud`() {
        val high = local("请把屏幕亮度调到最高")
        assertEquals("settings", high.capability)
        assertEquals("brightness", high.args.optString("target"))
        assertEquals("100", high.args.optString("value"))
        assertFalse(high.needsConfirmation)
        assertFalse(high.needsModelExtraction)

        val low = local("亮度调到最低")
        assertEquals("10", low.args.optString("value"))
    }

    @Test
    fun `irreversible actions still ask`() {
        // 删除日程 / 删笔记 / 取消提醒 / 跑命令 / 拨号 —— 改不回来。
        listOf("删除日程 项目评审", "删除笔记 购物清单", "取消提醒 会议", "运行 ls -la")
            .forEach { text ->
                val decision = router.route(text, DefaultAssistantRoutes.all)
                assertTrue(
                    "expected local: $text (got $decision)",
                    decision is RouteDecision.Local,
                )
                assertTrue(
                    "must ask: $text",
                    (decision as RouteDecision.Local).needsConfirmation,
                )
            }
    }

    @Test
    fun `registry marks settings as reversible and deletions as not`() {
        assertTrue(LocalCapabilityRegistry.action("settings", "set")!!.reversible)
        assertFalse(LocalCapabilityRegistry.action("calendar", "delete")!!.reversible)
        assertFalse(LocalCapabilityRegistry.action("note", "delete")!!.reversible)
        assertFalse(LocalCapabilityRegistry.action("shell_execute", "run")!!.reversible)
        assertFalse(LocalCapabilityRegistry.action("contacts", "dial")!!.reversible)
    }
}
