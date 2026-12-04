package com.openminis.app.pocketagent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import pocketagent.auth.ActionType
import pocketagent.auth.AuditKind
import pocketagent.auth.AuditRecord
import pocketagent.auth.AuthLevel
import pocketagent.auth.ChainVerification

/**
 * [P1-4 capability audit] The exported HTML must stay a single static page,
 * carry the summary/chain verdict, and escape every dynamic value.
 */
class PocketAuditHtmlTest {

    private fun record(
        seq: Long,
        contractId: String = "cn.12306",
        kind: AuditKind = AuditKind.TRACE,
        result: String = "ok",
        recordHash: String = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
    ): AuditRecord = AuditRecord(
        seq = seq,
        ts = 1_764_800_000_000L + seq * 1_000L,
        sessionId = "session-audit",
        contractId = contractId,
        actionType = ActionType.READ,
        paramsDigest = "digest",
        beforeHash = "before",
        afterHash = "after",
        authLevel = AuthLevel.L0,
        auditKind = kind,
        approvalRef = "auth:L0:L0_READ",
        result = result,
        reversible = false,
        undoRef = null,
        evidenceRef = null,
        prevRecordHash = "",
        recordHash = recordHash,
    )

    private fun render(
        records: List<AuditRecord>,
        chain: ChainVerification = ChainVerification(true),
    ): String = PocketAuditHtml.render(
        records = records,
        summary = PocketAuditRepository.summarize(records),
        chain = chain,
        generatedAt = 1_764_800_000_000L,
    )

    @Test
    fun `render carries title summary chain and record rows`() {
        val records = listOf(
            record(1),
            record(2, result = "failed"),
            record(3, kind = AuditKind.DECISION, result = "ok"),
        )

        val html = render(records)

        assertTrue(html.contains("<html"))
        assertTrue(html.contains("能力审计"))
        // TRACE total = 2, success = 1, failed = 1, decision = 1.
        assertTrue(html.contains("查询总次数"))
        assertTrue(html.contains("链校验通过"))
        assertTrue(html.contains("cn.12306"))
        assertTrue(html.contains("决策"))
        assertTrue(html.contains("轨迹"))
        // Newest first: record hash prefix is rendered and seq 3 precedes seq 1.
        assertTrue(html.contains("01234567"))
        assertTrue(html.indexOf("data-seq=\"3\"") < html.indexOf("data-seq=\"1\""))
    }

    @Test
    fun `dynamic text is html escaped`() {
        val evil = "cn.<script>alert(\"x&y\")</script>"
        val html = render(
            listOf(record(1, contractId = evil)),
            chain = ChainVerification(false, brokenSeq = 3, detail = "prev hash mismatch"),
        )

        assertTrue(html.contains("&lt;script&gt;"))
        assertTrue(html.contains("&amp;"))
        assertFalse("raw script tag must never survive", html.contains("<script>"))
        assertTrue(html.contains("第 3 条断裂"))
        assertFalse(
            "the failure prefix must not be duplicated inside the alert",
            html.contains("链校验失败：链校验失败："),
        )
        assertTrue(html.contains("<strong>链校验失败：</strong>第 3 条断裂（prev hash mismatch）"))
    }

    @Test
    fun `broken chain without a seq avoids the zero placeholder`() {
        val html = render(
            emptyList(),
            chain = ChainVerification(false, brokenSeq = null, detail = ""),
        )

        assertTrue(html.contains("审计链断裂"))
        assertFalse(html.contains("第 0 条"))
    }

    @Test
    fun `empty records still render a valid page`() {
        val html = render(emptyList())

        assertTrue(html.contains("<html"))
        assertTrue(html.contains("能力审计"))
        assertTrue(html.contains("今天没有能力活动"))
        assertTrue(html.contains("</html>"))
    }
}