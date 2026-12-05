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
import kotlinx.serialization.json.jsonArray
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
            put("settled", true)
            put("samples", buildJsonArray { add(JsonPrimitive(items.size)) })
            put("rowsSeen", items.size)
        },
    )

    private fun trainItem(
        trainNo: String,
        seat: String,
        price: String,
        left: String,
        startTime: String = "01:23",
        arriveTime: String = "07:08",
        duration: String = "05:45",
    ): JsonObject = buildJsonObject {
            put("train_no", trainNo)
            put("from_station", "北京南")
            put("to_station", "上海虹桥")
            put("start_time", startTime)
            put("arrive_time", arriveTime)
            put("duration", duration)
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
        assertEquals(3, records.size)
        assertEquals(AuditKind.DECISION, records[0].auditKind)
        val assertion = records.single { it.auditKind == AuditKind.ASSERTION }
        assertEquals("ok", assertion.result)
        // Track the contract instead of pinning a count that changes whenever
        // the contract gains an assertion (v0.4.0 added schedule fields).
        val assertionCount = Json.parseToJsonElement(contractText()).jsonObject
            .getValue("capabilities").jsonArray[0].jsonObject
            .getValue("assertions").jsonArray.size
        assertEquals("assertions:$assertionCount", assertion.approvalRef)
        assertTrue(assertion.afterHash, assertion.afterHash.matches(Regex("[0-9a-f]{64}")))
        val trace = traceOf(ledger)
        assertEquals("ok", trace.result)
        assertEquals("trace:before", trace.beforeHash)
        assertTrue(trace.afterHash, trace.afterHash.matches(Regex("[0-9a-f]{64}")))
        assertEquals("auth:L0:L0_READ", trace.approvalRef)
    }

    @Test
    fun `an empty itemsAll fails the contract result_count assertion`() = runTest {
        val browser = FakeBrowser(
            PairExecution.Completed(
                envelope(
                    RunStatus.OK,
                    buildJsonObject {
                        put("itemsAll", buildJsonArray { })
                        put("settled", true)
                    },
                ),
            ),
        )
        val ledger = AuditLedger(File(tmp.root, "empty.jsonl"))

        val result = PocketAgentRuntime.execute(args, "session-empty", environment(ledger, browser))

        // cn.12306 declares result_count min=1, matching the Python runner:
        // an empty extraction is a contract failure, not "no trains".
        assertFalse(result.output, result.success)
        assertTrue(result.output, result.output.contains(PocketCapabilityErrors.human("E_ASSERTION_FAILED")))
        assertTrue(result.output, result.output.contains("result_count"))
        assertTrue(result.output, result.output.contains("行数 0"))
        val trace = traceOf(ledger)
        assertEquals("assertion_failed", trace.result)
        val assertion = ledger.readAll().single { it.auditKind == AuditKind.ASSERTION }
        assertEquals("failed", assertion.result)
    }

    @Test
    fun `the browser envelope times reach the formatted result`() = runTest {
        val browser = FakeBrowser(
            PairExecution.Completed(
                itemsEnvelope(
                    trainItem(
                        "G123", "二等座", "553", "有",
                        startTime = "06:19", arriveTime = "12:16", duration = "05:57",
                    ),
                ),
            ),
        )
        val ledger = AuditLedger(File(tmp.root, "times.jsonl"))

        val result = PocketAgentRuntime.execute(
            """{"from":"北京南","to":"上海虹桥","date":"$today","max_results":5,"time_range":"06:00-12:00"}""",
            "session-times",
            environment(ledger, browser),
        )

        assertTrue(result.output, result.success)
        assertTrue(result.output, result.output.contains("已按发车时段 06:00-12:00 筛选"))
        assertTrue(result.output, result.output.contains("G123  06:19→12:16（5时57分）"))
    }

    @Test
    fun `a malformed time range is rejected before any browser run`() = runTest {
        val browser = FakeBrowser(
            PairExecution.Completed(itemsEnvelope(trainItem("G123", "二等座", "553", "有"))),
        )
        val ledger = AuditLedger(File(tmp.root, "bad-window.jsonl"))

        val result = PocketAgentRuntime.execute(
            """{"from":"北京南","to":"上海虹桥","date":"$today","time_range":"12:00-06:00"}""",
            "session-bad-window",
            environment(ledger, browser),
        )

        assertFalse(result.success)
        assertTrue(result.output, result.output.contains("参数不完整"))
        assertEquals("a malformed window must not reach the browser", 0, browser.calls)
    }

    @Test
    fun `a departure window fails closed when rows carry no start_time`() = runTest {
        // The contract's assertions only inspect $[0], so the first train has a
        // time and a later row is the one missing it.
        val browser = FakeBrowser(
            PairExecution.Completed(
                itemsEnvelope(
                    trainItem("G123", "二等座", "553", "有", startTime = "06:19"),
                    trainItem("G456", "二等座", "553", "有", startTime = ""),
                ),
            ),
        )
        val ledger = AuditLedger(File(tmp.root, "no-start-time.jsonl"))

        val result = PocketAgentRuntime.execute(
            """{"from":"北京南","to":"上海虹桥","date":"$today","time_range":"06:00-12:00"}""",
            "session-no-start-time",
            environment(ledger, browser),
        )

        assertFalse(result.success)
        assertTrue(result.output, result.output.contains("结果缺少发车时刻"))
    }

    @Test
    fun `an unsettled page keeps its rows but warns and traces unknown`() = runTest {
        val browser = FakeBrowser(
            PairExecution.Completed(
                envelope(
                    RunStatus.OK,
                    buildJsonObject {
                        put("itemsAll", buildJsonArray { add(trainItem("G123", "二等座", "553", "有")) })
                        put("settled", false)
                        put("samples", buildJsonArray {
                            add(JsonPrimitive(1)); add(JsonPrimitive(1)); add(JsonPrimitive(1))
                        })
                        put("rowsSeen", 1)
                    },
                ),
            ),
        )
        val ledger = AuditLedger(File(tmp.root, "unsettled.jsonl"))

        val result = PocketAgentRuntime.execute(args, "session-unsettled", environment(ledger, browser))

        assertTrue(result.output, result.success)
        assertTrue(result.output, result.output.contains("G123"))
        assertTrue("must not silently look complete: ${result.output}", result.output.contains("页面未稳定"))
        assertTrue(result.output, result.output.contains("已取 1 行"))
        assertTrue(result.output, result.output.contains("采样：1→1→1"))
        val trace = traceOf(ledger)
        assertEquals("unknown", trace.result)
    }

    @Test
    fun `a broken train number fails the assertion and names the field`() = runTest {
        // Same shape as the real regression: the extraction still returns a
        // value, but it is not a train number. A broken selector must not pass.
        val browser = FakeBrowser(
            PairExecution.Completed(itemsEnvelope(trainItem("12:49", "二等座", "553", "有"))),
        )
        val ledger = AuditLedger(File(tmp.root, "assertion.jsonl"))

        val result = PocketAgentRuntime.execute(args, "session-assertion", environment(ledger, browser))

        assertFalse(result.output, result.success)
        assertTrue(result.output, result.output.contains(PocketCapabilityErrors.human("E_ASSERTION_FAILED")))
        assertTrue("must name the assertion: ${result.output}", result.output.contains("field_matches"))
        assertTrue("must name the path: ${result.output}", result.output.contains("$[0].train_no"))
        assertTrue("must show the actual value: ${result.output}", result.output.contains("12:49"))
        val trace = traceOf(ledger)
        assertEquals("assertion_failed", trace.result)
        val assertion = ledger.readAll().single { it.auditKind == AuditKind.ASSERTION }
        assertEquals("failed", assertion.result)
    }

    @Test
    fun `an empty extracted train number reports the assertion, not a parse error`() = runTest {
        // This is what a broken train_no selector looks like: the row exists,
        // but the field is empty. The failure must name the field instead of
        // collapsing into the generic E_RESULT_PARSE wording.
        val browser = FakeBrowser(
            PairExecution.Completed(itemsEnvelope(trainItem("", "二等座", "553", "有"))),
        )
        val ledger = AuditLedger(File(tmp.root, "assertion-null.jsonl"))

        val result = PocketAgentRuntime.execute(args, "session-assertion-null", environment(ledger, browser))

        assertFalse(result.output, result.success)
        assertTrue(result.output, result.output.contains(PocketCapabilityErrors.human("E_ASSERTION_FAILED")))
        assertTrue("must name the failing assertion: ${result.output}", result.output.contains("field_present"))
        assertTrue("must name the path: ${result.output}", result.output.contains("$[0].train_no"))
        assertFalse(
            "must not collapse into a parse error: ${result.output}",
            result.output.contains(PocketCapabilityErrors.human("E_RESULT_PARSE")),
        )
        assertEquals("assertion_failed", traceOf(ledger).result)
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