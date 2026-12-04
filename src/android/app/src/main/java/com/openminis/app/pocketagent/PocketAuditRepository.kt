package com.openminis.app.pocketagent

import android.content.Context
import java.io.FileNotFoundException
import java.time.Instant
import java.time.ZoneId
import pocketagent.auth.AuditFilter
import pocketagent.auth.AuditKind
import pocketagent.auth.AuditRecord
import pocketagent.auth.ChainVerification

/**
 * [P1-4 capability audit] Today's audit counts for the Logs → Capability
 * Audit tab.
 *
 * [ok]/[failed]/[unknown] only count `TRACE` records by `result`; [decisions]
 * counts `DECISION` records; [byContract] counts all `TRACE` records per
 * contract. [total] is every record handed to [PocketAuditRepository.summarize].
 */
data class PocketAuditSummary(
    val total: Int,
    val ok: Int,
    val failed: Int,
    val unknown: Int,
    val decisions: Int,
    val byContract: Map<String, Int>,
)

/** Everything the Capability Audit tab renders for one local day. */
data class PocketAuditDay(
    val records: List<AuditRecord>,
    val summary: PocketAuditSummary,
    val chain: ChainVerification,
)

/**
 * [P1-4 capability audit] Pure read-only summary over the governed ledger.
 * Never writes, clears, or rewrites audit records.
 */
object PocketAuditRepository {

    /** Local midnight for [zone] at the current instant. */
    fun startOfTodayMillis(zone: ZoneId = ZoneId.systemDefault()): Long =
        startOfDayMillis(System.currentTimeMillis(), zone)

    /** Local midnight for [zone] containing [now]; test seam for day boundaries. */
    internal fun startOfDayMillis(now: Long, zone: ZoneId): Long =
        Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
            .atStartOfDay(zone)
            .toInstant()
            .toEpochMilli()

    /** Today's records (from local midnight to now) in ledger order. */
    fun recordsToday(
        context: Context,
        now: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<AuditRecord> =
        PocketAgentRuntime.auditLedger(context)
            .query(AuditFilter(fromTs = startOfDayMillis(now, zone)))

    /**
     * Loads today's records + summary + chain verdict in one pass for the UI.
     * A missing ledger is a fresh install, not an error: the day is empty and
     * the (empty) chain verifies.
     */
    fun loadToday(
        context: Context,
        now: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): PocketAuditDay {
        val records = recordsToday(context, now, zone)
        return PocketAuditDay(
            records = records,
            summary = summarize(records),
            chain = verify(context),
        )
    }

    /**
     * `AuditLedger.verify()` opens the ledger file eagerly and throws
     * `FileNotFoundException` when it does not exist yet (fresh install).
     * `query()`/`readAll()` already treat a missing file as an empty ledger,
     * so verification must behave the same instead of surfacing an exception
     * to the audit tab. A real chain break still comes back as `ok=false`.
     */
    fun verify(context: Context): ChainVerification =
        try {
            PocketAgentRuntime.auditLedger(context).verify()
        } catch (missing: FileNotFoundException) {
            ChainVerification(true)
        }

    fun summarize(records: List<AuditRecord>): PocketAuditSummary {
        var ok = 0
        var failed = 0
        var unknown = 0
        var decisions = 0
        val byContract = LinkedHashMap<String, Int>()
        for (record in records) {
            when (record.auditKind) {
                AuditKind.TRACE -> {
                    when (record.result) {
                        "ok" -> ok++
                        "failed" -> failed++
                        else -> unknown++
                    }
                    byContract[record.contractId] = (byContract[record.contractId] ?: 0) + 1
                }

                AuditKind.DECISION -> decisions++
            }
        }
        return PocketAuditSummary(
            total = records.size,
            ok = ok,
            failed = failed,
            unknown = unknown,
            decisions = decisions,
            byContract = byContract,
        )
    }
}