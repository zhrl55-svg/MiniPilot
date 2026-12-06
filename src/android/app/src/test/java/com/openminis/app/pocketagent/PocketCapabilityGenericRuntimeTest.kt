package com.openminis.app.pocketagent

import java.io.File
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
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
import pocketagent.engines.webview.RunStatus

/**
 * Generic-runtime regressions using the internal [PocketAgentRuntime.RuntimeEnvironment]
 * seam: a fake WebView for a douban contract, a fake HTTP fetcher for weather,
 * and two fail-closed cases. No real network, WebView or Android Context.
 */
class PocketCapabilityGenericRuntimeTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun contractsDir(): File {
        val dir = System.getProperty("pocket.contracts.dir")
            ?: error("pocket.contracts.dir must be set by the Gradle test task")
        return File(dir)
    }

    private fun contractText(id: String): String = File(contractsDir(), "$id.json").readText(Charsets.UTF_8)

    private fun surfaceText(): String =
        File(contractsDir(), ".execution-surface.json").readText(Charsets.UTF_8)

    private fun environment(
        ledger: AuditLedger,
        contracts: Map<String, String>,
        browser: StationPairBrowser? = null,
        fetcher: HttpFetcher? = null,
        hostReachable: ((String, Int) -> Boolean)? = null,
    ): PocketAgentRuntime.RuntimeEnvironment = PocketAgentRuntime.RuntimeEnvironment(
        contractText = null,
        surfaceText = surfaceText(),
        ledger = ledger,
        proxyActive = { false },
        stationPairBrowser = browser,
        httpFetcher = fetcher,
        contractTexts = { id -> contracts[id] },
        hostReachable = hostReachable ?: { _, _ -> true },
    )

    private fun okEnvelope(vararg items: JsonObject): String = buildJsonObject {
        put("status", RunStatus.OK.wire)
        put(
            "value",
            buildJsonObject {
                put("itemsAll", buildJsonArray { items.forEach { add(it) } })
                put("items", items.size)
                put("settled", true)
                put("samples", buildJsonArray { add(JsonPrimitive(items.size)) })
                put("rowsSeen", items.size)
            },
        )
    }.toString()

    private class FakeBrowser(private val envelope: String) : StationPairBrowser {
        var calls = 0
        var lastContract: String? = null
        var lastCapability: String? = null
        var lastSite: String? = null
        var lastParams: JsonObject? = null

        override suspend fun run(
            canonicalContract: String,
            capabilityName: String,
            site: String,
            params: JsonObject,
        ): PairExecution {
            calls++
            lastContract = canonicalContract
            lastCapability = capabilityName
            lastSite = site
            lastParams = params
            return PairExecution.Completed(envelope)
        }
    }

    private class FakeFetcher(private val body: String, private val status: Int = 200) : HttpFetcher {
        var calls = 0
        var lastUrl: String? = null

        override suspend fun get(url: String, headers: Map<String, String>, timeoutMs: Long): HttpFetchResult {
            calls++
            lastUrl = url
            return HttpFetchResult(status, body)
        }
    }

    private fun traceOf(ledger: AuditLedger) = ledger.readAll().single { it.auditKind == AuditKind.TRACE }

    @Test
    fun `douban runs through the declared webview engine with a fake browser`() = runTest {
        val item = buildJsonObject {
            put("rank", "1")
            put("title", "肖申克的救赎")
            put("rating", "9.7")
            put("detail_url", "https://movie.douban.com/subject/1292052/")
        }
        val browser = FakeBrowser(okEnvelope(item))
        val ledger = AuditLedger(File(tmp.root, "douban.jsonl"))
        val result = PocketAgentRuntime.execute(
            """{"tool_title":"豆瓣电影","contract_id":"cn.douban.top250"}""",
            "session-douban",
            environment(ledger, mapOf("cn.douban.top250" to contractText("cn.douban.top250")), browser),
        )

        assertTrue(result.output, result.success)
        assertTrue(result.output, result.output.contains("肖申克的救赎"))
        assertTrue(result.output, result.output.contains("cn.douban.top250/list_top250"))
        assertEquals(1, browser.calls)
        assertEquals("list_top250", browser.lastCapability)
        assertEquals("movie.douban.com", browser.lastSite)
        assertEquals(Json.parseToJsonElement(contractText("cn.douban.top250")).jsonObject, Json.parseToJsonElement(browser.lastContract!!))
        assertEquals("ok", traceOf(ledger).result)
    }

    @Test
    fun `weather runs through the declared http engine with a fake fetcher`() = runTest {
        val body = """{"status":"ok","data":{"forecast":[{"ymd":"2026-12-05","week":"周六","type":"晴","high":"高温 10℃","low":"低温 2℃","notice":"ok"}]}}"""
        val fetcher = FakeFetcher(body)
        val ledger = AuditLedger(File(tmp.root, "weather.jsonl"))
        val result = PocketAgentRuntime.execute(
            """{"tool_title":"北京天气","contract_id":"cn.weather.forecast","params":{"city_code":"101010100"}}""",
            "session-weather",
            environment(ledger, mapOf("cn.weather.forecast" to contractText("cn.weather.forecast")), fetcher = fetcher),
        )

        assertTrue(result.output, result.success)
        assertTrue(result.output, result.output.contains("2026-12-05"))
        assertTrue(result.output, result.output.contains("晴"))
        assertEquals(1, fetcher.calls)
        assertEquals("http://t.weather.itboy.net/api/weather/city/101010100", fetcher.lastUrl)
        assertEquals("ok", traceOf(ledger).result)
    }

    @Test
    fun `unknown contract id performs zero execution`() = runTest {
        var browserCalls = 0
        var fetcherCalls = 0
        val ledger = AuditLedger(File(tmp.root, "unknown.jsonl"))
        val result = PocketAgentRuntime.execute(
            """{"tool_title":"未知","contract_id":"cn.not.registered"}""",
            "session-unknown",
            environment(
                ledger,
                emptyMap(),
                browser = object : StationPairBrowser {
                    override suspend fun run(
                        canonicalContract: String,
                        capabilityName: String,
                        site: String,
                        params: JsonObject,
                    ): PairExecution {
                        browserCalls++
                        error("must not execute")
                    }
                },
                fetcher = object : HttpFetcher {
                    override suspend fun get(url: String, headers: Map<String, String>, timeoutMs: Long): HttpFetchResult {
                        fetcherCalls++
                        error("must not execute")
                    }
                },
            ),
        )

        assertFalse(result.success)
        assertEquals(PocketCapabilityErrorText.human("E_CAPABILITY_UNREGISTERED", "cn.not.registered"), result.output)
        assertEquals(0, browserCalls)
        assertEquals(0, fetcherCalls)
        assertTrue(ledger.readAll().isEmpty())
    }

    @Test
    fun `legacy 12306 call still works without contract_id`() = runTest {
        val browser = FakeBrowser(okEnvelope(buildJsonObject { put("{placeholder}", "") }))
        val ledger = AuditLedger(File(tmp.root, "legacy.jsonl"))
        val environment = PocketAgentRuntime.RuntimeEnvironment(
            contractText = contractText("cn.12306"),
            surfaceText = surfaceText(),
            ledger = ledger,
            proxyActive = { false },
            loadStations = {
                listOf(Station("北京南", "VNP", "北京"), Station("上海虹桥", "AOH", "上海"))
            },
            stationPairBrowser = browser,
        )
        // A malformed train row is enough to prove the old top-level slot
        // shape reaches the 12306 execution path; the assertion test below
        // asserts no generic formatter is used.
        val result = PocketAgentRuntime.execute(
            """{"tool_title":"查票","from":"北京南","to":"上海虹桥","date":"2026-12-06"}""",
            "session-legacy",
            environment,
        )

        assertEquals(1, browser.calls)
        assertEquals("query_tickets", browser.lastCapability)
        assertEquals("kyfw.12306.cn", browser.lastSite)
        assertFalse(result.output.contains("cn.12306/query_tickets"))
        assertTrue(browser.lastParams!!.containsKey("from_name"))
    }

    @Test
    fun `empty rows with an unreachable host report a network failure`() = runTest {
        val browser = FakeBrowser(okEnvelope())
        val ledger = AuditLedger(File(tmp.root, "net-down.jsonl"))
        val result = PocketAgentRuntime.execute(
            """{"tool_title":"豆瓣电影","contract_id":"cn.douban.top250"}""",
            "session-net-down",
            environment(
                ledger,
                mapOf("cn.douban.top250" to contractText("cn.douban.top250")),
                browser,
                hostReachable = { _, _ -> false },
            ),
        )

        assertEquals(1, browser.calls)
        assertFalse(result.success)
        assertTrue(
            result.output,
            result.output.startsWith(
                PocketCapabilityErrorText.human("E_NETWORK_UNREACHABLE", "cn.douban.top250"),
            ),
        )
        assertTrue(result.output, result.output.contains("movie.douban.com"))
    }

    @Test
    fun `empty rows with a reachable host stay an assertion failure`() = runTest {
        val browser = FakeBrowser(okEnvelope())
        val ledger = AuditLedger(File(tmp.root, "net-up.jsonl"))
        val result = PocketAgentRuntime.execute(
            """{"tool_title":"豆瓣电影","contract_id":"cn.douban.top250"}""",
            "session-net-up",
            environment(
                ledger,
                mapOf("cn.douban.top250" to contractText("cn.douban.top250")),
                browser,
                hostReachable = { _, _ -> true },
            ),
        )

        assertFalse(result.success)
        assertTrue(
            result.output,
            result.output.startsWith(
                PocketCapabilityErrorText.human("E_ASSERTION_FAILED", "cn.douban.top250"),
            ),
        )
    }
}
