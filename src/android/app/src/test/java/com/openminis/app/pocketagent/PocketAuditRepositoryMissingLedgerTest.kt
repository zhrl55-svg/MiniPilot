package com.openminis.app.pocketagent

import android.content.Context
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * [P1-4 fix] A fresh install has no ledger file. `AuditLedger.verify()` throws
 * `FileNotFoundException` for that case while `query()` treats it as empty;
 * the audit tab must load an empty, verified day instead of an error page.
 */
@RunWith(RobolectricTestRunner::class)
class PocketAuditRepositoryMissingLedgerTest {

    @Test
    fun `missing ledger loads as an empty day with a verified chain`() {
        val context: Context = RuntimeEnvironment.getApplication()
        val ledgerFile = File(context.filesDir, "pocket-agent/audit/ledger.jsonl")
        if (ledgerFile.exists()) ledgerFile.delete()

        val day = PocketAuditRepository.loadToday(context)

        assertTrue("a fresh install has no records", day.records.isEmpty())
        assertEquals(0, day.summary.total)
        assertEquals(0, day.summary.ok)
        assertEquals(0, day.summary.decisions)
        assertTrue("missing ledger must verify as an empty chain", day.chain.ok)
        assertNull(day.chain.brokenSeq)
    }
}