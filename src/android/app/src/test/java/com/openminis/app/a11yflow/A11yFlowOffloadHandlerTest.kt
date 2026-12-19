package com.openminis.app.a11yflow

import com.openminis.app.pocketagent.PocketContractCanonicalizer
import com.openminis.app.sandbox.NativeOffloadRequest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import pocketagent.auth.ActionRequest
import pocketagent.auth.AuthLevel
import pocketagent.auth.AuthorizationDecision
import pocketagent.auth.AuditDraft
import pocketagent.auth.GrantSet
import pocketagent.auth.RedlineList
import pocketagent.engines.a11y.A11yAction
import pocketagent.engines.a11y.A11yDriver
import pocketagent.engines.a11y.A11yIntent
import pocketagent.engines.a11y.A11yNode
import pocketagent.engines.a11y.A11yOutcome
import pocketagent.engines.a11y.A11ySnapshot
import pocketagent.engines.a11y.A11yStatus
import pocketagent.engines.a11y.A11yTarget
import pocketagent.engines.a11y.BrowseResult
import pocketagent.engines.a11y.ExtractionResult
import pocketagent.engines.a11y.QuickAppOffer
import java.io.File
import java.security.MessageDigest

class A11yFlowOffloadHandlerTest {

    private val contractBytes: ByteArray by lazy {
        val root = System.getProperty("pocket.contracts.dir")
            ?: "D:/pocket-agent/contracts"
        File(root, "cn.meituan.waimai.quickapp.json").readBytes()
    }

    private fun contractStatus(): String? = runCatching {
        Json.parseToJsonElement(String(contractBytes, Charsets.UTF_8))
            .jsonObject["status"]?.jsonPrimitive?.content
    }.getOrNull()

    @Test
    fun `contract source bytes match the pinned sha256`() {
        val actual = MessageDigest.getInstance("SHA-256").run {
            update(contractBytes)
            digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }
        assertEquals(A11yFlowOffloadHandler.CONTRACT_SHA256, actual)
    }

    private val home = A11ySnapshot(
        packageName = A11yFlowOffloadHandler.PACKAGE_NAME,
        window = "首页",
        nodes = listOf(
            A11yNode("0", text = "美团外卖", bounds = "0,0,100,40", clickable = true, sensitive = false),
            A11yNode("1", text = "请输入商家或商品名称", bounds = "0,50,100,90", sensitive = false),
            A11yNode("2", text = "搜索", bounds = "100,50,200,90", clickable = true, sensitive = false),
        ),
        text = "美团外卖 请输入商家或商品名称 搜索",
    )

    private class FakeDriver(private val snapshot: A11ySnapshot) : A11yDriver {
        var acts = 0
        override fun available() = true
        override fun androidApiLevel() = 31
        override fun snapshot() = snapshot
        override fun act(intent: A11yIntent, node: A11yNode?): A11yOutcome {
            acts++
            return A11yOutcome(A11yStatus.OK)
        }
        // v0.2 订单流程的输入/坐标加购不走 act()，必须显式实现，否则默认 DRIVER_ERROR。
        override fun inputText(target: A11yTarget?, text: String): A11yOutcome {
            acts++
            return A11yOutcome(A11yStatus.OK)
        }
        override fun tapPoint(x: Int, y: Int): A11yOutcome {
            acts++
            return A11yOutcome(A11yStatus.OK)
        }
    }

    /**
     * 订单食谱用的页面状态机：按点击目标推进 home → results → store → checkout。
     * 每次 TAP_POINT 视为加购 1 件 ¥3.64，供增量校验读取。
     */
    private class FlowDriver(
        private val checkoutAmount: String = "40.00",
        start: String = "home",
        private val multiSpec: Boolean = false,
    ) : A11yDriver {
        var acts = 0
        val intents = mutableListOf<A11yIntent>()
        private var screen = start
        private var cartCents = 0

        /** 模拟 agent 在看到交接现场后自己完成加购，再回来 resume。 */
        fun completeHandoff() {
            screen = "store"
            cartCents = 364
        }

        private fun node(id: String, text: String, top: Int, clickable: Boolean = false) = A11yNode(
            id = id, text = text, bounds = "0,$top,1200,${top + 60}",
            clickable = clickable, sensitive = false,
        )

        private fun root() = A11yNode("root", text = "", bounds = "0,0,1200,2640", sensitive = false)

        override fun available() = true
        override fun androidApiLevel() = 31

        override fun snapshot(): A11ySnapshot {
            val nodes = when (screen) {
                "home" -> listOf(
                    root(),
                    node("t", "美团外卖", 189, clickable = true),
                    node("q", "请输入商家或商品名称", 472),
                    node("s", "搜索", 455, clickable = true),
                )
                "results" -> listOf(
                    root(),
                    node("q2", "cola", 342),
                    node("s2", "搜索", 342, clickable = true),
                    node("store", "零食有鸣批发超市", 313),
                    A11yNode("p1", text = "可口可乐 500ml", bounds = "231,1346,523,1399", sensitive = false),
                    A11yNode("pr1", text = "¥3.64", bounds = "231,1416,355,1459", sensitive = false),
                )
                "store" -> listOfNotNull(
                    root(),
                    node("store", "零食有鸣批发超市", 313),
                    node("searchStore", "搜索店内商品", 472),
                    A11yNode("p1", text = "可口可乐 500ml", bounds = "612,876,1172,1008", sensitive = false),
                    A11yNode("pr1", text = "¥3.64", bounds = "612,1124,722,1184", sensitive = false),
                    if (cartCents > 0) {
                        A11yNode("qty", text = "1", bounds = "1010,1124,1040,1184", sensitive = false)
                    } else {
                        null
                    },
                    if (multiSpec) {
                        A11yNode(
                            "spec", text = "选规格",
                            bounds = "930,1124,1080,1184", clickable = true, sensitive = false,
                        )
                    } else {
                        null
                    },
                    A11yNode(
                        "total", text = String.format(java.util.Locale.US, "%.2f", cartCents / 100.0),
                        bounds = "301,2442,443,2486", sensitive = false,
                    ),
                    node("go", "去结算", 2400, clickable = true),
                )
                else -> listOf(
                    root(),
                    node("p1", "可口可乐 500ml", 1293),
                    node("cx", "去结算", 2400, clickable = true),
                    node("so", "提交订单", 2459, clickable = true),
                    A11yNode("paid", text = "实付", bounds = "897,1922,990,1992", sensitive = false),
                    A11yNode("amt", text = checkoutAmount, bounds = "1030,1929,1129,1985", sensitive = false),
                )
            }
            return A11ySnapshot(
                packageName = A11yFlowOffloadHandler.PACKAGE_NAME,
                window = if (screen == "checkout") "确认订单" else "美团外卖",
                nodes = nodes,
                text = nodes.joinToString(" ") { it.text },
            )
        }

        override fun act(intent: A11yIntent, node: A11yNode?): A11yOutcome {
            acts++
            intents.add(intent)
            when {
                intent.action == A11yAction.LAUNCH -> screen = "home"
                intent.action == A11yAction.TAP_POINT -> cartCents += 364
                intent.action == A11yAction.TAP && intent.target?.text == "搜索" -> screen = "results"
                intent.action == A11yAction.TAP && intent.target?.text == "可口可乐 500ml" -> screen = "store"
                intent.action == A11yAction.TAP && intent.target?.text == "去结算" -> screen = "checkout"
            }
            return A11yOutcome(A11yStatus.OK)
        }

        override fun inputText(target: A11yTarget?, text: String): A11yOutcome {
            acts++
            return A11yOutcome(A11yStatus.OK)
        }

        override fun tapPoint(x: Int, y: Int): A11yOutcome {
            acts++
            // select_product 的新路径：结果页坐标点击是“点商品卡片进店铺页”，
            // 只有店铺页里的坐标点击才是加购。
            if (screen == "results") {
                screen = "store"
            } else {
                cartCents += 364
            }
            return A11yOutcome(A11yStatus.OK)
        }
    }

