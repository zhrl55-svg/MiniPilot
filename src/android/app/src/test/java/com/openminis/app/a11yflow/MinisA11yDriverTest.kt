package com.openminis.app.a11yflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import pocketagent.core.contract.QuickAppLaunchActions
import pocketagent.engines.a11y.A11yDirection
import pocketagent.engines.a11y.A11yTarget

class MinisA11yDriverTest {

    @Test
    fun `foreground package ignores leading blank roots`() {
        // 店铺页底部悬浮条可能是无包名窗口；快照包名必须取第一个有包名的 root，
        // 不能因为 roots.first() 为空就把整页判成 out_of_scope 并拉起中心。
        assertEquals(
            "com.huawei.fastapp",
            MinisA11yDriverPolicy.foregroundPackage(
                listOf(null, "", "com.huawei.fastapp"),
            ),
        )
        assertEquals(null, MinisA11yDriverPolicy.foregroundPackage(listOf(null, "")))
    }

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
    fun `gesture fallback wins over a clickable ancestor`() {
        assertEquals(
            MinisA11yDriverPolicy.TapRoute.GESTURE,
            MinisA11yDriverPolicy.tapRoute(nodeClickable = false, ancestorClickable = true, flowGestureFallback = true),
        )
    }

    @Test
    fun `explicit ancestor tap wins over gesture fallback for center entry`() {
        assertEquals(
            MinisA11yDriverPolicy.TapRoute.ANCESTOR,
            MinisA11yDriverPolicy.tapRoute(
                nodeClickable = false,
                ancestorClickable = true,
                flowGestureFallback = true,
                flowAncestorTap = true,
            ),
        )
    }

    @Test
    fun `explicit flow gesture wins over a clickable node`() {
        assertEquals(
            MinisA11yDriverPolicy.TapRoute.GESTURE,
            MinisA11yDriverPolicy.tapRoute(nodeClickable = true, ancestorClickable = false, flowGestureFallback = true),
        )
    }

    @Test
    fun `broad clickable ancestor is rejected when gesture is unavailable`() {
        assertEquals(
            MinisA11yDriverPolicy.TapRoute.REJECT,
            MinisA11yDriverPolicy.tapRoute(
                nodeClickable = false,
                ancestorClickable = true,
                flowGestureFallback = false,
                ancestorTooBroad = true,
            ),
        )
    }

    @Test
    fun `visible bounds reject zero area and inverted rects`() {
        assertTrue(MinisA11yDriverPolicy.visibleBounds(0, 0, 1, 1))
        assertFalse(MinisA11yDriverPolicy.visibleBounds(0, 0, 0, 10))
        assertFalse(MinisA11yDriverPolicy.visibleBounds(0, 0, 10, 0))
        assertFalse(MinisA11yDriverPolicy.visibleBounds(10, 10, 0, 20))
        assertFalse(MinisA11yDriverPolicy.visibleBounds(10, 10, 20, 0))
    }

    @Test
    fun `text contains matches product titles and ignores non-matches`() {
        assertTrue(
            MinisA11yDriverPolicy.matchesTarget(
                text = "可口可乐 零度无糖汽水 500g/瓶",
                description = "",
                resourceId = "",
                target = A11yTarget(textContains = "500g"),
            ),
        )
        assertFalse(
            MinisA11yDriverPolicy.matchesTarget(
                text = "可口可乐 零度无糖汽水 888ml/瓶",
                description = "",
                resourceId = "",
                target = A11yTarget(textContains = "500g"),
            ),
        )
        assertFalse(
            MinisA11yDriverPolicy.matchesTarget(
                text = "任意文本",
                description = "",
                resourceId = "",
                target = A11yTarget(),
            ),
        )
    }

    @Test
    fun `scroll delta moves content in the requested direction`() {
        assertTrue(MinisA11yDriverPolicy.scrollDelta(A11yDirection.DOWN) > 0)
        assertTrue(MinisA11yDriverPolicy.scrollDelta(A11yDirection.UP) < 0)
        assertEquals(0, MinisA11yDriverPolicy.scrollDelta(A11yDirection.LEFT))
        assertEquals(0, MinisA11yDriverPolicy.scrollDelta(A11yDirection.RIGHT))
        assertEquals(0, MinisA11yDriverPolicy.scrollDelta(null))
    }
}
