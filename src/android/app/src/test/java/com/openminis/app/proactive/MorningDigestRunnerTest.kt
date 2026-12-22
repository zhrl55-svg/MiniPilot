package com.openminis.app.proactive

import android.content.ContextWrapper
import com.openminis.app.data.model.LLMModel
import com.openminis.app.data.model.ModelEntry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class MorningDigestRunnerTest {
    @Test
    fun `dateLabel formats a yyyy-MM-dd date for the message title`() {
        assertEquals("12月22日", MorningDigestRunner.dateLabel("2026-12-22"))
        assertEquals("1月5日", MorningDigestRunner.dateLabel("2027-01-05"))
    }

    @Test
    fun `sessionModelId uses the underlying model id not the entry uuid`() {
        val entry = ModelEntry(
            providerInstanceId = "p1",
            baseModel = LLMModel(id = "model-abc", displayName = "M", provider = "openai"),
            uuid = "uuid-123",
        )
        assertEquals("model-abc", MorningDigestRunner.sessionModelId(listOf(entry)))
        assertEquals("", MorningDigestRunner.sessionModelId(emptyList()))
    }

    @Test
    fun `maybeRun swallows unexpected failures instead of crashing the process`() = runBlocking {
        assertFalse(MorningDigestRunner.maybeRun(ContextWrapper(null)))
    }
}
