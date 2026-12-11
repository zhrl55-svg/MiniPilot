package com.openminis.app.pocketagent

import java.io.File
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import pocketagent.auth.AuditKind
import pocketagent.auth.AuditLedger
import pocketagent.core.contract.ExecutionSurfaceRegistry
import pocketagent.core.contract.WritePolicy
import pocketagent.engines.webview.BrowserRunResult
import pocketagent.engines.webview.RunError
import pocketagent.engines.webview.RunStatus

/**
 * T-037: the L2 write loop around a contract capability.
 *
 * The surface entry is synthesized as `deliverable` because the real
 * `cn.douban.want` fixture is deliberately draft (no write evidence exists
 * before the first user-approved write). That is the same governance boundary
 * the real device run hits; these tests prove the layers above it: the write
 * switch admits the capability, the authorizer asks for confirmation, denial
 * writes a DECISION and performs zero execution, approval runs once, and the
 * undo capability is a separate governed call.
 */
class PocketAgentRuntimeWriteTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val contractId = "cn.douban.want"

    private class FakeBrowser(private val execution: PairExecution) : StationPairBrowser {
        var calls = 0
        override suspend fun run(
            canonicalContract: String,
            capabilityName: String,
            site: String,
            params: JsonObject,
        ): PairExecution {
            calls++
            return execution
        }
    }

    private fun contractsDir(): File =
        File(
            System.getProperty("pocket.contracts.dir")
                ?: error("pocket.contracts.dir must be set by the Gradle test task"),
        )

    private fun rawContract(): JsonObject =
        Json.parseToJsonElement(
            File(contractsDir(), "$contractId.json").readText(Charsets.UTF_8),
        ).jsonObject

    /** Deliverable copy used only to exercise the post-surface write path. */
    private fun deliverableContractText(): String {
        val hash = "a".repeat(64)
        val contract = JsonObject(
            rawContract().toMutableMap().apply {
                put("status", JsonPrimitive("deliverable"))
                put(
                    "evidence",
                    buildJsonObject {
                        put("ref", JsonPrimitive("evidence/test-write.json"))
                        put("captured_at", JsonPrimitive("2026-12-11T17:00:00+08:00"))
                        put("hash", JsonPrimitive(hash))
                    },
                )
                put(
                    "replay",
                    buildJsonObject {
                        put("pass", JsonPrimitive(true))
                        put("rows", JsonPrimitive(1))
                        put("ms", JsonPrimitive(1))
                        put("evidence_hash", JsonPrimitive(hash))
                    },
                )
                put(
                    "review",
                    buildJsonObject {
                        put("by", JsonPrimitive("minipilot"))
                        put("at", JsonPrimitive("2026-12-11T17:00:00+08:00"))
                        put("items", JsonArray(listOf(JsonPrimitive("t037-test"))))
                    },
                )
            },
        )
        return contract.toString()
    }

    private fun surfaceText(contractText: String): String {
        val hash = "a".repeat(64)
        val contractHash = ExecutionSurfaceRegistry.contractHash(contractText)
        fun entry(capability: String) = buildJsonObject {
            put("contract_id", contractId)
            put("site", "movie.douban.com")
            put("capability", capability)
            put("auth_level", "L2")
            put("action_type", "submit")
            put("contract_status", "deliverable")
            put("evidence_hash", hash)
            put("replay_evidence_hash", hash)
            put("reviewed", true)
            put("duplicate_free", true)
            put("contract_hash", contractHash)
        }
        return buildJsonObject {
            put("schema_version", 1)
            put("entries", buildJsonArray {
                add(entry("mark_want"))
                add(entry("undo_mark_want"))
            })
        }.toString()
    }

    private fun environment(
        ledger: AuditLedger,
        browser: StationPairBrowser?,
        confirmed: Boolean,
        onConfirm: (CapabilityWriteConfirmation) -> Unit = {},
    ): PocketAgentRuntime.RuntimeEnvironment {
        val contractText = deliverableContractText()
        return PocketAgentRuntime.RuntimeEnvironment(
            contractText = null,
            surfaceText = surfaceText(contractText),
            ledger = ledger,
            proxyActive = { false },
            stationPairBrowser = browser,
            contractTexts = { id -> contractText.takeIf { id == contractId } },
            writePolicy = WritePolicy(
                enabled = true,
                allow = setOf("mark_want", "undo_mark_want"),
            ),
            confirmWrite = { request ->
                onConfirm(request)
                confirmed
            },
        )
    }

    private fun envelope(status: RunStatus, text: String?, code: String? = null): String =
        BrowserRunResult(
            ok = status == RunStatus.OK,
            status = status,
            value = text?.let {
                buildJsonObject {
                    put(
                        "itemsAll",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("button_text", JsonPrimitive(it))
                                    put("button_class", JsonPrimitive("j a_show_wish colbutt ll"))
                                    put("logged_out", JsonPrimitive(false))
                                },
                            )
                        },
                    )
                    put("count", JsonPrimitive(1))
                }
            },
            logs = emptyList(),
            navigations = emptyList(),
            err = code?.let { RunError("script failed", code = it) },
            ms = 1,
        ).toJson().toString()

    private val markArgs =
        """{"tool_title":"标记想看","contract_id":"cn.douban.want","capability":"mark_want","params":{"subject_id":"1292052"}}"""
    private val undoArgs =
        """{"tool_title":"撤销想看","contract_id":"cn.douban.want","capability":"undo_mark_want","params":{"subject_id":"1292052"}}"""

    @Test
    fun `denial writes a denied decision and never runs the browser`() = runTest {
        val ledger = AuditLedger(File(tmp.root, "deny.jsonl"))
        val browser = FakeBrowser(PairExecution.Completed(envelope(RunStatus.OK, "已想看")))
        var seen: CapabilityWriteConfirmation? = null

        val result = PocketAgentRuntime.execute(
            markArgs,
            "session-deny",
            environment(ledger, browser, confirmed = false) { seen = it },
        )

        assertFalse(result.success)
        assertEquals(PocketCapabilityErrorText.human("E_USER_DENIED", contractId), result.output)
        assertEquals("denial must perform zero execution", 0, browser.calls)
        assertEquals("mark_want", seen?.capability)
        assertTrue("confirm card must show the undo path", seen?.undoDescription?.contains("再次点击") == true)

        val record = ledger.readAll().single()
        assertEquals(AuditKind.DECISION, record.auditKind)
        assertEquals("denied", record.result)
        assertEquals("confirm:denied", record.approvalRef)
        assertEquals(contractId, record.contractId)
        assertEquals("session-deny", record.sessionId)
    }

    @Test
    fun `approval runs once and traces the write`() = runTest {
        val ledger = AuditLedger(File(tmp.root, "approve.jsonl"))
        val browser = FakeBrowser(PairExecution.Completed(envelope(RunStatus.OK, "已想看")))

        val result = PocketAgentRuntime.execute(
            markArgs,
            "session-approve",
            environment(ledger, browser, confirmed = true),
        )

        assertTrue(result.output, result.success)
        assertTrue(result.output, result.output.contains("已想看"))
        assertEquals(1, browser.calls)
        val records = ledger.readAll()
        assertTrue(records.any { it.auditKind == AuditKind.DECISION && it.result == "ok" })
        val trace = records.single { it.auditKind == AuditKind.TRACE }
        assertEquals("ok", trace.result)
        assertEquals("confirm:approved", trace.approvalRef)
    }

    @Test
    fun `undo is a separate governed write`() = runTest {
        val ledger = AuditLedger(File(tmp.root, "undo.jsonl"))
        val browser = FakeBrowser(PairExecution.Completed(envelope(RunStatus.OK, "想看")))

        val result = PocketAgentRuntime.execute(
            undoArgs,
            "session-undo",
            environment(ledger, browser, confirmed = true),
        )

        assertTrue(result.output, result.success)
        assertTrue(result.output, result.output.contains("想看"))
        assertEquals(1, browser.calls)
        val trace = ledger.readAll().single { it.auditKind == AuditKind.TRACE }
        assertEquals("confirm:approved", trace.approvalRef)
    }

    @Test
    fun `precondition failure is surfaced without a trace`() = runTest {
        val ledger = AuditLedger(File(tmp.root, "login.jsonl"))
        val browser = FakeBrowser(
            PairExecution.Completed(
                envelope(RunStatus.FAILED, null, code = "E_NEEDS_LOGIN"),
            ),
        )

        val result = PocketAgentRuntime.execute(
            markArgs,
            "session-login",
            environment(ledger, browser, confirmed = true),
        )

        assertFalse(result.success)
        assertTrue(result.output, result.output.contains("登录"))
        assertEquals(1, browser.calls)
        assertTrue(ledger.readAll().none { it.auditKind == AuditKind.TRACE && it.result == "ok" })
    }
}
