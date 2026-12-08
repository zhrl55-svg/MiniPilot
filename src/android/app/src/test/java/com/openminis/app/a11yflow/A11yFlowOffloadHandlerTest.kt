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
        governance: (String, String, String, String?) -> A11yFlowGovernance.Verdict =
            { _, _, _, _ -> A11yFlowGovernance.Verdict.allow() },
        // 测试默认放行写开关，以便覆盖治理门/订单流程本身；生产默认永远是
        // App 配置里的“关 + 空白名单”，由下面的 write-switch 用例单独钉住。
        writeSwitch: WriteSwitch = WriteSwitch(
            enabled = true,
            allow = setOf("add_to_cart", "checkout_to_confirm"),
        ),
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

    // 真实资产已由用户签署（status=deliverable），本轮验收的治理态就是
    // 「已签署、已 deliverable，但能力未登记到执行面」（G1/G2/G3 未做）。
    // draft/未签字样的用例由 A11yFlowGovernanceTest 用合成契约覆盖。
    @Test
    fun `signed deliverable unregistered contract is rejected by the execution surface`() {
        val audit = mutableListOf<AuditDraft>()
        val driver = FakeDriver(home)
        val surface = File(
            System.getProperty("pocket.contracts.dir") ?: "D:/pocket-agent/contracts",
            ".execution-surface.json",
        ).readText(Charsets.UTF_8)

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
                governance = { _, _, _, _ ->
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
    fun `whitelisting only add_to_cart keeps checkout disabled and add_to_cart reaches governance`() {
        val surface = File(
            System.getProperty("pocket.contracts.dir") ?: "D:/pocket-agent/contracts",
            ".execution-surface.json",
        ).readText(Charsets.UTF_8)
        val handler = handler(
            surface = surface,
            governance = A11yFlowGovernance::evaluate,
            writeSwitch = WriteSwitch(enabled = true, allow = setOf("add_to_cart")),
        )

        // 放行 add_to_cart 后，真正的下一道门仍是执行面登记（A3 才做）。
        val addCart = run(handler, *orderArgs("add_to_cart"))
        assertEquals(3, addCart.exitCode)
        assertEquals(
            "E_CAPABILITY_UNREGISTERED",
            JSONObject(addCart.output).getJSONObject("error").getString("code"),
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
    fun `max_amount above the contract ceiling is rejected before any page action`() {
        val driver = FakeDriver(home)
        val handler = handler(driver = driver)

        val result = run(handler, *orderArgs("checkout_to_confirm", "--param", "max_amount=55"))
        assertEquals(4, result.exitCode)
        assertEquals(
            "E_FLOW_AMOUNT_EXCEEDED",
            JSONObject(result.output).getJSONObject("error").getString("code"),
        )
        assertEquals(0, driver.acts)

        // 契约允许的 ¥50 可以越过金额校验（后续流程失败与否不是本用例的判据）。
        val accepted = run(handler, *orderArgs("checkout_to_confirm", "--param", "max_amount=50"))
        val acceptedCode = JSONObject(accepted.output).optJSONObject("error")?.optString("code")
        assertTrue("¥50 不应被金额上限拒绝，实际=$acceptedCode", acceptedCode != "E_FLOW_AMOUNT_EXCEEDED")
    }
}