    private fun request(vararg args: String, sessionId: String = "session-1") = NativeOffloadRequest(
        pid = 1,
        argv = listOf("android-a11y-flow-cli") + args.toList(),
        env = emptyMap(),
        cwd = "/",
        sessionId = sessionId,
    )

    private fun handler(
        gate: Boolean = true,
        bytes: ByteArray = contractBytes,
        address: String? = "测试小区",
        decision: (ActionRequest, GrantSet, RedlineList) -> AuthorizationDecision =
            { request, grants, redlines -> pocketagent.auth.Authorizer.check(request, grants, redlines) },
        extractor: (A11ySnapshot, String, String) -> ExtractionResult =
            { _, _, _ -> ExtractionResult.Ok(BrowseResult(listOf(QuickAppOffer("店", "商品", "9.9")))) },
        audit: (AuditDraft) -> Unit = {},
        evidence: (String, String) -> Unit = { _, _ -> },
        driver: A11yDriver = FakeDriver(home),
        surface: String? = null,
        // 关注流程本身的用例跳过治理判定；治理本身由 A11yFlowGovernanceTest
        // 和下面的 governance-gate 用例覆盖，生产默认始终是真实评估器。
        governance: (String, String, String, String?, pocketagent.core.contract.WritePolicy, Boolean) -> A11yFlowGovernance.Verdict =
            { _, _, _, _, _, _ -> A11yFlowGovernance.Verdict.allow() },
        // 测试默认放行写开关，以便覆盖治理门/订单流程本身；生产默认永远是
        // App 配置里的“关 + 空白名单”，由下面的 write-switch 用例单独钉住。
        writeSwitch: WriteSwitch = WriteSwitch(
            enabled = true,
            allow = setOf("add_to_cart", "checkout_to_confirm"),
        ),
        /** 支付渠道免密限额（分）；null = 不经过免密支付（结算到确认页）。 */
        channelLimitCents: Long? = null,
        deviceLock: ScreenLock = DeviceExecutionLock,
        /** 会话守卫注入点；生产默认由 handler 组合触摸 epoch / 取消标志 / 会话 TTL。 */
        sessionGuard: () -> pocketagent.engines.a11y.A11yFailureReason? = { null },
    ) = A11yFlowOffloadHandler(
        driver = driver,
        gate = { gate },
        contractLoader = { _ -> bytes },
        addressLoader = { address },
        auditWriter = audit,
        evidenceWriter = evidence,
        decision = decision,
        extractor = extractor,
        clock = { 1_000_000L },
        surfaceLoader = { surface },
        governance = governance,
        writeSwitchLoader = { writeSwitch },
        channelLimitCents = { channelLimitCents },
        deviceLock = deviceLock,
        sessionGuard = sessionGuard,
    )

    private fun run(handler: A11yFlowOffloadHandler, vararg args: String) =
        handler.handle(request(*args))

    private val runArgs = arrayOf(
        "run",
        "--contract", A11yFlowOffloadHandler.CONTRACT_ID,
        "--capability", A11yFlowOffloadHandler.CAPABILITY,
        "--json",
    )

    // ------------------------------------------------- 跨入口设备屏幕锁

    @Test
    fun `device lock is non-reentrant and reusable after release`() {
        DeviceExecutionLock.release()
        assertFalse(DeviceExecutionLock.isHeld())
        assertTrue(DeviceExecutionLock.tryAcquire())
        try {
            assertTrue(DeviceExecutionLock.isHeld())
            assertFalse("锁不可重入", DeviceExecutionLock.tryAcquire())
        } finally {
            DeviceExecutionLock.release()
        }
        assertFalse(DeviceExecutionLock.isHeld())
        assertTrue("释放后可再次获取", DeviceExecutionLock.tryAcquire())
        DeviceExecutionLock.release()
        assertFalse(DeviceExecutionLock.isHeld())
    }

