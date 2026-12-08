package com.openminis.app.a11yflow

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.openminis.app.accessibility.MinisAccessibilityService
import com.openminis.app.offload.OffloadPermissionManager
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

    private fun arg(name: String, default: String): String =
        InstrumentationRegistry.getArguments().getString(name) ?: default

    private fun waitForService(): MinisAccessibilityService? {
        // 华为真机上 instrumentation 强杀后重新绑定无障碍服务可能接近 30 秒，
        // 30 秒上限会在服务刚连上时判超时（2026-12-08 实测）。留足 90 秒。
        repeat(900) {
            MinisAccessibilityService.getInstance()?.let { return it }
            Thread.sleep(100)
        }
        return MinisAccessibilityService.getInstance()
    }

    /**
     * `am instrument` 启动会强杀 target 进程，正式包的无障碍服务随之被标 Crashed；
     * 且重绑前已加载的 RPK 页面不会补挂 WebView 内容树。instrumentation 拥有 shell
     * 权限，这里固化交接文档里的“启动后重绑”步骤，避免手工 adb settings。
     */
    private fun rebindAndWait(): MinisAccessibilityService? {
        val ui = InstrumentationRegistry.getInstrumentation().uiAutomation
        fun shell(command: String) {
            val pfd = ui.executeShellCommand(command)
            runCatching { java.io.FileInputStream(pfd.fileDescriptor).use { it.readBytes() } }
            runCatching { pfd.close() }
        }
        Thread.sleep(2_000)
        shell("settings delete secure enabled_accessibility_services")
        Thread.sleep(500)
        shell(
            "settings put secure enabled_accessibility_services " +
                "com.openminis.app/com.openminis.app.accessibility.MinisAccessibilityService",
        )
        return waitForService()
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

    private fun orderRequest(
        capability: String,
        keyword: String,
        productTitle: String,
        maxAmount: String? = null,
    ) = NativeOffloadRequest(
        pid = android.os.Process.myPid(),
        argv = buildList {
            add("android-a11y-flow-cli")
            add("run")
            add("--contract")
            add(A11yFlowOffloadHandler.CONTRACT_ID)
            add("--capability")
            add(capability)
            add("--param")
            add("keyword=$keyword")
            add("--param")
            add("product_title=$productTitle")
            if (maxAmount != null) {
                add("--param")
                add("max_amount=$maxAmount")
            }
            add("--json")
        },
        env = emptyMap(),
        cwd = "/",
        sessionId = "b2-realdevice-order",
    )

    private fun persistResult(result: com.openminis.app.sandbox.NativeOffloadResult, name: String) {
        File(evidenceDir(), name).writeText(result.output, Charsets.UTF_8)
        runCatching {
            val runId = org.json.JSONObject(result.output)
                .optJSONObject("data")?.optString("run_id").orEmpty()
            if (runId.isNotBlank()) {
                val evidence = File(context.filesDir, "a11y_flow/evidence/$runId.json")
                if (evidence.isFile) {
                    evidence.copyTo(File(evidenceDir(), "evidence-$runId.json"), overwrite = true)
                }
            }
        }
    }

    @Test
    fun addToCartWritesEvidence() {
        assertNotNull(waitForService())
        OffloadPermissionManager.setLevel(
            A11yFlowOffloadHandler.TOOL_PERMISSION,
            OffloadPermissionManager.PermissionLevel.BYPASS,
        )
        val result = A11yFlowOffloadHandler(context).handle(
            orderRequest("add_to_cart", arg("keyword", "cocacola"), arg("product_title", "500g")),
        )
        persistResult(result, arg("out", "add-to-cart.json"))
        assertEquals(result.output, 0, result.exitCode)
    }

    /** 通用入口：am instrument -e capability checkout_to_confirm -e keyword cola -e product_title 500ml*3瓶 */
    @Test
    fun runCapabilityWritesEvidence() {
        assertNotNull(rebindAndWait())
        OffloadPermissionManager.setLevel(
            A11yFlowOffloadHandler.TOOL_PERMISSION,
            OffloadPermissionManager.PermissionLevel.BYPASS,
        )
        val capability = arg("capability", "add_to_cart")
        val probeFile = File(evidenceDir(), "probe-$capability.log")
        probeFile.writeText("")
        val probing = java.util.concurrent.atomic.AtomicBoolean(true)
        val probe = Thread {
            val driver = MinisA11yDriver(context)
            while (probing.get()) {
                val line = try {
                    val snapshot = driver.snapshot()
                    val texts = snapshot.nodes.map { it.text }.filter { it.isNotBlank() }
                    val actionNodes = snapshot.nodes
                        .filter { it.text == "提交订单" || it.text == "去结算" }
                        .joinToString(";") { "${it.text}@${it.bounds}" }
                    // 诊断窗口归属：店铺页可能是独立窗口，rootInActiveWindow 只拿到原生壳。
                    val windows = try {
                        MinisAccessibilityService.getInstance()?.windows?.map { w ->
                            "type=${w.type}:id=${w.id}:active=${w.isActive}:focused=${w.isFocused}:" +
                                "pkg=${runCatching { w.root?.packageName?.toString() }.getOrNull()}"
                        }?.joinToString("|").orEmpty()
                    } catch (t: Throwable) {
                        "winerr=${t.javaClass.simpleName}"
                    }
                    "nodes=${snapshot.nodes.size} pkg=${snapshot.packageName} win=${snapshot.window} " +
                        "qujiesuan=${texts.contains("去结算")} " +
                        "store=${texts.contains("搜索店内商品")} " +
                        "actions=[$actionNodes] windows=[$windows] " +
                        "tail=${texts.takeLast(6)}"
                } catch (t: Throwable) {
                    "error=${t.javaClass.simpleName}:${t.message}"
                }
                probeFile.appendText("${System.currentTimeMillis()} $line\n")
                Thread.sleep(500)
            }
        }
        probe.start()
        val result = try {
            A11yFlowOffloadHandler(context).handle(
                orderRequest(
                    capability,
                    arg("keyword", "cola"),
                    arg("product_title", "500ml*3瓶"),
                    if (capability == "checkout_to_confirm") {
                        arg("max_amount", "50")
                    } else {
                        null
                    },
                ),
            )
        } finally {
            probing.set(false)
            probe.join(2000)
        }
        persistResult(result, arg("out", "$capability.json"))
        assertEquals(result.output, 0, result.exitCode)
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
