package com.openminis.app.debug

import android.content.Context
import com.openminis.app.BuildConfig
import com.openminis.app.pocketagent.PocketAgentRuntime
import com.openminis.app.pocketagent.PocketAuditRepository
import org.json.JSONArray
import org.json.JSONObject

/**
 * [T-034/N2] Read-only machine view of the governed pocket audit ledger.
 *
 * This RPC never appends, rotates, clears or rewrites the ledger. `chain.ok`
 * comes from a real `AuditLedger.verify()` pass, never a constant.
 */
internal object PocketAuditDebugMethods {

    val specs: List<DebugMethodRegistry.MethodSpec> = listOf(
        DebugMethodRegistry.MethodSpec(
            name = "debug.pocket.audit",
            description = "[T-034/N2] Read-only governed pocket audit ledger view: counts, latest records and a real hash-chain verification result. Never writes or rotates the ledger.",
            params = listOf(
                DebugMethodRegistry.ParamSpec("limit", "int", false, 20, "Maximum number of latest records to return (0..500)."),
                DebugMethodRegistry.ParamSpec("since", "long", false, null, "Only include records with ts >= this epoch-millisecond timestamp."),
            ),
            returns = "{count, todayCount, latest:[{seq,ts,kind,level,capability,actionType,result,hash}], chain:{ok,count,brokenAt,detail?}, ledgerPath}",
            example = JSONObject().put("limit", 5),
        ),
    )

    suspend fun dispatch(context: Context, method: String, params: JSONObject): Any {
        if (!BuildConfig.DEV_TOOLS) {
            throw RPCException(-32601, "Method not found: $method. Call 'rpc.discover' to list available methods.")
        }
        return when (method) {
            "debug.pocket.audit" -> audit(context, params)
            else -> throw RPCException(-32601, "Method not found: $method")
        }
    }

    private fun audit(context: Context, params: JSONObject): JSONObject {
        val limit = params.optInt("limit", 20).coerceIn(0, 500)
        val since = if (params.has("since") && params["since"] != JSONObject.NULL) {
            params.optLong("since")
        } else {
            null
        }
        val ledger = PocketAgentRuntime.auditLedger(context)
        val all = ledger.readAll()
        val selected = all.filter { since == null || it.ts >= since }
        val latest = selected.takeLast(limit)
        val chain = PocketAuditRepository.verify(context)
        return JSONObject().apply {
            put("count", all.size)
            put("todayCount", PocketAuditRepository.recordsToday(context).size)
            put("latest", JSONArray(latest.map { record ->
                JSONObject().apply {
                    put("seq", record.seq)
                    put("ts", record.ts)
                    put("kind", record.auditKind.name)
                    put("level", record.authLevel.name)
                    put("capability", record.contractId)
                    put("actionType", record.actionType.name)
                    put("result", record.result)
                    put("hash", record.recordHash)
                }
            }))
            put("chain", JSONObject().apply {
                put("ok", chain.ok)
                put("count", all.size)
                put("brokenAt", if (chain.ok || chain.brokenSeq == null) {
                    JSONObject.NULL
                } else {
                    chain.brokenSeq
                })
                if (!chain.ok) put("detail", chain.detail)
            })
            put("ledgerPath", ledgerPath(context))
        }
    }

    private fun ledgerPath(context: Context): String =
        java.io.File(context.filesDir, "pocket-agent/audit/ledger.jsonl").absolutePath
}