    @Test
    fun `handler fails fast with E_DEVICE_BUSY when the device lock is held elsewhere`() {
        val driver = FakeDriver(home)
        val h = handler(driver = driver)
        assertTrue(DeviceExecutionLock.tryAcquire())
        val busy = try {
            run(h, *runArgs)
        } finally {
            DeviceExecutionLock.release()
        }

        assertEquals(75, busy.exitCode)
        val error = JSONObject(busy.output).getJSONObject("error")
        assertEquals("E_DEVICE_BUSY", error.getString("code"))
        assertEquals("another screen task is running", error.getString("message"))
        assertEquals("持锁失败时不能触碰 driver", 0, driver.acts)

        val ok = run(h, *runArgs)
        assertEquals(ok.output, 0, ok.exitCode)
        assertTrue(ok.output.contains("\"ok\":true"))
    }

    @Test
    fun `handler with a no-op lock can run while the global lock is held`() {
        val driver = FakeDriver(home)
        val h = handler(driver = driver, deviceLock = NoOpScreenLock)
        assertTrue(DeviceExecutionLock.tryAcquire())
        val result = try {
            run(h, *runArgs)
        } finally {
            DeviceExecutionLock.release()
        }
        assertEquals(result.output, 0, result.exitCode)
        assertTrue(driver.acts > 0)
    }

    @Test
    fun `session guard evaluation covers touch cancel ttl and normal`() {
        val touch = A11yFlowOffloadHandler.evaluateSessionGuard(
            startTouchEpoch = 5L, touchEpoch = 6L,
            cancelRequested = true, nowMs = 1_000L, deadlineMs = 999L,
        )
        assertEquals(pocketagent.engines.a11y.A11yFailureReason.USER_INTERRUPTED, touch)

        val cancel = A11yFlowOffloadHandler.evaluateSessionGuard(
            startTouchEpoch = 5L, touchEpoch = 5L,
            cancelRequested = true, nowMs = 1_000L, deadlineMs = 2_000L,
        )
        assertEquals(pocketagent.engines.a11y.A11yFailureReason.USER_INTERRUPTED, cancel)

        val ttl = A11yFlowOffloadHandler.evaluateSessionGuard(
            startTouchEpoch = 5L, touchEpoch = 5L,
            cancelRequested = false, nowMs = 2_000L, deadlineMs = 2_000L,
        )
        assertEquals(pocketagent.engines.a11y.A11yFailureReason.SESSION_TIMEOUT, ttl)

        val normal = A11yFlowOffloadHandler.evaluateSessionGuard(
            startTouchEpoch = 5L, touchEpoch = 5L,
            cancelRequested = false, nowMs = 1_999L, deadlineMs = 2_000L,
        )
        assertEquals(null, normal)
    }

    @Test
    fun `session guard user interruption fails flow with E_FLOW_USER_INTERRUPTED and zero actions`() {
        val driver = FakeDriver(home)
        val h = handler(
            driver = driver,
            sessionGuard = { pocketagent.engines.a11y.A11yFailureReason.USER_INTERRUPTED },
        )
        val result = run(h, *runArgs)
        assertEquals(result.output, 4, result.exitCode)
        val error = JSONObject(result.output).getJSONObject("error")
        assertEquals("E_FLOW_USER_INTERRUPTED", error.getString("code"))
        assertEquals("守卫命中后不得再下发任何动作", 0, driver.acts)
    }

    @Test
    fun `mid flow touch interruption stops with E_FLOW_USER_INTERRUPTED and no further actions`() {
        // 候选商品在首屏下方：add_to_cart 的 SelectProduct 轮询必然发 SCROLL。
        // 在该 SCROLL 动作中模拟用户碰屏，使守卫从 SelectProduct 循环内部开始
        // 返回 USER_INTERRUPTED。旧实现会把这次 act 失败映射为
        // E_FLOW_SELECTION_SCROLL_FAILED；修复后立即返回 E_FLOW_USER_INTERRUPTED。
        var interrupted = false
        var actsAtInterrupt = -1
        val delegate = FlowDriver()
        val driver = object : A11yDriver by delegate {
            val acts: Int get() = delegate.acts
            /** 把结果页商品节点推到视口下方，强制 SelectProduct 走滚动路径。 */
            override fun snapshot(): A11ySnapshot {
                val original = delegate.snapshot()
                if (original.nodes.none { it.text == "可口可乐 500ml" }) return original
                return original.copy(nodes = original.nodes.map { n ->
                    when (n.text) {
                        "可口可乐 500ml" -> n.copy(bounds = "231,2700,523,2753")
                        "¥3.64" -> n.copy(bounds = "231,2770,355,2813")
                        else -> n
                    }
                })
            }
            override fun act(intent: pocketagent.engines.a11y.A11yIntent, node: A11yNode?): A11yOutcome {
                if (intent.action == pocketagent.engines.a11y.A11yAction.SCROLL && !interrupted) {
                    interrupted = true
                    actsAtInterrupt = delegate.acts + 1
                }
                return delegate.act(intent, node)
            }
        }
        val h = handler(
            driver = driver,
            sessionGuard = {
                if (interrupted) pocketagent.engines.a11y.A11yFailureReason.USER_INTERRUPTED else null
            },
        )
        val result = run(h, *orderArgs("add_to_cart"))
        assertEquals(result.output, 4, result.exitCode)
        val error = JSONObject(result.output).getJSONObject("error")
        assertEquals("E_FLOW_USER_INTERRUPTED", error.getString("code"))
        assertTrue("必须在 SelectProduct 滚动时触发打断", actsAtInterrupt > 0)
        assertEquals("打断后不得再下发动作", actsAtInterrupt, driver.acts)
    }

