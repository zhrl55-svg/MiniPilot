package com.openminis.app.a11yflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Assert.assertThrows

/** JR-10: 采集几何必须与屏幕方向无关，且坐标换算可 fail-closed。 */
class ScreenCaptureGeometryTest {

    @Test
    fun portrait_spec_has_even_dims_and_bounded_long_edge() {
        val spec = captureSpec(1200, 2640)
        assertEquals(0, spec.width % 2)
        assertEquals(0, spec.height % 2)
        assertTrue(spec.height > spec.width)
        assertTrue("长边必须缩放到 <= 1280", spec.height <= 1280)
        assertEquals("长边应尽量贴近上限", 1280, spec.height)
        assertTrue("短边应同比缩放", spec.width in 578..582)
        assertEquals(1200f / spec.width, spec.scaleX, 0.001f)
        assertEquals(2640f / spec.height, spec.scaleY, 0.001f)
    }

    @Test
    fun landscape_swaps_axes() {
        val portrait = captureSpec(1200, 2640)
        val landscape = captureSpec(2640, 1200)
        assertEquals(portrait.height, landscape.width)
        assertEquals(portrait.width, landscape.height)
        assertEquals(2640f / landscape.width, landscape.scaleX, 0.001f)
        assertEquals(1200f / landscape.height, landscape.scaleY, 0.001f)
    }

    @Test
    fun map_to_screen_scales_proportionally() {
        val spec = captureSpec(1200, 2640)
        assertEquals(0f, mapToScreen(0f, 0f, spec).first, 0.001f)
        assertEquals(0f, mapToScreen(0f, 0f, spec).second, 0.001f)
        val center = mapToScreen(spec.width / 2f, spec.height / 2f, spec)
        assertEquals(600f, center.first, 0.001f)
        assertEquals(1320f, center.second, 0.001f)
        val edge = mapToScreen(spec.width.toFloat(), spec.height.toFloat(), spec)
        assertEquals(1200f, edge.first, 0.001f)
        assertEquals(2640f, edge.second, 0.001f)
    }

    @Test
    fun invalid_scale_is_rejected() {
        listOf(
            CaptureSpec(100, 100, 0f, 1f),
            CaptureSpec(100, 100, 1f, -1f),
            CaptureSpec(100, 100, Float.NaN, 1f),
            CaptureSpec(100, 100, 1f, Float.POSITIVE_INFINITY),
        ).forEach { spec ->
            assertThrows(IllegalArgumentException::class.java) { mapToScreen(1f, 1f, spec) }
        }
    }

    @Test
    fun out_of_bounds_is_rejected() {
        val spec = captureSpec(1200, 2640)
        assertThrows(IllegalArgumentException::class.java) { mapToScreen(-1f, 0f, spec) }
        assertThrows(IllegalArgumentException::class.java) { mapToScreen(0f, -1f, spec) }
        assertThrows(IllegalArgumentException::class.java) {
            mapToScreen(spec.width + 1f, 0f, spec)
        }
        assertThrows(IllegalArgumentException::class.java) {
            mapToScreen(0f, spec.height + 1f, spec)
        }
        assertThrows(IllegalArgumentException::class.java) { mapToScreen(Float.NaN, 0f, spec) }
    }
}
