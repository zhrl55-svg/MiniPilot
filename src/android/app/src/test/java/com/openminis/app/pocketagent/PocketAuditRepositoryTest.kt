package com.openminis.app.pocketagent

import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import pocketagent.auth.ActionType
import pocketagent.auth.AuditDraft
import pocketagent.auth.AuditKind
import pocketagent.auth.AuditLedger
import pocketagent.auth.AuthLevel

/**
 * [P1-4 capability audit] Pure summary/counting rules for the Logs →
 * Capability Audit tab. Uses a real [AuditLedger] on a temp file so the
 * records exercised here are exactly the ones the runtime writes.
 */
class PocketAuditRepositoryTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun draft(
        kind: AuditKind,
        result: String,
        contractId: String = "cn.12306",
    ): AuditDraft = AuditDraft(
        ts = 1_764_800_000_000L,
        sessionId = "session-audit",
        contractId = contractId,
        actionType = ActionType.READ,
        paramsDigest = "digest",
        beforeHash = "before",
        afterHash = "after",
        authLevel = AuthLevel.L0,
        approvalRef = "auth:L0:L0_READ",
        result = result,
        reversible = false,
        auditKind = kind,
    )

    @Test
    fun `summarize counts trace outcomes and decisions separately`() {
        val ledger = AuditLedger(File(tmp.root, "audit.jsonl"))
        ledger.appendBatch(
            listOf(
                draft(AuditKind.DECISION, "ok"),
                draft(AuditKind.TRACE, "ok"),
                draft(AuditKind.TRACE, "failed"),
                draft(AuditKind.TRACE, "unknown", contractId = "cn.other"),
                draft(AuditKind.TRACE, "ok", contractId = "cn.other"),
                draft(AuditKind.DECISION, "denied"),
            ),
        )

        val summary = PocketAuditRepository.summarize(ledger.readAll())

        assertEquals(6, summary.total)
        assertEquals("only TRACE ok is a success", 2, summary.ok)
        assertEquals(1, summary.failed)
        assertEquals(1, summary.unknown)
        assertEquals("DECISION records never feed ok/failed/unknown", 2, summary.decisions)
        assertEquals(mapOf("cn.12306" to 2, "cn.other" to 2), summary.byContract)
    }

    @Test
    fun `summarize treats any non-ok non-failed trace result as unknown`() {
        val records = listOf(
            draft(AuditKind.TRACE, "partial"),
            draft(AuditKind.TRACE, ""),
        ).let { drafts ->
            val ledger = AuditLedger(File(tmp.root, "unknown.jsonl"))
            ledger.appendBatch(drafts)
            ledger.readAll()
        }

        val summary = PocketAuditRepository.summarize(records)

        assertEquals(2, summary.unknown)
        assertEquals(0, summary.ok)
        assertEquals(0, summary.failed)
        assertEquals(0, summary.decisions)
    }

    @Test
    fun `startOfTodayMillis follows the zone midnight boundary`() {
        val zone = ZoneId.of("Asia/Shanghai")

        // 2026-12-04 23:30 in Shanghai == 2026-12-04T15:30Z.
        val late = Instant.parse("2026-12-04T15:30:00Z").toEpochMilli()
        val start = PocketAuditRepository.startOfDayMillis(late, zone)
        assertEquals(Instant.parse("2026-12-03T16:00:00Z").toEpochMilli(), start)

        // 23:59:59.999 still belongs to the same local day.
        assertEquals(start, PocketAuditRepository.startOfDayMillis(Instant.parse("2026-12-04T15:59:59.999Z").toEpochMilli(), zone))

        // 00:00:00 next day starts a fresh boundary.
        assertEquals(start + 86_400_000L, PocketAuditRepository.startOfDayMillis(Instant.parse("2026-12-04T16:00:00Z").toEpochMilli(), zone))

        // The public no-explicit-now overload uses system now in that zone.
        assertEquals(
            LocalDate.now(zone).atStartOfDay(zone).toInstant().toEpochMilli(),
            PocketAuditRepository.startOfTodayMillis(zone),
        )
    }
}