    @Test
    fun `mid flow ttl expiry stops with E_FLOW_SESSION_TIMEOUT and never returns a resumable handoff`() {
        // 与触摸打断同路径：在 SelectProduct 的 SCROLL 动作中让会话 TTL 到期。
        // E_FLOW_SESSION_TIMEOUT 必须与 E_FLOW_USER_INTERRUPTED 一样是终止失败码，
        // advisory 流程不得据此返回带 --resume 的交接（否则续跑会重新获得 TTL）。
        var expired = false
        var actsAtExpiry = -1
        val delegate = FlowDriver()
        val driver = object : A11yDriver by delegate {
            val acts: Int get() = delegate.acts
            override fun snapshot(): A11ySnapshot {
                val original = delegate.snapshot()
                if (original.nodes.none { it.text == "可口可乐 500ml" }) return original
                return original.copy(nodes = original.nodes.map { n ->
                    when (n.text) {
                        "可口可乐 500ml" -> n.copy(bounds = "231,2700,523,2753")
                        "¥3.64" -> n.copy(bounds = "231,2770,355,2813")
                        else -> n
                    }
                })
            }
            override fun act(intent: pocketagent.engines.a11y.A11yIntent, node: A11yNode?): A11yOutcome {
                if (intent.action == pocketagent.engines.a11y.A11yAction.SCROLL && !expired) {
                    expired = true
                    actsAtExpiry = delegate.acts + 1
                }
                return delegate.act(intent, node)
            }
        }
        val h = handler(
            driver = driver,
            sessionGuard = {
                if (expired) pocketagent.engines.a11y.A11yFailureReason.SESSION_TIMEOUT else null
            },
        )
        val result = run(h, *orderArgs("add_to_cart"))
        assertEquals(result.output, 4, result.exitCode)
        val body = JSONObject(result.output)
        assertFalse("TTL 到期不得返回可续跑交接: $body", body.getBoolean("ok"))
        val error = body.getJSONObject("error")
        assertEquals("E_FLOW_SESSION_TIMEOUT", error.getString("code"))
        assertFalse("不得产生可续跑票据", result.output.contains("resume"))
        assertFalse("不得走交接输出", result.output.contains("handoff"))
        assertTrue("必须在 SelectProduct 滚动时触发 TTL", actsAtExpiry > 0)
        assertEquals("TTL 到期后不得再下发动作", actsAtExpiry, driver.acts)
    }

    @Test
    fun `primitive mid run touch interruption stops with no further actions`() {
        var interrupted = false
        var actsAtInterrupt = -1
        val delegate = FlowDriver(start = "results")
        val driver = object : A11yDriver by delegate {
            val acts: Int get() = delegate.acts
            override fun act(intent: A11yIntent, node: A11yNode?): A11yOutcome {
                if (intent.action == A11yAction.TAP && intent.target?.text == "可口可乐 500ml" &&
                    !interrupted
                ) {
                    interrupted = true
                    actsAtInterrupt = delegate.acts + 1
                }
                return delegate.act(intent, node)
            }
        }
        val h = handler(
            driver = driver,
            sessionGuard = {
                if (interrupted) pocketagent.engines.a11y.A11yFailureReason.USER_INTERRUPTED else null
            },
            writeSwitch = WriteSwitch(enabled = true, allow = setOf("primitive:add")),
        )
        val result = run(
            h,
            *primitiveArgs(
                "add",
                "--param", "product_ref=零食有鸣批发超市|可口可乐 500ml|364",
                "--param", "quantity=1",
            ),
        )
        assertEquals(result.output, 4, result.exitCode)
        val error = JSONObject(result.output).getJSONObject("error")
        assertEquals("E_FLOW_USER_INTERRUPTED", error.getString("code"))
        assertTrue("必须在 primitive 动作时触发打断", actsAtInterrupt > 0)
        assertEquals("打断后不得再下发动作", actsAtInterrupt, driver.acts)
    }

    @Test
    fun `permission denial happens before contract load and driver`() {
        var loads = 0
        val handler = A11yFlowOffloadHandler(
            driver = FakeDriver(home),
            gate = { false },
            contractLoader = { _ -> loads++; contractBytes },
            addressLoader = { "测试小区" },
            auditWriter = {},
            evidenceWriter = { _, _ -> },
        )

        val result = run(handler, *runArgs)

        assertEquals(77, result.exitCode)
        assertEquals("E_FLOW_PERMISSION_DENIED", JSONObject(result.output).getJSONObject("error").getString("code"))
        assertEquals(0, loads)
    }

    @Test
    fun `contract hash and capability mismatch are rejected before driver`() {
        val driver = FakeDriver(home)
        val wrongHash = run(handler(bytes = contractBytes + " ".toByteArray(), driver = driver), *runArgs)
        assertEquals(3, wrongHash.exitCode)
        assertEquals("E_FLOW_CONTRACT_MISMATCH", JSONObject(wrongHash.output).getJSONObject("error").getString("code"))
        assertEquals(0, driver.acts)

        val wrongCapability = run(handler(driver = driver), "run", "--contract", A11yFlowOffloadHandler.CONTRACT_ID,
            "--capability", "submit_order", "--json")
        assertEquals("E_FLOW_CONTRACT_MISMATCH", JSONObject(wrongCapability.output).getJSONObject("error").getString("code"))
        assertEquals(0, driver.acts)
    }

