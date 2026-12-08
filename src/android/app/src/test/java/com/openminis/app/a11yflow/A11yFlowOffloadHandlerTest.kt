package com.openminis.app.a11yflow

import com.openminis.app.sandbox.NativeOffloadRequest
import org.json.JSONObject
import org.junit.Assert.assertEquals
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

class A11yFlowOffloadHandlerTest {

    private val contractBytes: ByteArray by lazy {
        val root = System.getProperty("pocket.contracts.dir")
            ?: "D:/pocket-agent/contracts"
        File(root, "drafts/cn.meituan.waimai.quickapp.json").readBytes()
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
        driver: FakeDriver = FakeDriver(home),
        surface: String? = null,
        // 关注流程本身的用例跳过治理判定；治理本身由 A11yFlowGovernanceTest
        // 和下面的 governance-gate 用例覆盖，生产默认始终是真实评估器。
        governance: (String, String, String, String?, pocketagent.core.contract.WritePolicy) -> A11yFlowGovernance.Verdict =
            { _, _, _, _, _ -> A11yFlowGovernance.Verdict.allow() },
        // 测试默认放行写开关，以便覆盖治理门/订单流程本身；生产默认永远是
        // App 配置里的“关 + 空白名单”，由下面的 write-switch 用例单独钉住。
        writeSwitch: WriteSwitch = WriteSwitch(
            enabled = true,
            allow = setOf("add_to_cart", "checkout_to_confirm"),
        ),
        /** 支付渠道免密限额（分）；null = 不经过免密支付（结算到确认页）。 */
        channelLimitCents: Long? = null,
    ) = A11yFlowOffloadHandler(
        driver = driver,
        gate = { gate },
        contractLoader = { bytes },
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
    )

    private fun run(handler: A11yFlowOffloadHandler, vararg args: String) =
        handler.handle(request(*args))

    private val runArgs = arrayOf(
        "run",
        "--contract", A11yFlowOffloadHandler.CONTRACT_ID,
        "--capability", A11yFlowOffloadHandler.CAPABILITY,
        "--json",
    )

    @Test
    fun `permission denial happens before contract load and driver`() {
        var loads = 0
        val handler = A11yFlowOffloadHandler(
            driver = FakeDriver(home),
            gate = { false },
            contractLoader = { loads++; contractBytes },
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
    @Test
    fun `signed deliverable unregistered contract is rejected by the execution surface`() {
        val audit = mutableListOf<AuditDraft>()
        val driver = FakeDriver(home)
        val surface = """{"schema_version":1,"entries":[]}"""

        val result = run(
            handler(
                driver = driver,
                audit = { audit += it },
                surface = surface,
                governance = A11yFlowGovernance::evaluate,
            ),
            "run",
            "--contract", A11yFlowOffloadHandler.CONTRACT_ID,
            "--capability", "add_to_cart",
            "--param", "keyword=cola",
            "--param", "product_title=500ml*3瓶",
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
    fun `governance denial writes no evidence and does not touch the driver`() {
        var evidence = 0
        val driver = FakeDriver(home)
        val result = run(
            handler(
                driver = driver,
                evidence = { _, _ -> evidence++ },
                governance = { _, _, _, _, _ ->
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
        "--param", "product_title=500ml*3瓶",
        *extra,
        "--json",
    )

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
            governance = A11yFlowGovernance::evaluate,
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
        val driver = FakeDriver(checkoutPage)
        val handler = handler(driver = driver)

        // 任务选择 ¥100，契约声明 ≤¥50，渠道未知（结算到确认页）：
        // 真正生效上限取小 = ¥50，¥40 的确认页实付可以通过金额闸门。
        val result = run(handler, *orderArgs("checkout_to_confirm", "--param", "max_amount=100"))

        assertEquals(result.output, 0, result.exitCode)
        val data = JSONObject(result.output).getJSONObject("data")
        assertEquals(4000, data.getInt("amount_cents"))
        assertEquals(5000, data.getLong("effective_max_cents"))
        assertTrue(driver.acts > 0)

        // 非正数仍然直接拒绝，不进入任何页面动作。
        val zeroDriver = FakeDriver(checkoutPage)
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
            driver = FakeDriver(checkoutPage),
            channelLimitCents = 3000L,
        )

        val result = run(handler, *orderArgs("checkout_to_confirm", "--param", "max_amount=50"))

        assertEquals(4, result.exitCode)
        assertEquals(
            "E_FLOW_AMOUNT_EXCEEDED",
            JSONObject(result.output).getJSONObject("error").getString("code"),
        )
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
