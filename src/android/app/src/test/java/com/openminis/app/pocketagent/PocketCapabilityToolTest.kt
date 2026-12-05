package com.openminis.app.pocketagent

import android.content.Context
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * [P1-1/P1-2 pocket_capability] The tool entry point.
 *
 * Two things must hold after the old direct-HTTP tool was deleted:
 *  - the schema the model sees is the `pocket_capability` one and advertises a
 *    real departure-time filter backed by the contract's start_time column;
 *  - `execute` is a thin delegation into the governed runtime, so the only
 *    wording a caller can get back is the error table's. The retired tool
 *    answered missing stations with its own sentence, so the assertion below
 *    fails if any old path is still reachable.
 */
@RunWith(RobolectricTestRunner::class)
class PocketCapabilityToolTest {

    @Test
    fun `definition exposes time_range as a supported departure filter`() {
        val definition = PocketCapabilityTool.definition()

        assertEquals("pocket_capability", definition.name)
        assertEquals(
            listOf("tool_title", "from", "to", "date", "max_results", "only_available", "time_range"),
            definition.propertyOrdering,
        )
        assertEquals(
            setOf("tool_title", "from", "to", "date", "max_results", "only_available", "time_range"),
            definition.parameters.keys,
        )
        val timeRange = definition.parameters.getValue("time_range")
        assertEquals("string", timeRange.type)
        assertTrue(timeRange.description, timeRange.description.contains("start_time falls"))
        assertEquals(listOf("tool_title", "from", "to"), definition.required)
        assertTrue(definition.description.contains("Read-only"))
        assertTrue(
            "must tell the model not to browse to verify: ${definition.description}",
            definition.description.contains("do not re-query the ticket page"),
        )
        assertTrue(
            "must advertise the new time fields: ${definition.description}",
            definition.description.contains("departure/arrival times and duration"),
        )
    }

    @Test
    fun `legacy alias is dispatch only and differs from the advertised name`() {
        assertEquals("train_12306", PocketCapabilityTool.LEGACY_ALIAS)
        assertFalse(PocketCapabilityTool.NAME == PocketCapabilityTool.LEGACY_ALIAS)
    }

    @Test
    fun `execute delegates to the governed runtime`() = runTest {
        val context: Context = RuntimeEnvironment.getApplication()

        // `to` is missing, so the runtime rejects at step 1 (parameter parse)
        // before any asset read, audit write or network access.
        val result = PocketCapabilityTool.execute(
            context,
            """{"tool_title":"查车票","from":"北京南"}""",
            "session-a",
        )

        assertFalse(result.success)
        assertEquals(PocketCapabilityErrors.human("E_CAPABILITY_PARAMS"), result.output)
        assertEquals("查车票", result.toolTitle)
    }
}
