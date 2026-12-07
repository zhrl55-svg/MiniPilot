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
}
