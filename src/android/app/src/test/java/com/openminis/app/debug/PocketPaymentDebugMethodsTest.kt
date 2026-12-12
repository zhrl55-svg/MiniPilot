package com.openminis.app.debug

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

/** 调试 RPC：Web 无障碍运行时开关的默认值与持久化。（写开关已删除，见 PocketPaymentDebugMethods 注释。） */
@RunWith(RobolectricTestRunner::class)
class PocketPaymentDebugMethodsTest {

    private val context get() = RuntimeEnvironment.getApplication()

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