    // 真实资产 A3 后已登记 add_to_cart / checkout_to_confirm；本用例用**空执行面**
    // 钉住「已签署、已 deliverable，但能力未登记」仍被治理门拒绝的维度。
    // draft/未签字样的用例由 A11yFlowGovernanceTest 用合成契约覆盖。
    //
    // 这条用例吃的是仓库里的真实字节（并且必须与 pin 一致），所以"deliverable"
    // 是前提而不是它能控制的变量：库存里的契约一旦被 mark_degraded，这里就
    // 只剩 E_FLOW_CONTRACT_NOT_DELIVERABLE 可说。用 assumeTrue 把它变成"前提不成立
    // 就跳过"，而不是让一个治理门用例替目标站点的健康状况背锅。
    @Test
    fun `signed deliverable unregistered contract is rejected by the execution surface`() {
        assumeTrue(
            "契约当前不是 deliverable（降级/草稿），该维度由 A11yFlowGovernanceTest 覆盖",
            contractStatus() == "deliverable",
        )
        val audit = mutableListOf<AuditDraft>()
        val driver = FakeDriver(home)
        val surface = """{"schema_version":1,"entries":[]}"""

        val result = run(
            handler(
                driver = driver,
                audit = { audit += it },
                surface = surface,
                governance = { c, id, cap, surface, policy, allowDegraded ->
                    A11yFlowGovernance.evaluate(c, id, cap, surface, policy, allowDegraded)
                },
            ),
            "run",
            "--contract", A11yFlowOffloadHandler.CONTRACT_ID,
            "--capability", "add_to_cart",
            "--param", "keyword=cola",
            "--param", "product_query=可口可乐 500ml",
            "--json",
        )

        assertEquals(3, result.exitCode)
        val error = JSONObject(result.output).getJSONObject("error")
        assertEquals("E_CAPABILITY_UNREGISTERED", error.getString("code"))
        val governance = error.getJSONObject("governance")
        assertTrue(governance.getBoolean("deliverable"))
        assertTrue(governance.getBoolean("signed"))
        assertFalse(governance.getBoolean("registered"))
        assertEquals("E_CAPABILITY_UNREGISTERED", governance.getString("surface_code"))
        assertEquals(0, driver.acts)
        assertEquals(1, audit.size)
        assertEquals("E_CAPABILITY_UNREGISTERED", audit.single().result)
        assertEquals(pocketagent.auth.AuditKind.DECISION, audit.single().auditKind)
    }

    @Test
    fun `allow-degraded-readonly reaches governance instead of being swallowed by the parser`() {
        // 这条钉的是一个真实踩过的坑：RunArgs.parse 认了 --allow-degraded-readonly
        // 却没把它塞进 RunArgs，于是 args.allowDegradedReadOnly 永远读到默认 false，
        // 真机上表现为"开关加了没用"。参数对象的构造点必须一起改。
        var seen: Boolean? = null
        val result = run(
            handler(
                governance = { _, _, _, _, _, allowDegraded ->
                    seen = allowDegraded
                    A11yFlowGovernance.Verdict.allow()
                },
            ),
            "run",
            "--contract", A11yFlowOffloadHandler.CONTRACT_ID,
            "--capability", "add_to_cart",
            "--param", "keyword=cola",
            "--param", "product_query=可口可乐 500ml",
            "--allow-degraded-readonly",
            "--json",
        )
        assertTrue("flag must reach governance", seen == true)
        assertEquals(0, result.exitCode)
    }

    @Test
    fun `governance denial writes no evidence and does not touch the driver`() {
        var evidence = 0
        val driver = FakeDriver(home)
        val result = run(
            handler(
                driver = driver,
                evidence = { _, _ -> evidence++ },
                governance = { _, _, _, _, _, _ ->
                    A11yFlowGovernance.Verdict(
                        allowed = false,
                        code = "E_CAPABILITY_UNREGISTERED",
                        message = "契约治理门拒绝：执行面拒绝",
                    )
                },
            ),
            *runArgs,
        )

        assertEquals(3, result.exitCode)
        assertEquals("E_CAPABILITY_UNREGISTERED", JSONObject(result.output).getJSONObject("error").getString("code"))
        assertEquals(0, evidence)
        assertEquals(0, driver.acts)
    }

    @Test
    fun `missing address is rejected before driver`() {
        val driver = FakeDriver(home)

        val result = run(handler(address = null, driver = driver), *runArgs)

        assertEquals(3, result.exitCode)
        assertEquals("E_FLOW_ADDRESS_MISSING", JSONObject(result.output).getJSONObject("error").getString("code"))
        assertEquals(0, driver.acts)
    }

    @Test
    fun `capability authorization denial happens before driver`() {
        val driver = FakeDriver(home)
        val result = run(
            handler(driver = driver, decision = { _, _, _ ->
                AuthorizationDecision(AuthLevel.L0, false, false, "NO")
            }),
            *runArgs,
        )

        assertEquals(4, result.exitCode)
        assertEquals("E_FLOW_UNAUTHORIZED", JSONObject(result.output).getJSONObject("error").getString("code"))
        assertEquals(0, driver.acts)
    }

    @Test
    fun `success emits steps offers evidence and redacted audit`() {
        val audit = mutableListOf<AuditDraft>()
        var evidence: Pair<String, String>? = null
        val driver = FakeDriver(home)

        val result = run(
            handler(
                driver = driver,
                audit = { audit += it },
                evidence = { runId, json -> evidence = runId to json },
            ),
            *runArgs,
        )

        assertEquals(0, result.exitCode)
        val data = JSONObject(result.output).getJSONObject("data")
        assertEquals(5, data.getJSONArray("steps").length())
        assertEquals(1, data.getJSONArray("offers").length())
        assertEquals(64, data.getString("contract_sha256").length)
        assertEquals(64, data.getJSONObject("evidence").getString("snapshot_sha256").length)
        assertTrue(driver.acts >= 2)
        assertEquals(1, audit.size)
        assertEquals(pocketagent.auth.AuditKind.TRACE, audit.single().auditKind)
        assertEquals("OK", audit.single().result)
        assertFalse(audit.single().paramsDigest.contains("美团外卖"))
        assertFalse(audit.single().paramsDigest.contains("测试小区"))
        assertTrue(evidence != null)
        assertFalse(result.output.contains("测试小区"))
        assertFalse(result.output.contains("请输入商家或商品名称"))
    }

    @Test
    fun `audit failure closes the run`() {
        val result = run(handler(audit = { error("ledger down") }), *runArgs)

        assertEquals(5, result.exitCode)
        assertEquals("E_AUDIT_WRITE_FAILED", JSONObject(result.output).getJSONObject("error").getString("code"))
    }

