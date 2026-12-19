package com.openminis.app.a11yflow

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import com.openminis.app.logging.AppLogger
import org.json.JSONObject
import java.io.File

/**
 * JR-09 点击位置可视化叠加层的纯参数描述。只含编译期常量，供 JVM 单测断言，
 * 不依赖 Context / View 实例。flags 集合与 Joyride SkydiveOverlays.layout 一致：
 * 不可聚焦、不可触摸、铺满屏幕，避免抢焦点或拦截输入。
 */
internal object OverlaySpec {
    const val TYPE: Int = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
    const val FLAGS: Int = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
    const val FORMAT: Int = PixelFormat.TRANSLUCENT
    const val WIDTH: Int = WindowManager.LayoutParams.MATCH_PARENT
    const val HEIGHT: Int = WindowManager.LayoutParams.MATCH_PARENT
    const val GRAVITY: Int = Gravity.TOP or Gravity.START
    const val FIT_INSETS_TYPES: Int = 0
    const val CUTOUT_MODE: Int = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    const val IMPORTANT_FOR_ACCESSIBILITY: Int = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    const val CLIP_CHILDREN: Boolean = false
    const val PULSE_DURATION_MS: Long = 300L
    const val PULSE_START_SCALE: Float = 0.25f
    const val PULSE_END_SCALE: Float = 1f
    const val PULSE_START_ALPHA: Float = 1f
    const val PULSE_END_ALPHA: Float = 0f
    const val DOT_RADIUS_DP: Float = 16f
    const val PULSE_RADIUS_DP: Float = 31f

    /** 纯门控：开关关时绝不调用 post；开启时原样转发坐标。 */
    fun postTapWhenEnabled(enabled: Boolean, x: Float, y: Float, post: (Float, Float) -> Unit): Boolean {
        if (!enabled) return false
        post(x, y)
        return true
    }
}

/** JR-09 调试开关，默认 false；文件缺失/损坏按 false 处理，绝不意外打开叠加层。 */
internal data class PointerOverlaySwitch(val enabled: Boolean = false) {
    companion object {
        val DEFAULT = PointerOverlaySwitch(enabled = false)
        const val RELATIVE_PATH = "a11y_flow/pointer_overlay.json"

        fun fromJson(text: String?): PointerOverlaySwitch {
            if (text.isNullOrBlank()) return DEFAULT
            return runCatching {
                val root = JSONObject(text)
                when (val raw = root.opt("enabled")) {
                    is Boolean -> PointerOverlaySwitch(enabled = raw)
                    else -> DEFAULT
                }
            }.getOrDefault(DEFAULT)
        }
    }
}

internal object PointerOverlaySwitchStore {
    fun file(context: Context): File = File(context.filesDir, PointerOverlaySwitch.RELATIVE_PATH)

    fun load(context: Context): PointerOverlaySwitch = load(file(context))

    fun load(file: File): PointerOverlaySwitch {
        if (!file.isFile) return PointerOverlaySwitch.DEFAULT
        return PointerOverlaySwitch.fromJson(runCatching { file.readText(Charsets.UTF_8) }.getOrNull())
    }

    /** 原子写入；调用方是 DEV_TOOLS 调试 RPC。 */
    fun save(file: File, value: PointerOverlaySwitch) {
        file.absoluteFile.parentFile?.mkdirs()
        val temp = File(file.parentFile, "${file.name}.tmp")
        temp.writeText(JSONObject().put("enabled", value.enabled).toString() + "\n", Charsets.UTF_8)
        if (!temp.renameTo(file)) {
            file.delete()
            check(temp.renameTo(file)) { "pointer_overlay.json rename failed" }
        }
    }

    fun save(context: Context, value: PointerOverlaySwitch) = save(file(context), value)
}

/**
 * JR-09 点击位置圆点 + 300ms 脉冲（借鉴 SkydivePointer.press 动画参数）。
 * 单例，依赖 MinisAccessibilityService 的 WindowManager；窗口为
 * TYPE_ACCESSIBILITY_OVERLAY + FLAG_NOT_TOUCHABLE，不拦截触摸也不抢焦点。
 */
internal object AgentPointerOverlay {
    private const val TAG = "AgentPointerOverlay"
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var windowManager: WindowManager? = null
    private var layer: FrameLayout? = null
    private var pulseView: PulseView? = null
    private var pulseAnimator: ValueAnimator? = null

