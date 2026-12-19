package com.openminis.app.a11yflow

import android.graphics.PixelFormat
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * JR-09 点击位置可视化叠加层：JVM 侧先固定参数与开关语义，不实例化任何 Android View。
 * LayoutParams 的 flags/type/format/gravity 均为编译期常量，可在 JVM 直接断言。
 */
class AgentPointerOverlayTest {

    @Test
    fun `overlay spec uses accessibility overlay type and never touches input`() {
        val spec = OverlaySpec
        assertEquals(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, spec.TYPE)
        assertEquals(
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            spec.FLAGS,
        )
        assertTrue(spec.FLAGS and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0)
        assertTrue(spec.FLAGS and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE != 0)
        assertEquals(PixelFormat.TRANSLUCENT, spec.FORMAT)
        assertEquals(WindowManager.LayoutParams.MATCH_PARENT, spec.WIDTH)
        assertEquals(WindowManager.LayoutParams.MATCH_PARENT, spec.HEIGHT)
        assertEquals(Gravity.TOP or Gravity.START, spec.GRAVITY)
        assertEquals(0, spec.FIT_INSETS_TYPES)
        assertEquals(
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS,
            spec.CUTOUT_MODE,
        )
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, spec.IMPORTANT_FOR_ACCESSIBILITY)
        assertFalse(spec.CLIP_CHILDREN)
    }

    @Test
    fun `tap pulse lasts 300 milliseconds and scales from a quarter to full`() {
        assertEquals(300L, OverlaySpec.PULSE_DURATION_MS)
        assertEquals(0.25f, OverlaySpec.PULSE_START_SCALE)
        assertEquals(1f, OverlaySpec.PULSE_END_SCALE)
        assertEquals(1f, OverlaySpec.PULSE_START_ALPHA)
        assertEquals(0f, OverlaySpec.PULSE_END_ALPHA)
    }

    @Test
    fun `pointer overlay switch defaults off and tolerates missing or corrupt files`() {
        val root = File(System.getProperty("java.io.tmpdir"), "jr-09-pointer-switch-${System.nanoTime()}")
        root.mkdirs()
        try {
            assertFalse(PointerOverlaySwitchStore.load(File(root, "missing.json")).enabled)
            File(root, "corrupt.json").writeText("not json", Charsets.UTF_8)
            assertFalse(PointerOverlaySwitchStore.load(File(root, "corrupt.json")).enabled)
            File(root, "wrong-type.json").writeText("{\"enabled\":1}", Charsets.UTF_8)
            assertFalse(PointerOverlaySwitchStore.load(File(root, "wrong-type.json")).enabled)

            val target = File(root, "a11y_flow/pointer_overlay.json")
            PointerOverlaySwitchStore.save(target, PointerOverlaySwitch(enabled = true))
            assertTrue(PointerOverlaySwitchStore.load(target).enabled)
            assertTrue(target.isFile)
            PointerOverlaySwitchStore.save(target, PointerOverlaySwitch(enabled = false))
            assertFalse(PointerOverlaySwitchStore.load(target).enabled)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `post tap is gated by the switch and forwards the same coordinates`() {
        val posted = mutableListOf<Pair<Float, Float>>()
        val gate = { enabled: Boolean, x: Float, y: Float ->
            OverlaySpec.postTapWhenEnabled(enabled, x, y) { px, py -> posted.add(px to py) }
        }
        gate(false, 10f, 20f)
        assertTrue(posted.isEmpty())
        gate(true, 10f, 20f)
        assertEquals(listOf(10f to 20f), posted)
    }
}