    // ------------------------------------------------- 写开关（A 阶段，默认关）

    private fun orderArgs(capability: String, vararg extra: String) = arrayOf(
        "run",
        "--contract", A11yFlowOffloadHandler.CONTRACT_ID,
        "--capability", capability,
        "--param", "keyword=cola",
        "--param", "product_query=可口可乐 500ml",
        "--param", "quantity=1",
        *extra,
        "--json",
    )

    private fun primitiveArgs(op: String, vararg extra: String) = arrayOf(
        "primitive",
        "--contract", A11yFlowOffloadHandler.CONTRACT_ID,
        "--op", op,
        *extra,
        "--json",
    )

    @Test
    fun `primitive observe is allowed while the write switch is closed`() {
        val result = run(
            handler(driver = FlowDriver(), writeSwitch = WriteSwitch.DENY_ALL),
            *primitiveArgs("observe"),
        )
        assertEquals(result.output, 0, result.exitCode)
        val data = JSONObject(result.output).getJSONObject("data")
        assertEquals("home", data.getString("screen"))
    }

    @Test
    fun `primitive add is denied by the write switch before any page action`() {
        val driver = FlowDriver(start = "results")
        val result = run(
            handler(driver = driver, writeSwitch = WriteSwitch.DENY_ALL),
            *primitiveArgs(
                "add",
                "--param", "product_ref=零食有鸣批发超市|可口可乐 500ml|364",
                "--param", "quantity=1",
            ),
        )
        assertEquals(4, result.exitCode)
        assertEquals(
            "E_CAPABILITY_WRITE_DISABLED",
            JSONObject(result.output).getJSONObject("error").getString("code"),
        )
        assertEquals(0, driver.acts)
    }

    @Test
    fun `primitive add returns page model and cart delta`() {
        val driver = FlowDriver(start = "results")
        val result = run(
            handler(
                driver = driver,
                writeSwitch = WriteSwitch(enabled = true, allow = setOf("primitive:add")),
            ),
            *primitiveArgs(
                "add",
                "--param", "product_ref=零食有鸣批发超市|可口可乐 500ml|364",
                "--param", "quantity=1",
            ),
        )
        assertEquals(result.output, 0, result.exitCode)
        val data = JSONObject(result.output).getJSONObject("data")
        assertEquals(364, data.getJSONObject("added").getInt("delta_cents"))
        assertEquals("store", data.getString("screen"))
        assertTrue(driver.intents.any { it.flowPrimitiveAdd && it.action == A11yAction.TAP })
    }

    @Test
    fun `primitive checkout reports confirm page and never submits`() {
        val driver = FlowDriver(start = "store")
        val result = run(
            handler(
                driver = driver,
                writeSwitch = WriteSwitch(enabled = true, allow = setOf("primitive:checkout")),
            ),
            *primitiveArgs("checkout", "--param", "max_amount=50"),
        )
        assertEquals(result.output, 0, result.exitCode)
        val data = JSONObject(result.output).getJSONObject("data")
        assertTrue(data.getBoolean("confirm_page"))
        assertEquals(4000, data.getInt("amount_cents"))
        assertFalse(driver.intents.any { it.target?.text == "提交订单" })
    }

    @Test
    fun `unknown primitive op is rejected`() {
        val result = run(handler(), *primitiveArgs("submit"))
        assertEquals(3, result.exitCode)
        assertEquals(
            "E_FLOW_PARAM_INVALID",
            JSONObject(result.output).getJSONObject("error").getString("code"),
        )
    }

    @Test
    fun `write switch off rejects both write capabilities before governance and driver`() {
        val audit = mutableListOf<AuditDraft>()
        val driver = FakeDriver(home)
        val handler = handler(
            driver = driver,
            audit = { audit += it },
            writeSwitch = WriteSwitch.DENY_ALL,
        )

        val addCart = run(handler, *orderArgs("add_to_cart"))
        assertEquals(4, addCart.exitCode)
        val addError = JSONObject(addCart.output).getJSONObject("error")
        assertEquals("E_CAPABILITY_WRITE_DISABLED", addError.getString("code"))
        assertEquals("fill", addError.getJSONObject("governance").getString("action_type"))
        assertTrue(addError.getJSONObject("governance").getBoolean("zero_page_actions"))

        val checkout = run(handler, *orderArgs("checkout_to_confirm", "--param", "max_amount=20"))
        assertEquals(4, checkout.exitCode)
        assertEquals(
            "E_CAPABILITY_WRITE_DISABLED",
            JSONObject(checkout.output).getJSONObject("error").getString("code"),
        )

        assertEquals("默认关时零页面动作", 0, driver.acts)
        assertEquals(2, audit.size)
        assertTrue(audit.all { it.auditKind == pocketagent.auth.AuditKind.DECISION })
        assertTrue(audit.all { it.result == "E_CAPABILITY_WRITE_DISABLED" })
    }

    @Test
    fun `whitelisting only add_to_cart admits it through governance and keeps checkout disabled`() {
        val surface = File(
            System.getProperty("pocket.contracts.dir") ?: "D:/pocket-agent/contracts",
            ".execution-surface.json",
        ).readText(Charsets.UTF_8)
        val handler = handler(
            surface = surface,
            governance = { c, id, cap, surface, policy, allowDegraded ->
                    A11yFlowGovernance.evaluate(c, id, cap, surface, policy, allowDegraded)
                },
            writeSwitch = WriteSwitch(enabled = true, allow = setOf("add_to_cart")),
        )

        // A3 已登记 add_to_cart：放行写开关后它越过治理门，进入真实流程
        // （FakeDriver 的首页没有购物车金额，因此卡在 E_FLOW_CART_UNREADABLE，
        // 但绝不可能是“未登记/写开关拒绝”）。
        val addCart = run(handler, *orderArgs("add_to_cart"))
        val addCartCode = JSONObject(addCart.output).optJSONObject("error")?.optString("code")
        assertTrue(
            "add_to_cart 不应再被治理门/写开关拒绝，实际=$addCartCode",
            addCartCode != "E_CAPABILITY_UNREGISTERED" && addCartCode != "E_CAPABILITY_WRITE_DISABLED",
        )

        // 同一开关下 checkout 仍被写开关拒绝。
        val checkout = run(handler, *orderArgs("checkout_to_confirm", "--param", "max_amount=20"))
        assertEquals(4, checkout.exitCode)
        assertEquals(
            "E_CAPABILITY_WRITE_DISABLED",
            JSONObject(checkout.output).getJSONObject("error").getString("code"),
        )
    }

