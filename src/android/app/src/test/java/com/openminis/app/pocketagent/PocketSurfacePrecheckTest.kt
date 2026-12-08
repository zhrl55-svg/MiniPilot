package com.openminis.app.pocketagent

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import pocketagent.core.contract.ExecutionSurfaceEntry
import pocketagent.core.contract.ExecutionSurfaceRegistry

/**
 * [P1-1/P1-2 pocket_capability] Surface precheck against the REAL audited
 * contracts, read from the contracts repo through `pocket.contracts.dir`
 * (injected by the Gradle test task — the same files T1 stages into the APK).
 *
 * The registry is built by hand with the public [ExecutionSurfaceEntry]
 * constructor, exactly like the app runtime parses
 * `contracts/.execution-surface.json`: the library's `load(File)` cannot read
 * an Android asset, so the app must not rely on it.
 */
class PocketSurfacePrecheckTest {

    private val contractsDir: File
        get() {
            val dir = System.getProperty("pocket.contracts.dir")
                ?: error("pocket.contracts.dir must be set by the Gradle test task")
            return File(dir)
        }

    private fun contractText(): String =
        File(contractsDir, "cn.12306.json").readText(Charsets.UTF_8)

    private fun registry(): ExecutionSurfaceRegistry {
        val root = Json.parseToJsonElement(
            File(contractsDir, ".execution-surface.json").readText(Charsets.UTF_8),
        ).jsonObject
        val entries = root.getValue("entries").jsonArray.map { element ->
            val obj = element.jsonObject
            ExecutionSurfaceEntry(
                contractId = obj.getValue("contract_id").jsonPrimitive.content,
                site = obj.getValue("site").jsonPrimitive.content,
                capability = obj.getValue("capability").jsonPrimitive.content,
                authLevel = obj.getValue("auth_level").jsonPrimitive.content,
                actionType = obj.getValue("action_type").jsonPrimitive.content,
                contractStatus = obj.getValue("contract_status").jsonPrimitive.content,
                evidenceHash = obj["evidence_hash"]?.jsonPrimitive?.contentOrNull,
                replayEvidenceHash = obj["replay_evidence_hash"]?.jsonPrimitive?.contentOrNull,
                reviewed = obj.getValue("reviewed").jsonPrimitive.content.toBooleanStrict(),
                duplicateFree = obj.getValue("duplicate_free").jsonPrimitive.content.toBooleanStrict(),
                contractHash = obj["contract_hash"]?.jsonPrimitive?.contentOrNull,
            )
        }
        // 写开关默认关：表里的写条目（A3 的美团加购/结算）视为未登记，
        // 只读条目原样保留；否则一条写条目会让整张表失败关闭。
        return ExecutionSurfaceRegistry(initialEntries = ExecutionSurfaceRegistry.admissibleEntries(entries))
    }

    @Test
    fun `precheck allows the audited 12306 contract`() {
        val contract = Json.parseToJsonElement(contractText()).jsonObject
        val canonical = PocketContractCanonicalizer.canonicalJson(contract)

        val decision = PocketAgentRuntime.precheck(registry(), contract, canonical)

        assertTrue("expected the registered cn.12306 contract to pass precheck", decision.allowed)
        assertEquals(null, decision.code)
    }

    @Test
    fun `precheck rejects a contract whose title changed`() {
        val contract = Json.parseToJsonElement(contractText()).jsonObject
        val tampered = JsonObject(
            contract.toMutableMap().apply {
                put("title", JsonPrimitive(contract.getValue("title").jsonPrimitive.content + "（已篡改）"))
            },
        )
        val canonical = PocketContractCanonicalizer.canonicalJson(tampered)

        val decision = PocketAgentRuntime.precheck(registry(), tampered, canonical)

        assertFalse("a contract whose canonical hash drifted must be rejected", decision.allowed)
        assertEquals("E_CAPABILITY_CONTEXT", decision.code)
    }
}