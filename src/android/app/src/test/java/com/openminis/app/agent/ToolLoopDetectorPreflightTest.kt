package com.openminis.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [self-improve 2026-12-19 C] A model that sends the same call with only
 * `tool_title` (empty/missing required args) was rejected by preflight and
 * retried 20–25 times before the generic 20-call threshold. Three identical
 * preflight rejections now block the next attempt.
 */
class ToolLoopDetectorPreflightTest {

    private val params = mapOf("tool_title" to "读取文件")

    @Test
    fun `identical preflight failures block after three`() {
        val detector = ToolLoopDetector()
        val msg = "Error: Tool call rejected before execution. Tool 'shell_execute' is missing required parameter(s): command."
        repeat(2) {
            detector.record("shell_execute", params, result = null, errorMessage = msg)
            assertEquals(Level.NONE, detector.check("shell_execute", params).level)
        }
        detector.record("shell_execute", params, result = null, errorMessage = msg)
        val blocked = detector.check("shell_execute", params)
        assertEquals(Level.CRITICAL, blocked.level)
        assertTrue(blocked.message?.contains("preflight") == true)
        assertTrue(blocked.message?.contains("LOOP BLOCKED") == true)
    }

    @Test
    fun `tool_title differences still hash as the same call`() {
        val detector = ToolLoopDetector()
        val msg = "Error: Tool call rejected before execution. missing"
        detector.record("file_write", mapOf("tool_title" to "a"), result = null, errorMessage = msg)
        detector.record("file_write", mapOf("tool_title" to "b"), result = null, errorMessage = msg)
        detector.record("file_write", mapOf("tool_title" to "c"), result = null, errorMessage = msg)
        assertEquals(
            Level.CRITICAL,
            detector.check("file_write", mapOf("tool_title" to "d")).level,
        )
    }
}
