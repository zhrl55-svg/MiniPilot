package com.openminis.app.debug

import com.openminis.app.pocketagent.PocketAgentRuntime
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import pocketagent.auth.ActionType
import pocketagent.auth.AuditDraft
import pocketagent.auth.AuditKind
import pocketagent.auth.AuditLedger
import pocketagent.auth.AuthLevel

/** [T-034/N2] The RPC must expose a real chain verdict, not a constant. */
@RunWith(RobolectricTestRunner::class)
class PocketAuditDebugMethodsTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var ledgerFile: File

    @Before
    fun setUp() {
        ledgerFile = File(context.filesDir, "pocket-agent/audit/ledger.jsonl")
        ledgerFile.parentFile?.mkdirs()
        ledgerFile.delete()
    }

    private fun draft(result: String) = AuditDraft(
        ts = System.currentTimeMillis(),
        sessionId = "t034-session",
        contractId = "cn.12306",
        actionType = ActionType.READ,
        paramsDigest = "digest",
        beforeHash = "before",
        afterHash = "after",
        authLevel = AuthLevel.L0,
        approvalRef = "auth:L0:L0_READ",
        result = result,
        reversible = false,
        auditKind = AuditKind.DECISION,
    )

    @Test
    fun `audit RPC reports ok for an intact ledger`() = runBlocking {
        val ledger = PocketAgentRuntime.auditLedger(context)
        ledger.appendBatch(listOf(draft("ok"), draft("ok")))
        val result = PocketAuditDebugMethods.dispatch(
            context,
            "debug.pocket.audit",
            JSONObject().put("limit", 5),
        ) as JSONObject

        assertEquals(2, result.getInt("count"))
        assertEquals(2, result.getJSONObject("chain").getInt("count"))
        assertTrue(result.getJSONObject("chain").getBoolean("ok"))
        assertTrue(
            "brokenAt must be absent or null when the chain is intact",
            !result.getJSONObject("chain").has("brokenAt") ||
                result.getJSONObject("chain").isNull("brokenAt"),
        )
        assertEquals(2, result.getJSONArray("latest").length())
        assertEquals("DECISION", result.getJSONArray("latest").getJSONObject(0).getString("kind"))
        assertTrue(
            result.getString("ledgerPath"),
            result.getString("ledgerPath").replace('\\', '/').endsWith("pocket-agent/audit/ledger.jsonl"),
        )
    }

    @Test
    fun `audit RPC reports the tampered seq as brokenAt`() = runBlocking {
        val ledger = PocketAgentRuntime.auditLedger(context)
        ledger.appendBatch(listOf(draft("ok"), draft("ok"), draft("ok")))
        val lines = ledgerFile.readLines(Charsets.UTF_8).toMutableList()
        val tampered = JSONObject(lines[1])
        tampered.put("result", "tampered")
        lines[1] = tampered.toString()
        ledgerFile.writeText(lines.joinToString("\n", postfix = "\n"), Charsets.UTF_8)

        val result = PocketAuditDebugMethods.dispatch(
            context,
            "debug.pocket.audit",
            JSONObject().put("limit", 5),
        ) as JSONObject

        assertFalse(result.getJSONObject("chain").getBoolean("ok"))
        assertEquals(2L, result.getJSONObject("chain").getLong("brokenAt"))
        assertEquals(3, result.getInt("count"))
    }
}