    @Test
    fun `max_amount above the contract ceiling is clamped instead of rejected`() {
        val driver = FlowDriver()
        val handler = handler(driver = driver)

        // 任务选择 ¥100，契约声明 ≤¥50，渠道未知（结算到确认页）：
        // 真正生效上限取小 = ¥50，¥40 的确认页实付可以通过金额闸门。
        val result = run(handler, *orderArgs("checkout_to_confirm", "--param", "max_amount=100"))

        assertEquals(result.output, 0, result.exitCode)
        val data = JSONObject(result.output).getJSONObject("data")
        assertEquals(4000, data.getInt("amount_cents"))
        assertEquals(5000, data.getLong("effective_max_cents"))
        assertEquals("可口可乐 500ml", data.getJSONObject("selected").getString("product_title"))
        assertTrue(driver.acts > 0)

        // 非正数仍然直接拒绝，不进入任何页面动作。
        val zeroDriver = FlowDriver()
        val zero = run(handler(driver = zeroDriver), *orderArgs("checkout_to_confirm", "--param", "max_amount=0"))
        assertEquals(4, zero.exitCode)
        assertEquals(
            "E_FLOW_AMOUNT_EXCEEDED",
            JSONObject(zero.output).getJSONObject("error").getString("code"),
        )
        assertEquals(0, zeroDriver.acts)
    }

    @Test
    fun `checkout effective cap takes the smallest of task contract and channel`() {
        // 任务选择 ¥50、契约 ¥50、渠道免密 ¥30 → 生效上限 ¥30；
        // 确认页实付 ¥40 超过 ¥30，运行器在提交前失败关闭（零提交、零支付）。
        val handler = handler(
            driver = FlowDriver(),
            channelLimitCents = 3000L,
        )

        val result = run(handler, *orderArgs("checkout_to_confirm", "--param", "max_amount=50"))

        assertEquals(4, result.exitCode)
        assertEquals(
            "E_FLOW_AMOUNT_EXCEEDED",
            JSONObject(result.output).getJSONObject("error").getString("code"),
        )
    }

    @Test
    fun `non meituan contract id is loaded instead of being pinned out`() {
        // 执行侧曾经只认 cn.meituan.waimai.quickapp；这里用同一份契约换 id，
        // 证明 id 不再被写死在 handler 里（能力表也由契约声明推导）。
        val other = JSONObject(String(contractBytes, Charsets.UTF_8))
            .put("contract_id", "cn.jd.quickapp")
            .toString().toByteArray(Charsets.UTF_8)
        val result = run(
            handler(bytes = other),
            "run", "--contract", "cn.jd.quickapp",
            "--capability", "browse_offers", "--json",
        )

        assertFalse(
            "非美团契约不应被单契约钉死拒绝: ${result.output}",
            result.output.contains("E_FLOW_CONTRACT_MISMATCH"),
        )
    }

    @Test
    fun `add to cart reports selected product and cart delta`() {
        val driver = FlowDriver()
        val result = run(handler(driver = driver), *orderArgs("add_to_cart"))

        assertEquals(result.output, 0, result.exitCode)
        val data = JSONObject(result.output).getJSONObject("data")
        val selected = data.getJSONObject("selected")
        assertEquals("可口可乐 500ml", selected.getString("product_title"))
        assertEquals(364, selected.getInt("unit_price_cents"))
        assertEquals(1, selected.getInt("quantity"))
        assertEquals(364, selected.getInt("cart_delta_cents"))
        assertEquals(364, data.getInt("cart_total_cents"))
        assertTrue(driver.acts > 0)
    }

    @Test
    fun `cli write ledger names the real approval basis`() {
        val audit = mutableListOf<AuditDraft>()
        val result = run(
            handler(driver = FlowDriver(), audit = { audit += it }),
            *orderArgs("add_to_cart"),
        )

        assertEquals(result.output, 0, result.exitCode)
        val decisions = audit.filter { it.auditKind == pocketagent.auth.AuditKind.DECISION }
        assertEquals(1, decisions.size)
        // 写开关已删除，账本不能再声称由它批准；CLI 的依据就是这条调用本身。
        assertEquals("cli-request@add_to_cart", decisions.single().approvalRef)
        assertFalse(decisions.single().approvalRef.orEmpty().contains("write-switch"))
    }

    @Test
    fun `caller supplied user request basis survives into the ledger`() {
        val audit = mutableListOf<AuditDraft>()
        val result = run(
            handler(
                driver = FlowDriver(),
                audit = { audit += it },
                writeSwitch = WriteSwitch(enabled = true, basis = "user-request:add_to_cart"),
            ),
            *orderArgs("add_to_cart"),
        )

        assertEquals(result.output, 0, result.exitCode)
        val decisions = audit.filter { it.auditKind == pocketagent.auth.AuditKind.DECISION }
        assertEquals(1, decisions.size)
        assertEquals("user-request:add_to_cart", decisions.single().approvalRef)
    }

