package com.openminis.app.accessibility

import org.junit.Assert.assertEquals
import org.junit.Test

/** [A11yRootFilter] — only the foreground app's window roots reach the CLI. */
class A11yRootFilterTest {

    private val host = "com.openminis.app.dev"

    @Test
    fun ownWindowsAreDroppedWhileAnotherAppIsForeground() {
        val packages = listOf("com.whatsapp", host, "com.whatsapp", null)
        assertEquals(listOf(0, 2, 3), A11yRootFilter.keepIndices(packages, "com.whatsapp", host))
    }

    @Test
    fun ownWindowsAreKeptWhenOwnAppIsForeground() {
        val packages = listOf(host, host)
        assertEquals(listOf(0, 1), A11yRootFilter.keepIndices(packages, host, host))
    }

    @Test
    fun unknownForegroundKeepsOldUnfilteredBehaviour() {
        val packages = listOf("com.whatsapp", host, null)
        assertEquals(listOf(0, 1, 2), A11yRootFilter.keepIndices(packages, null, host))
        assertEquals(listOf(0, 1, 2), A11yRootFilter.keepIndices(packages, " ", host))
    }

    @Test
    fun foregroundMissingFromRootsDropsHostButKeepsOthers() {
        val packages = listOf(host, "com.android.systemui")
        assertEquals(listOf(1), A11yRootFilter.keepIndices(packages, "com.whatsapp", host))
    }

    @Test
    fun onlyHostRootsFallsBackToEverything() {
        val packages = listOf(host)
        assertEquals(listOf(0), A11yRootFilter.keepIndices(packages, "com.whatsapp", host))
    }
}
