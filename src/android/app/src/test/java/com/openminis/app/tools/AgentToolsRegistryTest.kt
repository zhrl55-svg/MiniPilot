package com.openminis.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [P1-1/P1-2 pocket_capability] The schema the model sees must advertise the
 * new tool and must no longer advertise the retired `train_12306` name. If the
 * old name stayed registered, a model could keep calling a path this change is
 * meant to remove.
 */
class AgentToolsRegistryTest {

    @Test
    fun `registry contains pocket_capability and not train_12306`() {
        val names = AgentTools.makeAgentTools().map { it.name }

        assertTrue("pocket_capability must be registered; saw $names", "pocket_capability" in names)
        assertFalse("train_12306 must not be registered; saw $names", "train_12306" in names)
    }

    @Test
    fun `model visible names never contain two synonyms for one capability`() {
        val names = AgentTools.makeAgentTools().map { it.name }.toSet()
        val aliases = com.openminis.app.assistant.routing.LocalCapabilityCatalog.agentToolNameAliases

        for ((legacy, canonical) in aliases) {
            assertFalse("legacy alias $legacy must not be model-visible", legacy in names)
            assertTrue("canonical alias target $canonical must be model-visible", canonical in names)
        }
        assertEquals(
            "model-visible names must not contain duplicate synonyms",
            names.size,
            names.map { com.openminis.app.assistant.routing.LocalCapabilityCatalog.publicToolNameFor(it) }.toSet().size,
        )
    }
}
