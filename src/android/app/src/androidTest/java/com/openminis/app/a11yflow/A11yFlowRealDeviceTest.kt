package com.openminis.app.a11yflow

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.openminis.app.accessibility.MinisAccessibilityService
import com.openminis.app.sandbox.NativeOffloadRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * B2 真机证据入口：在 app 进程内直接调用 offload handler。
 * 运行前需通过 run-as 写入 files/a11y_flow/address_hint.txt。
 */
@RunWith(AndroidJUnit4::class)
class A11yFlowRealDeviceTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun waitForService(): MinisAccessibilityService? {
        repeat(50) {
            MinisAccessibilityService.getInstance()?.let { return it }
            Thread.sleep(100)
        }
        return MinisAccessibilityService.getInstance()
    }

    private fun request() = NativeOffloadRequest(
        pid = android.os.Process.myPid(),
        argv = listOf(
            "android-a11y-flow-cli",
            "run",
            "--contract", A11yFlowOffloadHandler.CONTRACT_ID,
            "--capability", A11yFlowOffloadHandler.CAPABILITY,
            "--json",
        ),
        env = emptyMap(),
        cwd = "/",
        sessionId = "b2-realdevice",
    )

    private fun evidenceDir(): File =
        File(context.getExternalFilesDir(null), "a11y-flow").apply { mkdirs() }

    @Test
    fun permissionDeniedBeforeGrant() {
        assertNotNull(waitForService())
        val result = A11yFlowOffloadHandler(context).handle(request())
        File(evidenceDir(), "permission-denied.json").writeText(result.output, Charsets.UTF_8)
        assertEquals(77, result.exitCode)
        assertTrue(result.output.contains("\"code\":\"E_FLOW_PERMISSION_DENIED\""))
    }

    @Test
    fun runFlowThreeTimes() {
        assertNotNull(waitForService())
        val address = A11yFlowDebugRpc.readAddress(context).getOrElse {
            assumeTrue("address file missing; skipping success run", false)
            return
        }
        assumeTrue("address file missing; skipping success run", address.isNotBlank())

        val handler = A11yFlowOffloadHandler(context)
        repeat(3) { index ->
            val result = handler.handle(request())
            File(evidenceDir(), "run-${index + 1}.json").writeText(result.output, Charsets.UTF_8)
            assertEquals("run ${index + 1} exit=${result.exitCode}: ${result.output}", 0, result.exitCode)
        }
    }
}
