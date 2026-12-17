package com.openminis.app.pocketagent

import java.io.File
import com.openminis.app.a11yflow.DeviceExecutionLock
import com.openminis.app.network.NetworkSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import pocketagent.auth.AuditKind
import pocketagent.auth.AuditLedger
import pocketagent.auth.AuthLevel

/**
 * [P1-1/P1-2 pocket_capability] Governance regressions for
 * [PocketAgentRuntime.execute], exercised through the internal
 * [PocketAgentRuntime.RuntimeEnvironment] seam so no WebView/Context is
 * needed (Task 5 review finding: precheck alone did not execute the gates).
 *
 * Covered here:
 *  - a surface-gate rejection writes exactly one DECISION `denied` record and
 *    performs zero station-table access (therefore zero network/execution);
 *  - a second concurrent call fails fast with `E_DEVICE_BUSY` while the first
 *    is still inside the governed pipeline.
 */
class PocketAgentRuntimeGovernanceTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val contractsDir: File
        get() {
            val dir = System.getProperty("pocket.contracts.dir")
                ?: error("pocket.contracts.dir must be set by the Gradle test task")
            return File(dir)
        }

    private fun contractText(): String =
        File(contractsDir, "cn.12306.json").readText(Charsets.UTF_8)

    private fun surfaceText(): String =
        File(contractsDir, ".execution-surface.json").readText(Charsets.UTF_8)

    /** Same drift the PocketSurfacePrecheckTest proves: title changes the hash. */
    private fun tamperedContractText(): String {
        val contract = Json.parseToJsonElement(contractText()).jsonObject
        val tampered = JsonObject(
            contract.toMutableMap().apply {
                put("title", JsonPrimitive(contract.getValue("title").jsonPrimitive.content + "（已篡改）"))
            },
        )
        return tampered.toString()
    }

    private fun ledger(name: String): AuditLedger = AuditLedger(File(tmp.root, name))

    @Test
    fun `proxy gate opens only when the browser route leaves direct`() {
        // [P1-5] The app always points WebViews at the local entry while the
        // network hub is up (Tailscale on => every tag uses the entry), so
        // "an override exists" is not a proxy signal. The gate must read the
        // effective browser route: direct egress (even through the loopback
        // entry) is allowed; Tailscale/proxy routes are refused.
        assertFalse(PocketAgentRuntime.isProxyActive(NetworkSettings()))
        assertFalse(
            PocketAgentRuntime.isProxyActive(
                NetworkSettings(
                    tailscaleEnabled = true,
                    defaultRoute = "direct",
                    scopes = mapOf("browser" to "default"),
                ),
            ),
        )
        assertTrue(PocketAgentRuntime.isProxyActive(NetworkSettings(defaultRoute = "tailscale")))
        assertTrue(
            PocketAgentRuntime.isProxyActive(
                NetworkSettings(scopes = mapOf("browser" to "proxy:A1")),
            ),
        )
    }

    @Test
    fun `surface gate rejection writes one denied decision without touching stations`() = runTest {
        val ledger = ledger("gate.jsonl")
        var stationCalls = 0
        val environment = PocketAgentRuntime.RuntimeEnvironment(
            contractText = tamperedContractText(),
            surfaceText = surfaceText(),
            ledger = ledger,
            proxyActive = { false },
            loadStations = {
                stationCalls++
                error("the station table must not be fetched when the surface gate rejects")
            },
        )

        val result = PocketAgentRuntime.execute(
            """{"from":"北京南","to":"上海虹桥"}""",
            "session-gate",
            environment,
        )

        assertFalse("surface rejection must be a governance failure", result.success)
        assertEquals(PocketCapabilityErrors.human("E_CAPABILITY_CONTEXT"), result.output)
        assertEquals("no station-table access after a gate rejection", 0, stationCalls)

        val records = ledger.readAll()
        assertEquals("exactly one DECISION record and no TRACE", 1, records.size)
        val record = records.single()
        assertEquals(AuditKind.DECISION, record.auditKind)
        assertEquals("denied", record.result)
        assertEquals("surface:E_CAPABILITY_CONTEXT", record.approvalRef)
        assertEquals("cn.12306", record.contractId)
        assertEquals("session-gate", record.sessionId)
        assertEquals(AuthLevel.L0, record.authLevel)
        assertEquals(64, record.paramsDigest.length)
    }

    @Test
    fun `a second concurrent call fails fast with E_DEVICE_BUSY`() = runTest {
        val ledger = ledger("busy.jsonl")
        val stationFetchStarted = CompletableDeferred<Unit>()
        val releaseStationFetch = CompletableDeferred<Unit>()
        val environment = PocketAgentRuntime.RuntimeEnvironment(
            contractText = contractText(),
            surfaceText = surfaceText(),
            ledger = ledger,
            proxyActive = { false },
            loadStations = {
                stationFetchStarted.complete(Unit)
                releaseStationFetch.await()
                listOf(
                    Station("北京南", "VNP", "北京"),
                    Station("上海虹桥", "AOH", "上海"),
                )
            },
        )

        val first = async {
            PocketAgentRuntime.execute(
                """{"from":"北京南","to":"上海虹桥"}""",
                "session-first",
                environment,
            )
        }
        stationFetchStarted.await()

        val second = PocketAgentRuntime.execute(
            """{"from":"北京南","to":"上海虹桥"}""",
            "session-second",
            environment,
        )

        assertFalse(second.success)
        assertEquals(PocketCapabilityErrors.human("E_DEVICE_BUSY"), second.output)

        releaseStationFetch.complete(Unit)
        val firstResult = first.await()
        assertFalse(firstResult.success)
        // The first call walked the governed pipeline up to the (Task 6)
        // BrowserRun seam; it must not have been corrupted by the busy call.
        assertEquals(
            PocketCapabilityErrors.human("E_CAPABILITY_EXECUTOR_UNAVAILABLE"),
            firstResult.output,
        )
    }

    @Test
    fun `external holder of the device lock makes runtime fail fast with E_DEVICE_BUSY`() = runTest {
        val ledger = ledger("external-lock.jsonl")
        var stationCalls = 0
        val environment = PocketAgentRuntime.RuntimeEnvironment(
            contractText = contractText(),
            surfaceText = surfaceText(),
            ledger = ledger,
            proxyActive = { false },
            loadStations = {
                stationCalls++
                error("the station table must not be fetched while the device lock is held elsewhere")
            },
        )

        assertTrue(DeviceExecutionLock.tryAcquire())
        val result = try {
            PocketAgentRuntime.execute(
                """{"from":"北京南","to":"上海虹桥"}""",
                "session-external",
                environment,
            )
        } finally {
            DeviceExecutionLock.release()
        }

        assertFalse(result.success)
        assertEquals(PocketCapabilityErrors.human("E_DEVICE_BUSY"), result.output)
        assertEquals("no execution while another screen task holds the lock", 0, stationCalls)
    }
}