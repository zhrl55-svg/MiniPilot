package com.openminis.app.a11yflow

import android.view.Display
import android.view.accessibility.AccessibilityWindowInfo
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
    fun `foreground package skips system windows when a real app coexists`() {
        // 真机上前台包名会瞬时变成 android（系统窗口），不能让它顶掉真实应用。
        assertEquals(
            "com.huawei.fastapp",
            MinisA11yDriverPolicy.foregroundPackage(listOf("android", "com.huawei.fastapp")),
        )
        // 只有系统窗口时仍退回第一个非空包，保持 out_of_scope 行为。
        assertEquals(
            "com.android.systemui",
            MinisA11yDriverPolicy.foregroundPackage(listOf("com.android.systemui")),
        )
        assertEquals(
            "android",
            MinisA11yDriverPolicy.foregroundPackage(listOf(null, "", "android")),
        )
    }

    @Test
    fun `system package detection covers android systemui and launchers`() {
        assertTrue(MinisA11yDriverPolicy.isSystemPackage("android"))
        assertTrue(MinisA11yDriverPolicy.isSystemPackage("com.android.systemui"))
        assertTrue(MinisA11yDriverPolicy.isSystemPackage("com.huawei.android.launcher"))
        assertTrue(MinisA11yDriverPolicy.isSystemPackage(null))
        assertTrue(MinisA11yDriverPolicy.isSystemPackage(""))
        assertFalse(MinisA11yDriverPolicy.isSystemPackage("com.huawei.fastapp"))
    }

    @Test
    fun `scroll gesture is centered and scales with screen height`() {
        val down = MinisA11yDriverPolicy.scrollGesture(1200, 2640, A11yDirection.DOWN)
        assertEquals(1200 / 2f, down?.x)
        assertEquals(2640 / 2f, down?.startY)
        // 手指方向与内容方向相反：DOWN 向下翻内容，手指必须从下往上滑。
        assertTrue(down!!.endY < down.startY)
        val up = MinisA11yDriverPolicy.scrollGesture(1200, 2640, A11yDirection.UP)
        assertEquals(2640 / 2f, up?.startY)
        assertTrue(up!!.endY > up.startY)
        assertEquals(null, MinisA11yDriverPolicy.scrollGesture(1200, 2640, A11yDirection.LEFT))
        assertEquals(null, MinisA11yDriverPolicy.scrollGesture(1200, 2640, A11yDirection.RIGHT))
        assertEquals(null, MinisA11yDriverPolicy.scrollGesture(1200, 2640, null))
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
    fun `stale_revision_is_detected`() {
        assertFalse(MinisA11yDriverPolicy.isStale(null, "x"))
        assertFalse(MinisA11yDriverPolicy.isStale("a", "a"))
        assertTrue(MinisA11yDriverPolicy.isStale("a", "b"))
    }

    @Test
    fun `scroll delta moves content in the requested direction`() {
        assertTrue(MinisA11yDriverPolicy.scrollDelta(A11yDirection.DOWN) > 0)
        assertTrue(MinisA11yDriverPolicy.scrollDelta(A11yDirection.UP) < 0)
        assertEquals(0, MinisA11yDriverPolicy.scrollDelta(A11yDirection.LEFT))
        assertEquals(0, MinisA11yDriverPolicy.scrollDelta(A11yDirection.RIGHT))
        assertEquals(0, MinisA11yDriverPolicy.scrollDelta(null))
    }

    @Test
    fun sensitive_input_types_are_recognized() {
        // 文本密码 / 可见密码 / 网页密码 / 数字密码：写文本前必须拦下。
        assertTrue(MinisA11yDriverPolicy.sensitiveInputType(0x81))
        assertTrue(MinisA11yDriverPolicy.sensitiveInputType(0x91))
        assertTrue(MinisA11yDriverPolicy.sensitiveInputType(0xe1))
        assertTrue(MinisA11yDriverPolicy.sensitiveInputType(0x12))
        // 普通文本、电话、邮箱、URI、纯数字不是敏感字段。
        assertFalse(MinisA11yDriverPolicy.sensitiveInputType(0x01))
        assertFalse(MinisA11yDriverPolicy.sensitiveInputType(0x03))
        assertFalse(MinisA11yDriverPolicy.sensitiveInputType(0x21))
        assertFalse(MinisA11yDriverPolicy.sensitiveInputType(0x11))
        assertFalse(MinisA11yDriverPolicy.sensitiveInputType(0x10))
    }

    @Test
    fun write_verification_accepts_unobservable_and_matching_text() {
        // 读不到回读值（节点不可刷新/不暴露文本）时放行，只在明确不一致时失败。
        assertTrue(MinisA11yDriverPolicy.writeVerification("a", null))
        assertTrue(MinisA11yDriverPolicy.writeVerification("a", "a"))
        assertFalse(MinisA11yDriverPolicy.writeVerification("a", "b"))
    }

    @Test
    fun device_locked_or_screen_off_is_not_usable() {
        assertTrue(MinisA11yDriverPolicy.deviceUsable(keyguardLocked = false, interactive = true))
        assertFalse(MinisA11yDriverPolicy.deviceUsable(keyguardLocked = true, interactive = true))
        assertFalse(MinisA11yDriverPolicy.deviceUsable(keyguardLocked = false, interactive = false))
        assertFalse(MinisA11yDriverPolicy.deviceUsable(keyguardLocked = true, interactive = false))
    }

    private data class FakeWindow(
        val id: Int,
        val displayId: Int,
        val type: Int,
        val active: Boolean,
    )

    @Test
    fun active_window_in_ineligible_set_is_never_selected() {
        val ime = FakeWindow(1, Display.DEFAULT_DISPLAY, AccessibilityWindowInfo.TYPE_INPUT_METHOD, true)
        val secondary = FakeWindow(2, Display.DEFAULT_DISPLAY + 1, AccessibilityWindowInfo.TYPE_APPLICATION, true)
        val app = FakeWindow(3, Display.DEFAULT_DISPLAY, AccessibilityWindowInfo.TYPE_APPLICATION, false)
        val selection = MinisA11yDriverPolicy.selectEligibleWindows(
            windows = listOf(ime, secondary, app),
            displayId = FakeWindow::displayId,
            type = FakeWindow::type,
            isActive = FakeWindow::active,
        )
        assertEquals(listOf(app), selection.eligible)
        assertEquals(null, selection.active)
        val eligibleIds = selection.eligible.map { it.id }.toSet()
        assertTrue(MinisA11yDriverPolicy.activeRootWindowEligible(3, eligibleIds))
        assertFalse(MinisA11yDriverPolicy.activeRootWindowEligible(1, eligibleIds))

        val activeApp = app.copy(active = true)
        val withActiveApp = MinisA11yDriverPolicy.selectEligibleWindows(
            windows = listOf(ime, secondary, activeApp),
            displayId = FakeWindow::displayId,
            type = FakeWindow::type,
            isActive = FakeWindow::active,
        )
        assertEquals(activeApp, withActiveApp.active)
    }

    @Test
    fun input_method_and_non_default_display_windows_are_not_eligible() {
        assertTrue(
            MinisA11yDriverPolicy.windowEligible(
                displayId = Display.DEFAULT_DISPLAY,
                type = AccessibilityWindowInfo.TYPE_APPLICATION,
            ),
        )
        assertFalse(
            MinisA11yDriverPolicy.windowEligible(
                displayId = Display.DEFAULT_DISPLAY,
                type = AccessibilityWindowInfo.TYPE_INPUT_METHOD,
            ),
        )
        assertFalse(
            MinisA11yDriverPolicy.windowEligible(
                displayId = Display.DEFAULT_DISPLAY + 1,
                type = AccessibilityWindowInfo.TYPE_APPLICATION,
            ),
        )
        assertFalse(
            MinisA11yDriverPolicy.windowEligible(
                displayId = Display.DEFAULT_DISPLAY + 1,
                type = AccessibilityWindowInfo.TYPE_INPUT_METHOD,
            ),
        )
    }
}