    /** 从后台线程调用安全：View 操作与动画统一切主线程。 */
    fun postTap(x: Float, y: Float) {
        mainHandler.post {
            val view = attachIfNeeded() ?: return@post
            val density = view.resources.displayMetrics.density
            val radius = OverlaySpec.PULSE_RADIUS_DP * density
            pulseAnimator?.cancel()
            view.translationX = x - radius
            view.translationY = y - radius
            view.alpha = OverlaySpec.PULSE_START_ALPHA
            view.scaleX = OverlaySpec.PULSE_START_SCALE
            view.scaleY = OverlaySpec.PULSE_START_SCALE
            pulseAnimator = ValueAnimator.ofFloat(
                OverlaySpec.PULSE_START_SCALE,
                OverlaySpec.PULSE_END_SCALE,
            ).apply {
                duration = OverlaySpec.PULSE_DURATION_MS
                addUpdateListener { animator ->
                    val scale = animator.animatedValue as Float
                    view.scaleX = scale
                    view.scaleY = scale
                    view.alpha = OverlaySpec.PULSE_START_ALPHA +
                        (OverlaySpec.PULSE_END_ALPHA - OverlaySpec.PULSE_START_ALPHA) *
                        (scale - OverlaySpec.PULSE_START_SCALE) /
                        (OverlaySpec.PULSE_END_SCALE - OverlaySpec.PULSE_START_SCALE)
                }
                start()
            }
        }
    }

    /** 流程结束 / 服务销毁调用；幂等，服务不在时静默 no-op。 */
    fun hide() {
        mainHandler.post {
            pulseAnimator?.cancel()
            pulseAnimator = null
            val attached = layer ?: return@post
            val wm = windowManager
            val removed = if (wm == null) {
                // 没有 WindowManager 时只看视图是否已经脱管；脱管才算清理完成。
                attached.parent == null
            } else {
                runCatching {
                    if (attached.parent != null) wm.removeViewImmediate(attached)
                    true
                }.getOrDefault(false)
            }
            if (removed) {
                layer = null
                pulseView = null
                windowManager = null
            } else {
                // 移除失败时保留引用，下一次 hide() / postTap() 还能重试清理。
                AppLogger.warning(TAG, "removeView failed; keeping overlay reference for retry")
            }
        }
    }

    @SuppressLint("InflateParams")
    private fun attachIfNeeded(): PulseView? {
        layer?.let { return pulseView }
        val service = com.openminis.app.accessibility.MinisAccessibilityService.getInstance() ?: return null
        val wm = runCatching { service.getSystemService(Context.WINDOW_SERVICE) as? WindowManager }
            .getOrDefault(null) ?: return null
        val params = WindowManager.LayoutParams(
            OverlaySpec.WIDTH,
            OverlaySpec.HEIGHT,
            OverlaySpec.TYPE,
            OverlaySpec.FLAGS,
            OverlaySpec.FORMAT,
        ).apply {
            gravity = OverlaySpec.GRAVITY
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setFitInsetsTypes(OverlaySpec.FIT_INSETS_TYPES)
                layoutInDisplayCutoutMode = OverlaySpec.CUTOUT_MODE
            }
        }
        val pulse = PulseView(service)
        val container = FrameLayout(service).apply {
            clipChildren = OverlaySpec.CLIP_CHILDREN
            importantForAccessibility = OverlaySpec.IMPORTANT_FOR_ACCESSIBILITY
            isClickable = false
            isFocusable = false
            addView(pulse, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
        }
        val added = runCatching { wm.addView(container, params) }.isSuccess
        if (!added) {
            AppLogger.warning(TAG, "addView failed; pointer overlay stays off")
            return null
        }
        windowManager = wm
        layer = container
        pulseView = pulse
        return pulse
    }

    /** 单个圆点：实心中心 + 半透明光环；脉冲通过缩放/透明度动画实现。 */
    private class PulseView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val radius = OverlaySpec.PULSE_RADIUS_DP * density
        private val dotRadius = OverlaySpec.DOT_RADIUS_DP * density
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x66FFFFFF
            style = Paint.Style.FILL
        }
        private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = radius
            val cy = radius
            canvas.drawCircle(cx, cy, radius, ring)
            canvas.drawCircle(cx, cy, dotRadius, dot)
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val size = (radius * 2).toInt()
            setMeasuredDimension(size, size)
        }
    }
}
