package com.openminis.app.tools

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
}
