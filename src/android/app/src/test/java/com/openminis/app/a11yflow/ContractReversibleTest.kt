package com.openminis.app.a11yflow

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 可逆性必须从契约读，不能在设备侧写死。
 *
 * 反例是刚刚修掉的那个：账本里 reversible 恒为 false 时，撤销机制对唯一一个
 * 已交付的写能力永久返回 E_UNDO_NOT_REVERSIBLE —— 而契约里到底声明了什么，
 * 没有任何人能看出来。
 */
class ContractReversibleTest {

    private fun root(text: String) = Json.parseToJsonElement(text).jsonObject

    @Test
    fun `declared true is honoured`() {
        val doc = root(
            """{"capabilities":[{"name":"add_to_cart","action_type":"fill","reversible":true}]}""",
        )
        assertTrue(contractCapabilityReversible(doc, "add_to_cart"))
    }

    @Test
    fun `declared false stays false`() {
        val doc = root(
            """{"capabilities":[{"name":"add_to_cart","action_type":"fill","reversible":false}]}""",
        )
        assertFalse(contractCapabilityReversible(doc, "add_to_cart"))
    }

    @Test
    fun `missing declaration fails closed`() {
        val doc = root("""{"capabilities":[{"name":"add_to_cart","action_type":"fill"}]}""")
        assertFalse(contractCapabilityReversible(doc, "add_to_cart"))
    }

    @Test
    fun `non boolean fails closed`() {
        val doc = root(
            """{"capabilities":[{"name":"add_to_cart","action_type":"fill","reversible":"yes"}]}""",
        )
        assertFalse(contractCapabilityReversible(doc, "add_to_cart"))
    }

    @Test
    fun `unknown capability fails closed`() {
        val doc = root(
            """{"capabilities":[{"name":"add_to_cart","action_type":"fill","reversible":true}]}""",
        )
        assertFalse(contractCapabilityReversible(doc, "checkout_to_confirm"))
    }
}
