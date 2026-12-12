package com.openminis.app.pocketagent

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * 授权粒度：确认的判据是"这一步会不会花掉钱"，不是"这一步是不是写"。
 *
 * 用户说"帮我加一瓶可乐"，那已经是授权。再弹一次卡不叫谨慎，叫把他的话当成
 * 不可信输入。真正该拦的是提交订单和付款。
 *
 * 策略放在执行面（`confirmation`）而不是契约，因为它属于部署决定：放宽一次
 * "加购免问"不该要求重跑回放证据。缺省一律 `always` —— 放宽不能靠猜。
 */
@RunWith(RobolectricTestRunner::class)
class PocketCapabilityConfirmationTest {

    private fun surface(vararg entries: String): String =
        """{"entries":[${entries.joinToString(",")}]}"""

    private fun entry(capability: String, confirmation: String?): String {
        val field = if (confirmation == null) "" else """"confirmation":"$confirmation","""
        return """{"contract_id":"cn.meituan.waimai.quickapp","capability":"$capability",$field
            "action_type":"fill"}"""
    }

    @Test
    fun `none is honoured`() {
        val text = surface(entry("add_to_cart", "none"))
        assertEquals(
            pocketagent.core.contract.CONFIRMATION_NONE,
            PocketAgentRuntime.confirmationFrom(text, "cn.meituan.waimai.quickapp", "add_to_cart"),
        )
    }

    @Test
    fun `entry without the field falls back to always`() {
        val text = surface(entry("add_to_cart", null))
        assertEquals(
            pocketagent.core.contract.CONFIRMATION_ALWAYS,
            PocketAgentRuntime.confirmationFrom(text, "cn.meituan.waimai.quickapp", "add_to_cart"),
        )
    }

    @Test
    fun `other capabilities stay confirmed`() {
        val text = surface(entry("add_to_cart", "none"), entry("primitive:add", "always"))
        assertEquals(
            pocketagent.core.contract.CONFIRMATION_ALWAYS,
            PocketAgentRuntime.confirmationFrom(
                text, "cn.meituan.waimai.quickapp", "primitive:add",
            ),
        )
    }

    @Test
    fun `unknown or broken surface falls back to always`() {
        assertEquals(
            pocketagent.core.contract.CONFIRMATION_ALWAYS,
            PocketAgentRuntime.confirmationFrom(null, "cn.meituan.waimai.quickapp", "add_to_cart"),
        )
        assertEquals(
            pocketagent.core.contract.CONFIRMATION_ALWAYS,
            PocketAgentRuntime.confirmationFrom("not json", "cn.meituan", "add_to_cart"),
        )
        assertEquals(
            pocketagent.core.contract.CONFIRMATION_ALWAYS,
            PocketAgentRuntime.confirmationFrom(
                surface(entry("add_to_cart", "none")), "cn.jd", "add_to_cart",
            ),
        )
    }

    @Test
    fun `shipped surface frees add_to_cart and checkout from confirmation`() {
        // 真机行为取决于打进 APK 的这份资产，而它由 Gradle 从 pocket-agent/contracts
        // 原样复制。单元测试的 assets 里没有它，所以读源文件 —— 源文件没同步，
        // 这里就红，而不是等到用户看见一张不该出现的授权卡。
        val dir = System.getProperty("pocket.contracts.dir")
            ?: error("pocket.contracts.dir must be set by the Gradle test task")
        val text = java.io.File(dir, ".execution-surface.json").readText(Charsets.UTF_8)

        assertEquals(
            pocketagent.core.contract.CONFIRMATION_NONE,
            PocketAgentRuntime.confirmationFrom(text, "cn.meituan.waimai.quickapp", "add_to_cart"),
        )
        assertEquals(
            pocketagent.core.contract.CONFIRMATION_NONE,
            PocketAgentRuntime.confirmationFrom(
                text, "cn.meituan.waimai.quickapp", "checkout_to_confirm",
            ),
        )
        // 流程内部的写原语仍然逐次确认：它们不是用户会直接要求的东西。
        assertEquals(
            pocketagent.core.contract.CONFIRMATION_ALWAYS,
            PocketAgentRuntime.confirmationFrom(
                text, "cn.meituan.waimai.quickapp", "primitive:add",
            ),
        )
    }

    @Test
    fun `switch off denies even a no-confirmation capability`() {
        // 总闸是硬闸。否则"我现在不许它写"这个意思没法表达：用户出门了，
        // 想让这台手机安静一会儿，只能卸载。
        assertEquals(
            PocketAgentRuntime.GrantKind.DENY_BY_SWITCH,
            PocketAgentRuntime.grantKind(
                pocketagent.core.contract.CONFIRMATION_NONE, switchEnabled = false,
                alreadyAllowed = false,
            ),
        )
        assertEquals(
            PocketAgentRuntime.GrantKind.DENY_BY_SWITCH,
            PocketAgentRuntime.grantKind(
                pocketagent.core.contract.CONFIRMATION_ALWAYS, switchEnabled = false,
                alreadyAllowed = true,
            ),
        )
    }

    @Test
    fun `no-confirmation capability skips the card but still records the request`() {
        assertEquals(
            PocketAgentRuntime.GrantKind.BY_REQUEST,
            PocketAgentRuntime.grantKind(
                pocketagent.core.contract.CONFIRMATION_NONE, switchEnabled = true,
                alreadyAllowed = false,
            ),
        )
    }

    @Test
    fun `money-touching capabilities still ask`() {
        assertEquals(
            PocketAgentRuntime.GrantKind.ASK,
            PocketAgentRuntime.grantKind(
                pocketagent.core.contract.CONFIRMATION_ALWAYS, switchEnabled = true,
                alreadyAllowed = false,
            ),
        )
        assertEquals(
            PocketAgentRuntime.GrantKind.ASK,
            PocketAgentRuntime.grantKind(
                pocketagent.core.contract.CONFIRMATION_BEFORE_COMMIT, switchEnabled = true,
                alreadyAllowed = false,
            ),
        )
    }

    @Test
    fun `pre-allowed capability skips the card`() {
        assertEquals(
            PocketAgentRuntime.GrantKind.BY_SWITCH,
            PocketAgentRuntime.grantKind(
                pocketagent.core.contract.CONFIRMATION_ALWAYS, switchEnabled = true,
                alreadyAllowed = true,
            ),
        )
    }
}
