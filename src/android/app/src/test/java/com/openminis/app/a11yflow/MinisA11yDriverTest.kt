package com.openminis.app.a11yflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import pocketagent.core.contract.QuickAppLaunchActions

class MinisA11yDriverTest {

    @Test
    fun `launch action must be in the closed allow list`() {
        assertTrue(MinisA11yDriverPolicy.launchActionAllowed(QuickAppLaunchActions.SHORTCUT))
        assertFalse(MinisA11yDriverPolicy.launchActionAllowed("hap://app/com.meituan.waimai"))
        assertFalse(MinisA11yDriverPolicy.launchActionAllowed(null))
        assertFalse(MinisA11yDriverPolicy.launchActionAllowed(""))
    }

    @Test
    fun `tap route prefers node then ancestor then explicit gesture`() {
        assertEquals(
            MinisA11yDriverPolicy.TapRoute.CLICK,
            MinisA11yDriverPolicy.tapRoute(nodeClickable = true, ancestorClickable = false, flowGestureFallback = false),
        )
        assertEquals(
            MinisA11yDriverPolicy.TapRoute.ANCESTOR,
            MinisA11yDriverPolicy.tapRoute(nodeClickable = false, ancestorClickable = true, flowGestureFallback = false),
        )
        assertEquals(
            MinisA11yDriverPolicy.TapRoute.GESTURE,
            MinisA11yDriverPolicy.tapRoute(nodeClickable = false, ancestorClickable = false, flowGestureFallback = true),
        )
        assertEquals(
            MinisA11yDriverPolicy.TapRoute.REJECT,
            MinisA11yDriverPolicy.tapRoute(nodeClickable = false, ancestorClickable = false, flowGestureFallback = false),
        )
    }

    @Test
    fun `gesture fallback never bypasses a clickable ancestor`() {
        assertEquals(
            MinisA11yDriverPolicy.TapRoute.ANCESTOR,
            MinisA11yDriverPolicy.tapRoute(nodeClickable = false, ancestorClickable = true, flowGestureFallback = true),
        )
    }
}
