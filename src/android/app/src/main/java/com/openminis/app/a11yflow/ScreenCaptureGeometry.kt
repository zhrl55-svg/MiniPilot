package com.openminis.app.a11yflow

import kotlin.math.min
import kotlin.math.roundToInt

/**
 * JR-10: 截图采集尺寸与画面→屏幕坐标换算。纯 JVM 逻辑，不依赖 Android 类型。
 *
 * 采集端长边缩放到 [DEFAULT_MAX_EDGE]，宽高均取偶以兼容常见视频/图像编码；
 * 不足上限的屏幕不放大。scaleX/scaleY 是「物理屏幕 / 采集画面」比例，供
 * 模型按截图坐标点击时换算回物理坐标。
 */
data class CaptureSpec(
    val width: Int,
    val height: Int,
    val scaleX: Float,
    val scaleY: Float,
)

private const val DEFAULT_MAX_EDGE = 1280

fun captureSpec(screenW: Int, screenH: Int, maxEdge: Int = DEFAULT_MAX_EDGE): CaptureSpec {
    require(screenW > 0 && screenH > 0) { "screen size must be positive" }
    require(maxEdge >= 2) { "maxEdge must be >= 2" }

    val longEdge = maxOf(screenW, screenH)
    val shortEdge = minOf(screenW, screenH)
    val scale = min(1f, maxEdge.toFloat() / longEdge)
    // 先取偶再按需回退一档，保证奇数 maxEdge 下长边也不会超过上限。
    val evenMax = maxEdge and 1.inv()
    val scaledLong = (longEdge * scale).roundToInt().coerceAtLeast(2).let { n ->
        if (n <= evenMax) n and 1.inv() else evenMax
    }.coerceAtLeast(2)
    val scaledShort = (shortEdge * scale).roundToInt().and(1.inv()).coerceAtLeast(2)
    val (w, h) = if (screenW >= screenH) scaledLong to scaledShort else scaledShort to scaledLong
    return CaptureSpec(
        width = w,
        height = h,
        scaleX = screenW.toFloat() / w,
        scaleY = screenH.toFloat() / h,
    )
}

/** 把画面坐标换算为物理屏幕坐标；越界/非有限值 fail-closed。 */
fun mapToScreen(x: Float, y: Float, spec: CaptureSpec): Pair<Float, Float> {
    require(spec.width > 0 && spec.height > 0) { "invalid capture spec" }
    require(spec.scaleX.isFinite() && spec.scaleX > 0f && spec.scaleY.isFinite() && spec.scaleY > 0f) {
        "invalid capture scale: ${spec.scaleX}, ${spec.scaleY}"
    }
    require(x.isFinite() && y.isFinite()) { "non-finite capture coordinate" }
    require(x >= 0f && x <= spec.width && y >= 0f && y <= spec.height) {
        "capture coordinate out of bounds: ($x, $y) for ${spec.width}x${spec.height}"
    }
    return x * spec.scaleX to y * spec.scaleY
}
