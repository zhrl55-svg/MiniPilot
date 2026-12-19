package com.openminis.app.a11yflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import pocketagent.engines.a11y.A11yFailureReason

class A11ySessionGuardTest {

    @Test
    fun `touch change asks user and stop terminates`() {
        var epoch = 1L
        var asks = 0
        val guard = A11ySessionGuard(
            touchEpoch = { epoch },
            cancelRequested = { false },
            clock = { 0L },
            deadlineMs = 10_000L,
            askUser = { timeout -> asks++; assertEquals(A11Y_INTERRUPT_TIMEOUT_MS, timeout); true },
        )
        epoch = 2L
        assertEquals(A11yFailureReason.USER_INTERRUPTED, guard.evaluate())
        assertEquals(1, asks)
    }

    @Test
    fun `continue absorbs current touch epoch and does not prompt again`() {
        var epoch = 1L
        var asks = 0
        val guard = A11ySessionGuard(
            touchEpoch = { epoch },
            cancelRequested = { false },
            clock = { 0L },
            deadlineMs = 10_000L,
            askUser = { _ -> asks++; false },
        )
        epoch = 2L
        assertNull(guard.evaluate())
        assertEquals(1, asks)
        // 同一触摸代数不再提示
        assertNull(guard.evaluate())
        assertEquals(1, asks)
        // 之后的新触摸仍需询问
        epoch = 3L
        assertNull(guard.evaluate())
        assertEquals(2, asks)
    }

    @Test
    fun `explicit cancel requested during touch skips prompt`() {
        var epoch = 1L
        var asks = 0
        val guard = A11ySessionGuard(
            touchEpoch = { epoch },
            cancelRequested = { true },
            clock = { 0L },
            deadlineMs = 10_000L,
            askUser = { _ -> asks++; false },
        )
        epoch = 2L
        assertEquals(A11yFailureReason.USER_INTERRUPTED, guard.evaluate())
        assertEquals(0, asks)
    }

    @Test
    fun `ttl returns session timeout after continue`() {
        var epoch = 1L
        var now = 0L
        val guard = A11ySessionGuard(
            touchEpoch = { epoch },
            cancelRequested = { false },
            clock = { now },
            deadlineMs = 100L,
            askUser = { _ -> now = 100L; false },
        )
        epoch = 2L
        assertEquals(A11yFailureReason.SESSION_TIMEOUT, guard.evaluate())
    }

    @Test
    fun `no touch keeps existing cancel and ttl semantics`() {
        var cancel = false
        var now = 0L
        val guard = A11ySessionGuard(
            touchEpoch = { 1L },
            cancelRequested = { cancel },
            clock = { now },
            deadlineMs = 100L,
            askUser = { _ -> error("should not prompt") },
        )
        assertNull(guard.evaluate())
        cancel = true
        assertEquals(A11yFailureReason.USER_INTERRUPTED, guard.evaluate())
        cancel = false
        now = 100L
        assertEquals(A11yFailureReason.SESSION_TIMEOUT, guard.evaluate())
    }
}
