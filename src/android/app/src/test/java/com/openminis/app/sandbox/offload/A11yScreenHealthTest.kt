package com.openminis.app.sandbox.offload

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [m-20270102-003] P0-1 R2：a11y 屏幕健康状态（按包名）。
 */
class A11yScreenHealthTest {

    @Test
    fun `unknown package is UNKNOWN`() {
        A11yScreenHealth.clear()
        assertEquals(A11yScreenHealth.State.UNKNOWN, A11yScreenHealth.stateOf("com.example.never"))
    }

    @Test
    fun `latest recorded state wins per package`() {
        A11yScreenHealth.clear()
        A11yScreenHealth.recordBlind("com.tencent.mm")
        assertEquals(A11yScreenHealth.State.BLIND, A11yScreenHealth.stateOf("com.tencent.mm"))
        A11yScreenHealth.recordHealthy("com.tencent.mm")
        assertEquals(A11yScreenHealth.State.HEALTHY, A11yScreenHealth.stateOf("com.tencent.mm"))
        A11yScreenHealth.recordStalled("com.android.settings")
        assertEquals(A11yScreenHealth.State.STALLED, A11yScreenHealth.stateOf("com.android.settings"))
        // Other packages are unaffected.
        assertEquals(A11yScreenHealth.State.HEALTHY, A11yScreenHealth.stateOf("com.tencent.mm"))
        A11yScreenHealth.clear()
    }

    @Test
    fun `blank package names are ignored`() {
        A11yScreenHealth.clear()
        A11yScreenHealth.recordBlind("   ")
        assertEquals(A11yScreenHealth.State.UNKNOWN, A11yScreenHealth.stateOf(""))
    }
}
