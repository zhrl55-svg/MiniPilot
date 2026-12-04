package com.openminis.app.pocketagent

import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import pocketagent.auth.AuditKind
import pocketagent.auth.AuditLedger
import pocketagent.core.contract.ContractValidator
import pocketagent.core.tool.ToolError
import pocketagent.engines.webview.BrowserRunResult
import pocketagent.engines.webview.RunError
import pocketagent.engines.webview.RunStatus

/**
 * [P1-1/P1-2 pocket_capability] Task 6 regressions: a station pair turns the
 * BrowserRun JSON envelope into `TicketRow`s and the existing loop writes one
 * TRACE per executed pair with result `ok` / `failed` / `unknown`.
 *
 * The tests inject a [StationPairBrowser] fake instead of real WebViews (the
 * Android executor cannot run on a plain JVM), so they cover everything after
 * `PocketToolFacade`: contract params, envelope status handling, row parsing,
 * failure wording, and the TRACE audit fields.
 */
class PocketAgentRuntimeBrowserTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val today: String = LocalDate.now(ZoneId.of("Asia/Shanghai")).toString()
    private val args: String =
        """{"from":"北京南","to":"上海虹桥","date":"$today","max_results":5}"""

    private class FakeBrowser(private val execution: PairExecution) : StationPairBrowser {
        var calls = 0
        var lastCanonicalContract: String? = null
        var lastCapabilityName: String? = null
        var lastSite: String? = null
        var lastParams: JsonObject? = null

        override suspend fun run(
            canonicalContract: String,
            capabilityName: String,
            site: String,
            params: JsonObject,
        ): PairExecution {
            calls++
            lastCanonicalContract = canonicalContract
            lastCapabilityName = capabilityName
            lastSite = site
            lastParams = params
            return execution
        }
    }

    private fun contractsDir(): File {
        val dir = System.getProperty("pocket.contracts.dir")
            ?: error("pocket.contracts.dir must be set by the Gradle test task")
        return File(dir)
    }

    private fun contractText(): String =
        File(contractsDir(), "cn.12306.json").readText(Charsets.UTF_8)

    private fun surfaceText(): String =
        File(contractsDir(), ".execution-surface.json").readText(Charsets.UTF_8)

    private fun environment(ledger: AuditLedger, browser: StationPairBrowser?): PocketAgentRuntime.RuntimeEnvironment =
        PocketAgentRuntime.RuntimeEnvironment(
            contractText = contractText(),
            surfaceText = surfaceText(),
            ledger = ledger,
            proxyActive = { false },
            loadStations = {
                listOf(
                    Station("北京南", "VNP", "北京"),
                    Station("上海虹桥", "AOH", "上海"),
                )
            },
            stationPairBrowser = browser,
        )

    private fun envelope(
        status: RunStatus,
        value: JsonElement?,
        error: RunError? = null,
    ): String = BrowserRunResult(
        ok = status == RunStatus.OK,
        status = status,
        value = value,
        logs = emptyList(),
        navigations = emptyList(),
        err = error,
        ms = 12,
    ).toJson().toString()

    private fun itemsEnvelope(vararg items: JsonObject): String = envelope(
        RunStatus.OK,
        buildJsonObject {
            put("itemsAll", buildJsonArray { items.forEach { add(it) } })
        },
    )

    private fun trainItem(trainNo: String, seat: String, price: String, left: String): JsonObject =
        buildJsonObject {
            put("train_no", trainNo)
            put(
                "seats",
                buildJsonObject {
                    put(
                        seat,
                        buildJsonObject {
                            put("price", price)
                            put("left", left)
                        },
                    )
                },
            )
        }

    private fun traceOf(ledger: AuditLedger) = ledger.readAll().single { it.auditKind == AuditKind.TRACE }

    @Test
    fun `itemsAll becomes ticket rows and an ok trace`() = runTest {
        val browser = FakeBrowser(
            PairExecution.Completed(itemsEnvelope(trainItem("G123", "二等座", "553", "有"))),
        )
        val ledger = AuditLedger(File(tmp.root, "ok.jsonl"))

        val result = PocketAgentRuntime.execute(args, "session-browser", environment(ledger, browser))

        assertTrue(result.output, result.success)
        assertTrue(result.output, result.output.contains("G123"))
        assertEquals(1, browser.calls)
        assertEquals("kyfw.12306.cn", browser.lastSite)
        assertEquals("query_tickets", browser.lastCapabilityName)
        assertEquals("北京南", browser.lastParams?.get("from_name")?.jsonPrimitive?.content)
        assertEquals("VNP", browser.lastParams?.get("from_code")?.jsonPrimitive?.content)
        assertEquals("上海虹桥", browser.lastParams?.get("to_name")?.jsonPrimitive?.content)
        assertEquals("AOH", browser.lastParams?.get("to_code")?.jsonPrimitive?.content)
        assertEquals(today, browser.lastParams?.get("date")?.jsonPrimitive?.content)
        assertEquals(
            PocketContractCanonicalizer.canonicalJson(
                Json.parseToJsonElement(contractText()).jsonObject,
            ),
            browser.lastCanonicalContract,
        )
        // The exact string handed to PocketToolFacade.executeCapability must
        // pass its internal ContractValidator, or every real run would be
        // refused before a WebView is even started.
        val validation = ContractValidator.validate(browser.lastCanonicalContract!!)
        assertTrue(validation.errors.joinToString { "${it.path}:${it.code}" }, validation.ok)

        val records = ledger.readAll()
        assertEquals(2, records.size)
        assertEquals(AuditKind.DECISION, records[0].auditKind)
        val trace = traceOf(ledger)
        assertEquals("ok", trace.result)
        assertEquals("trace:before", trace.beforeHash)
        assertTrue(trace.afterHash, trace.afterHash.matches(Regex("[0-9a-f]{64}")))
        assertEquals("auth:L0:L0_READ", trace.approvalRef)
    }

    @Test
    fun `an empty itemsAll is a successful query with an ok trace`() = runTest {
        val browser = FakeBrowser(
            PairExecution.Completed(
                envelope(RunStatus.OK, buildJsonObject { put("itemsAll", buildJsonArray { }) }),
            ),
        )
        val ledger = AuditLedger(File(tmp.root, "empty.jsonl"))

        val result = PocketAgentRuntime.execute(args, "session-empty", environment(ledger, browser))

        assertTrue(result.output, result.success)
        assertTrue(result.output, result.output.contains("没有查到符合条件的车次"))
        val trace = traceOf(ledger)
        assertEquals("ok", trace.result)
        assertTrue(trace.afterHash, trace.afterHash.matches(Regex("[0-9a-f]{64}")))
    }

    @Test
    fun `an unparseable result fails with E_RESULT_PARSE and a failed trace`() = runTest {
        val browser = FakeBrowser(
            PairExecution.Completed(
                envelope(
                    RunStatus.OK,
                    buildJsonObject { put("itemsAll", JsonPrimitive("not-an-array")) },
                ),
            ),
        )
        val ledger = AuditLedger(File(tmp.root, "parse.jsonl"))

        val result = PocketAgentRuntime.execute(args, "session-parse", environment(ledger, browser))

        assertFalse(result.success)
        assertEquals(PocketCapabilityErrors.human("E_RESULT_PARSE"), result.output)
        val trace = traceOf(ledger)
        assertEquals("failed", trace.result)
    }

    @Test
    fun `an unknown browser status is traced as unknown and fails with a timeout`() = runTest {
        val browser = FakeBrowser(
            PairExecution.Completed(
                envelope(
                    RunStatus.UNKNOWN,
                    null,
                    RunError("run timed out after 60000 ms", code = "run_timeout"),
                ),
            ),
        )
        val ledger = AuditLedger(File(tmp.root, "unknown.jsonl"))

        val result = PocketAgentRuntime.execute(args, "session-unknown", environment(ledger, browser))

        assertFalse(result.success)
        assertEquals(PocketCapabilityErrors.human("E_TIMEOUT"), result.output)
        val trace = traceOf(ledger)
        assertEquals("unknown", trace.result)
        assertEquals("trace:before", trace.beforeHash)
        assertTrue(trace.afterHash, trace.afterHash.matches(Regex("[0-9a-f]{64}")))
    }

    @Test
    fun `a facade refusal is traced as failed with the tool error code`() = runTest {
        val browser = FakeBrowser(
            PairExecution.Refused(ToolError("E_CAPABILITY_SCRIPT", "契约能力未生成可执行脚本")),
        )
        val ledger = AuditLedger(File(tmp.root, "refused.jsonl"))

        val result = PocketAgentRuntime.execute(args, "session-refused", environment(ledger, browser))

        assertFalse(result.success)
        assertEquals(PocketCapabilityErrors.human("E_CAPABILITY_SCRIPT"), result.output)
        val trace = traceOf(ledger)
        assertEquals("failed", trace.result)
        assertEquals("trace:before", trace.beforeHash)
    }
}