    @Test
    fun `advisory step failure returns a handoff with the live page facts`() {
        val driver = FlowDriver(multiSpec = true)
        val result = run(handler(driver = driver), *orderArgs("add_to_cart"))

        assertEquals(result.output, 0, result.exitCode)
        val body = JSONObject(result.output)
        assertTrue("交接不应再是终止性错误: $body", body.getBoolean("ok"))
        assertFalse(body.has("error"))
        val data = body.getJSONObject("data")
        assertEquals("handoff", data.getString("status"))
        assertTrue(data.getBoolean("requires_action"))

        val failure = data.getJSONObject("failure")
        assertEquals("E_FLOW_MULTI_SPEC_UNSUPPORTED", failure.getString("code"))
        assertEquals(3, failure.getInt("step_index"))
        assertEquals("select_product", failure.getString("op"))

        val page = data.getJSONObject("page")
        assertEquals(A11yFlowOffloadHandler.PACKAGE_NAME, page.getString("package"))
        assertTrue("窗口标识不能为空", page.getString("window").isNotBlank())
        assertTrue("必须带可见文本", page.getJSONArray("visible_texts").length() > 0)
        assertTrue("必须带可交互元素", page.getJSONArray("interactive").length() > 0)
        val specNode = (0 until page.getJSONArray("interactive").length())
            .map { page.getJSONArray("interactive").getJSONObject(it) }
            .first { it.optString("text") == "选规格" }
        assertTrue("非 clickable 的选规格也必须带坐标", specNode.has("center"))
        val specCandidate = (0 until page.getJSONArray("candidates").length())
            .map { page.getJSONArray("candidates").getJSONObject(it) }
            .first { it.optString("title") == "选规格" }
        assertTrue("候选摘要也必须带坐标", specCandidate.has("center"))
        assertEquals(
            listOf("wait_cart_total", "extract_cart"),
            data.getJSONArray("remaining_steps").let { steps ->
                (0 until steps.length()).map { steps.getString(it) }
            },
        )
        assertTrue(data.getJSONObject("resume").getString("token").isNotBlank())
        assertTrue(
            data.getJSONObject("resume").getJSONArray("argv").let { argv ->
                (0 until argv.length()).any { argv.getString(it) == "--resume" }
            },
        )
    }

    @Test
    fun `input not verified is terminal and never returns a resumable handoff`() {
        // 写后回读失败说明这次写入结果不确定：交给 agent 接手会导致再次输入，
        // 因此该失败码必须与其他安全边界错误一样终止，不能走 advisory handoff。
        var inputCalls = 0
        val driver = object : A11yDriver by FlowDriver() {
            override fun inputText(target: A11yTarget?, text: String): A11yOutcome {
                inputCalls++
                return A11yOutcome(
                    A11yStatus.FAILED,
                    pocketagent.engines.a11y.A11yFailureReason.INPUT_NOT_VERIFIED,
                )
            }
        }
        val result = run(handler(driver = driver), *orderArgs("add_to_cart"))

        assertEquals(result.output, 4, result.exitCode)
        val body = JSONObject(result.output)
        assertFalse("写后回读失败不得返回可续跑交接: $body", body.getBoolean("ok"))
        val error = body.getJSONObject("error")
        assertEquals("E_FLOW_INPUT_NOT_VERIFIED", error.getString("code"))
        assertFalse("不得产生可续跑票据", JSONObject(result.output).toString().contains("resume"))
        assertEquals(1, inputCalls)
    }

    @Test
    fun `resume finishes the remaining steps with the original result shape`() {
        val driver = FlowDriver(multiSpec = true)
        val handler = handler(driver = driver)
        val handoff = run(handler, *orderArgs("add_to_cart"))
        assertEquals(handoff.output, 0, handoff.exitCode)
        val token = JSONObject(handoff.output)
            .getJSONObject("data").getJSONObject("resume").getString("token")

        // agent 看过现场后自己完成了多规格选择与加购，然后把实际商品交回流程收尾。
        driver.completeHandoff()
        // 调试 RPC / 生产重入都会新建 handler；票据必须跨实例可见。
        val resumed = run(
            handler(driver = driver),
            "run",
            "--contract", A11yFlowOffloadHandler.CONTRACT_ID,
            "--capability", "add_to_cart",
            "--resume", token,
            "--selection", "零食有鸣批发超市|可口可乐 500ml|364",
            "--json",
        )

        assertEquals(resumed.output, 0, resumed.exitCode)
        val data = JSONObject(resumed.output).getJSONObject("data")
        assertEquals("可口可乐 500ml", data.getString("product"))
        assertEquals(364, data.getInt("cart_total_cents"))
        val selected = data.getJSONObject("selected")
        assertEquals("可口可乐 500ml", selected.getString("product_title"))
        assertEquals(364, selected.getInt("unit_price_cents"))
        assertEquals(1, selected.getInt("quantity"))
        assertEquals("零食有鸣批发超市", selected.getString("store_name"))
        assertEquals(364, selected.getInt("cart_delta_cents"))
        assertTrue(driver.acts > 0)
    }

    /** 结算确认页快照：包含流程标记、「实付」与同行金额 ¥40.00。 */
    private val checkoutPage = A11ySnapshot(
        packageName = A11yFlowOffloadHandler.PACKAGE_NAME,
        window = "确认订单",
        nodes = listOf(
            A11yNode("0", text = "请输入商家或商品名称", bounds = "0,50,400,90", clickable = true, sensitive = false),
            A11yNode("1", text = "搜索", bounds = "400,50,520,90", clickable = true, sensitive = false),
            A11yNode("2", text = "可口可乐 500ml*3瓶", bounds = "0,100,400,140", clickable = true, sensitive = false),
            A11yNode("3", text = "去结算", bounds = "0,200,200,240", clickable = true, sensitive = false),
            A11yNode("4", text = "提交订单", bounds = "0,240,200,280", clickable = true, sensitive = false),
            A11yNode("5", text = "实付", bounds = "0,300,100,340", sensitive = false),
            A11yNode("6", text = "40.00", bounds = "100,300,200,340", sensitive = false),
        ),
        text = "请输入商家或商品名称 搜索 去结算 提交订单 实付 40.00",
    )
}
