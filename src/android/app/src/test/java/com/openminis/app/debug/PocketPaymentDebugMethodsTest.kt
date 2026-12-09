package com.openminis.app.debug

import com.openminis.app.a11yflow.WriteSwitch
import com.openminis.app.a11yflow.WriteSwitchStore
import com.openminis.app.accessibility.A11yWebAccessibilityStore
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** A 阶段调试 RPC：写开关默认关、逐项放行；卡片读数。 */
@RunWith(RobolectricTestRunner::class)
class PocketPaymentDebugMethodsTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun `write switch starts disabled and accepts a per-capability whitelist`() {
        WriteSwitchStore.file(context).delete()

        val initial = PocketPaymentDebugMethods.writeSwitchForTest(context)
        assertFalse(initial.enabled)
        assertEquals(0, initial.allow.size)

        val enabled = PocketPaymentDebugMethods.writeSwitchForTest(
            context,
            JSONObject()
                .put("enabled", true)
                .put("allow", JSONArray().put("add_to_cart")),
        )
        assertTrue(enabled.enabled)
        assertEquals(setOf("add_to_cart"), enabled.allow)
        assertTrue("白名单内放行", enabled.allows("fill", "add_to_cart"))
        assertFalse("白名单外仍拒绝", enabled.allows("fill", "checkout_to_confirm"))
        assertTrue("只读不受开关约束", enabled.allows("read", "browse_offers"))
        assertTrue("文件被真实写入", WriteSwitchStore.file(context).isFile)
    }

    @Test
    fun `invalid switch files fail closed`() {
        val file = WriteSwitchStore.file(context)
        file.parentFile?.mkdirs()
        file.writeText("""{"enabled":"yes","allow":["add_to_cart"]}""", Charsets.UTF_8)
        assertEquals(WriteSwitch.DENY_ALL, WriteSwitchStore.load(context))
        file.writeText("not json", Charsets.UTF_8)
        assertEquals(WriteSwitch.DENY_ALL, WriteSwitchStore.load(context))
    }

    @Test
    fun `web accessibility defaults on and persists a rollback`() {
        A11yWebAccessibilityStore.file(context).delete()

        assertTrue("默认开启", PocketPaymentDebugMethods.webAccessibilityForTest(context).enabled)
        assertFalse(
            "关闭后持久化",
            PocketPaymentDebugMethods.webAccessibilityForTest(
                context,
                JSONObject().put("enabled", false),
            ).enabled,
        )
        assertTrue(A11yWebAccessibilityStore.file(context).isFile)
        assertFalse(A11yWebAccessibilityStore.load(context).enabled)
    }

    @Test
    fun `invalid web accessibility file keeps the default on`() {
        val file = A11yWebAccessibilityStore.file(context)
        file.parentFile?.mkdirs()
        file.writeText("""{"enabled":"no"}""", Charsets.UTF_8)
        assertTrue(A11yWebAccessibilityStore.load(context).enabled)
        file.writeText("not json", Charsets.UTF_8)
        assertTrue(A11yWebAccessibilityStore.load(context).enabled)
    }
}
