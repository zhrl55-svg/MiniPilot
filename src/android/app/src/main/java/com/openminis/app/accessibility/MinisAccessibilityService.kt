package com.openminis.app.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.InputMethod
import android.view.inputmethod.EditorInfo
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.Path
import android.hardware.HardwareBuffer
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.annotation.RequiresApi
import com.openminis.app.logging.AppLogger
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * MinisAccessibilityService — host-side AccessibilityService backing the
 * `android-a11y-cli` offload command. The user must enable it manually
 * under Settings → Accessibility; we never start it programmatically.
 */
class MinisAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "MinisA11y"
        const val SERVICE_ID = "com.openminis.app/.accessibility.MinisAccessibilityService"
        private const val EVENT_RING_CAP = 1024
        private const val SCREEN_TEXT_MAX_CHARS = 600
        private const val SCREEN_TEXT_MAX_NODES = 300
        private const val SCREEN_TEXT_THROTTLE_MS = 1_500L

        @Volatile
        private var _instance: MinisAccessibilityService? = null

        fun getInstance(): MinisAccessibilityService? = _instance
    }

    data class RecordedEvent(
        val type: String,
        val packageName: String?,
        val className: String?,
        val text: String?,
        val timestamp: Long,
    )

    /** 当前 IME 会话绑定的编辑器；字段带默认值，保持既有调用兼容。 */
    data class ImeBinding(
        val windowId: Int = -1,
        val packageName: String? = null,
        val inputType: Int = 0,
    )

    @Volatile
    private var imeBinding: ImeBinding? = null

    /** API 33+ 输入会话的只读快照，供 driver 校验包名；旧系统恒为 null。 */
    fun currentImeBinding(): ImeBinding? = imeBinding

    // Android 13+ 才由框架调用；旧系统永远不会走到这里。
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    override fun onCreateInputMethod(): InputMethod = object : InputMethod(this) {
        override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
            super.onStartInput(attribute, restarting)
            val focused = runCatching { windows?.firstOrNull { it.isFocused } }.getOrNull()
            imeBinding = if (focused != null && focused.isActive && !attribute.packageName.isNullOrBlank()) {
                ImeBinding(
                    windowId = runCatching { focused.id }.getOrDefault(-1),
                    packageName = attribute.packageName,
                    inputType = attribute.inputType,
                )
            } else {
                null
            }
        }

        override fun onFinishInput() {
            super.onFinishInput()
            imeBinding = null
        }
    }

    private val eventRing = ConcurrentLinkedQueue<RecordedEvent>()
    private val eventListeners = CopyOnWriteArrayList<(RecordedEvent) -> Unit>()

    // [T-android-context-injection] Cheap foreground-app and screen-text
    // caches. The model request path reads these without touching the
    // accessibility tree; captures happen on a background executor and are
    // throttled so content-change storms cannot jank the service.
    @Volatile private var lastActivePackage: String? = null
    @Volatile private var lastScreenText: String? = null
    @Volatile private var lastScreenTextPackage: String? = null
    @Volatile private var lastScreenTextAtMs: Long = 0L
    @Volatile private var lastCaptureRequestAtMs: Long = 0L

    /** 用户触摸代数：每次手指接触屏幕 +1，流程据此打断会话。 */
    @Volatile private var touchEpoch = 0L

    private val screenCaptureExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "minis-a11y-screen-context").apply { isDaemon = true }
    }

    val nodeRegistry: NodeRegistry = NodeRegistry()

    override fun onCreate() {
        super.onCreate()
        _instance = this
        AppLogger.info(TAG, "service created")
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        _instance = this
        // [T-android-a11y-miui-service-failure] Breadcrumb on (re)bind. On OEM
        // ROMs (MIUI etc.) the system kills + rebinds this service repeatedly,
        // surfacing "此服务出现故障"; a connect log lets us correlate a degraded
        // window in stall/diag logs with a kill/rebind. No self-restart logic —
        // remediation is the user whitelisting autostart + battery (see
        // SystemPermissionsScreen OEM guidance).
        AppLogger.info(TAG, "service connected (manufacturer=${android.os.Build.MANUFACTURER})")
        // [T-android-a11y-force-stop-recovery] Latch that the grant existed, so
        // a later absence can be recognized as a revocation rather than a
        // never-configured service. This is the one callback that only fires
        // when the user has genuinely granted it.
        try {
            AccessibilityRecoveryManager.markGranted(this)
            AccessibilityRecoveryManager.refreshRevokedState(this)
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "markGranted failed: ${t.message}")
        }
        refreshWebAccessibilityPreference()
    }

    /**
     * 运行时回滚：按 [A11yWebAccessibilityStore] 的偏好动态置/清
     * `FLAG_REQUEST_ENHANCED_WEB_ACCESSIBILITY`。XML 默认 true，偏好默认 true；
     * 关闭后无需重编译/重装，下一次服务重绑或本方法调用即生效。
     */
    fun refreshWebAccessibilityPreference() {
        val apply = Runnable {
            runCatching {
                val info = serviceInfo ?: return@runCatching
                val enabled = A11yWebAccessibilityStore.load(this).enabled
                val flag = AccessibilityServiceInfo.FLAG_REQUEST_ENHANCED_WEB_ACCESSIBILITY
                info.flags = if (enabled) info.flags or flag else info.flags and flag.inv()
                setServiceInfo(info)
                AppLogger.info(
                    TAG,
                    "enhanced web accessibility enabled=$enabled flags=0x${info.flags.toString(16)}",
                )
            }.onFailure { AppLogger.warning(TAG, "refresh web accessibility failed: ${it.message}") }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            apply.run()
        } else {
            Handler(Looper.getMainLooper()).post(apply)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        // [JR-05] 用户手指接触屏幕即增加 epoch；执行中的流程据此中断会话。
        if (event.eventType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START) touchEpoch++
        // [T-android-context-injection] Foreground app is cheap: every event
        // carries its package. Screen text is captured separately because the
        // tree walk is heavier and must stay off the main thread.
        val eventPackage = event.packageName?.toString()
        if (eventPackage != null && eventPackage != lastActivePackage) {
            lastActivePackage = eventPackage
            lastScreenText = null
            lastScreenTextPackage = null
            lastScreenTextAtMs = 0L
        }
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) {
            maybeCaptureScreenText(eventPackage)
        }
        val rec = RecordedEvent(
            type = AccessibilityEvent.eventTypeToString(event.eventType),
            packageName = event.packageName?.toString(),
            className = event.className?.toString(),
            // [T-a11y-password-redaction] TYPE_VIEW_TEXT_CHANGED carries the
            // typed value. A password event must never enter the ring buffer
            // (which `event watch` and context injection can read).
            text = if (event.isPassword) null
                   else event.text?.joinToString(" ") { it?.toString() ?: "" }?.takeIf { it.isNotBlank() },
            timestamp = System.currentTimeMillis(),
        )
        eventRing.offer(rec)
        while (eventRing.size > EVENT_RING_CAP) eventRing.poll()
        for (listener in eventListeners) {
            try { listener(rec) } catch (_: Throwable) {}
        }
    }

    /** [JR-05] 当前触摸代数；流程开始时采样，变化时视为用户打断。 */
    fun touchEpoch(): Long = touchEpoch

    /** [T-android-context-injection] Last package seen by the service. */
    fun currentPackageName(): String? = lastActivePackage

    /**
     * [T-android-context-injection] Recently captured visible text, or null
     * when it is older than [maxAgeMs]. Never walks the tree here.
     */
    fun cachedScreenText(maxAgeMs: Long = 2 * 60 * 1000L): String? {
        val text = lastScreenText ?: return null
        if (lastScreenTextPackage != lastActivePackage) return null
        return if (System.currentTimeMillis() - lastScreenTextAtMs <= maxAgeMs) {
            text
        } else {
            null
        }
    }

    private fun maybeCaptureScreenText(eventPackage: String?) {
        // Do not feed Minis' own chat/settings UI back into the model.
        if (eventPackage == null || eventPackage == packageName) return
        val now = System.currentTimeMillis()
        if (now - lastCaptureRequestAtMs < SCREEN_TEXT_THROTTLE_MS) return
        lastCaptureRequestAtMs = now
        try {
            screenCaptureExecutor.execute { captureScreenText() }
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "screen text capture schedule failed: ${t.message}")
        }
    }

    private fun captureScreenText() {
        val root = try {
            rootInActiveWindow
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "rootInActiveWindow failed: ${t.message}")
            null
        } ?: return
        try {
            val builder = StringBuilder()
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var visited = 0
            while (queue.isNotEmpty() &&
                visited < SCREEN_TEXT_MAX_NODES &&
                builder.length < SCREEN_TEXT_MAX_CHARS
            ) {
                val node = queue.removeFirst()
                visited++
                // [T-a11y-password-redaction] Password fields may report their
                // contents through AccessibilityNodeInfo.text; this cache is
                // injected into model context, so never let one through.
                // Editable fields are skipped too: their `text` is whatever the
                // user typed (email, search query, sometimes a code), not UI
                // context the assistant needs.
                if (!node.isPassword && !node.isEditable) {
                    val text = node.text?.toString()?.trim().orEmpty()
                        .ifBlank { node.contentDescription?.toString()?.trim().orEmpty() }
                    if (text.isNotBlank()) builder.append(text).append('\n')
                }
                for (i in 0 until node.childCount) {
                    node.getChild(i)?.let { queue.add(it) }
                }
            }
            val captured = builder.toString().trim().take(SCREEN_TEXT_MAX_CHARS)
            if (captured.isNotBlank()) {
                lastScreenText = captured
                lastScreenTextPackage = root.packageName?.toString()
                lastScreenTextAtMs = System.currentTimeMillis()
            }
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "screen text capture failed: ${t.message}")
        }
    }

    override fun onInterrupt() {
        AppLogger.info(TAG, "service interrupted")
    }

    override fun onDestroy() {
        super.onDestroy()
        // [JR-09] 调试用点击叠加层随服务一起消失，避免窗口泄漏。
        com.openminis.app.a11yflow.AgentPointerOverlay.hide()
        if (_instance === this) _instance = null
        imeBinding = null
        eventRing.clear()
        nodeRegistry.clear()
        eventListeners.clear()
        lastActivePackage = null
        lastScreenText = null
        lastScreenTextPackage = null
        lastScreenTextAtMs = 0L
        screenCaptureExecutor.shutdownNow()
        AppLogger.info(TAG, "service destroyed")
    }

    fun snapshotEvents(): List<RecordedEvent> = eventRing.toList()

    fun addEventListener(listener: (RecordedEvent) -> Unit) {
        eventListeners.add(listener)
    }

    fun removeEventListener(listener: (RecordedEvent) -> Unit) {
        eventListeners.remove(listener)
    }

    fun rootNodes(): List<AccessibilityNodeInfo> {
        val raw = ArrayList<AccessibilityNodeInfo>()
        val ws = try { windows ?: emptyList() } catch (_: Throwable) { emptyList() }
        try {
            for (w in ws) {
                w.root?.let { raw.add(it) }
            }
        } catch (_: Throwable) {}
        if (raw.isEmpty()) {
            try { rootInActiveWindow?.let { raw.add(it) } } catch (_: Throwable) {}
        }
        if (raw.isEmpty()) return raw
        // `windows` also lists MiniPilot's own leftover/overlay windows while
        // another app is in front. Their nodes leaked into `ui dump` of other
        // apps, so clicks taken from those coordinates hit the wrong window.
        // Keep only the foreground app's roots; unknown foreground keeps the
        // old unfiltered behaviour.
        val foreground = try {
            val eligible = ws.filter {
                it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION ||
                    it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_SYSTEM
            }
            eligible.firstOrNull { it.isActive }?.root?.packageName?.toString()?.takeIf { it.isNotBlank() }
                ?: rootInActiveWindow?.packageName?.toString()?.takeIf { it.isNotBlank() }
                ?: lastActivePackage?.takeIf { it.isNotBlank() }
        } catch (_: Throwable) { lastActivePackage?.takeIf { it.isNotBlank() } }
        val kept = A11yRootFilter.keepIndices(raw.map { it.packageName?.toString() }, foreground, packageName)
        return kept.map { raw[it] }
    }

    fun windowInfos(): List<Map<String, Any?>> {
        val out = ArrayList<Map<String, Any?>>()
        try {
            for (w in windows ?: emptyList()) {
                out.add(mapOf(
                    "windowId" to w.id,
                    "type" to when (w.type) {
                        android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION -> "application"
                        android.view.accessibility.AccessibilityWindowInfo.TYPE_SYSTEM -> "system"
                        android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "input_method"
                        android.view.accessibility.AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "overlay"
                        else -> "other"
                    },
                    "title" to (w.title?.toString() ?: ""),
                    "focused" to w.isFocused,
                    "active" to w.isActive,
                ))
            }
        } catch (_: Throwable) {}
        return out
    }

    fun foregroundPackage(): Pair<String?, String?> {
        return try {
            val r = rootInActiveWindow
            (r?.packageName?.toString()) to (r?.className?.toString())
        } catch (_: Throwable) { null to null }
    }

    fun dispatchSimpleGesture(path: Path, startTime: Long, durationMs: Long, timeoutMs: Long = 5000): Boolean {
        val stroke = GestureDescription.StrokeDescription(path, startTime, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val done = java.util.concurrent.CountDownLatch(1)
        val ok = booleanArrayOf(false)
        val callback = object : GestureResultCallback() {
            override fun onCompleted(g: GestureDescription?) { ok[0] = true; done.countDown() }
            override fun onCancelled(g: GestureDescription?) { ok[0] = false; done.countDown() }
        }
        Handler(Looper.getMainLooper()).post { dispatchGesture(gesture, callback, null) }
        return done.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS) && ok[0]
    }

    fun dispatchPinch(cx: Float, cy: Float, scale: Float, durationMs: Long): Boolean {
        val initialOffset = 200f
        val finalOffset = (initialOffset * scale).coerceAtLeast(20f)
        val (s0, e0) = if (scale > 1f) {
            (cx - finalOffset to cy) to (cx - initialOffset to cy)
        } else {
            (cx - initialOffset to cy) to (cx - finalOffset to cy)
        }
        val (s1, e1) = if (scale > 1f) {
            (cx + finalOffset to cy) to (cx + initialOffset to cy)
        } else {
            (cx + initialOffset to cy) to (cx + finalOffset to cy)
        }
        val p0 = Path().apply { moveTo(s0.first, s0.second); lineTo(e0.first, e0.second) }
        val p1 = Path().apply { moveTo(s1.first, s1.second); lineTo(e1.first, e1.second) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p0, 0, durationMs))
            .addStroke(GestureDescription.StrokeDescription(p1, 0, durationMs))
            .build()
        val done = java.util.concurrent.CountDownLatch(1)
        val ok = booleanArrayOf(false)
        Handler(Looper.getMainLooper()).post {
            dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) { ok[0] = true; done.countDown() }
                override fun onCancelled(g: GestureDescription?) { ok[0] = false; done.countDown() }
            }, null)
        }
        return done.await(durationMs + 2000, java.util.concurrent.TimeUnit.MILLISECONDS) && ok[0]
    }

    /**
     * Result of [captureScreenshot]. On success [bitmap] is non-null and
     * caller is responsible for `bitmap.recycle()`.
     */
    data class ShotResult(
        val bitmap: Bitmap?,
        val errorCode: String? = null,
        val errorMessage: String? = null,
    )

    /**
     * Synchronously captures a system-wide screenshot via
     * `AccessibilityService.takeScreenshot` (API 30+). Blocks the calling
     * thread up to [timeoutMs]. Caller must check `Build.VERSION.SDK_INT`
     * before invoking — annotated `@RequiresApi(R)`.
     */
    @RequiresApi(Build.VERSION_CODES.R)
    fun captureScreenshot(displayId: Int = Display.DEFAULT_DISPLAY, timeoutMs: Long = 5_000): ShotResult {
        val done = CountDownLatch(1)
        val resultRef = java.util.concurrent.atomic.AtomicReference(
            ShotResult(null, "TIMEOUT", "takeScreenshot timed out")
        )
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            takeScreenshot(displayId, executor, object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    try {
                        val hwBuffer: HardwareBuffer = screenshot.hardwareBuffer
                        val cs: ColorSpace? = screenshot.colorSpace
                        val bmp = Bitmap.wrapHardwareBuffer(hwBuffer, cs)
                        try { hwBuffer.close() } catch (_: Throwable) {}
                        if (bmp == null) {
                            resultRef.set(ShotResult(null, "DECODE_FAILED", "wrapHardwareBuffer returned null"))
                        } else {
                            // Copy to a software bitmap so we can encode + scale freely.
                            val sw = bmp.copy(Bitmap.Config.ARGB_8888, false)
                            bmp.recycle()
                            resultRef.set(ShotResult(sw))
                        }
                    } catch (t: Throwable) {
                        resultRef.set(ShotResult(null, "DECODE_FAILED", "${t.javaClass.simpleName}: ${t.message ?: ""}"))
                    } finally {
                        done.countDown()
                    }
                }

                override fun onFailure(errorCode: Int) {
                    resultRef.set(ShotResult(null, "TAKE_SCREENSHOT_FAILED", "takeScreenshot error code=$errorCode"))
                    done.countDown()
                }
            })
            if (!done.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                AppLogger.warning(TAG, "takeScreenshot timed out after ${timeoutMs}ms")
            }
        } catch (t: Throwable) {
            resultRef.set(ShotResult(null, "INTERNAL", "${t.javaClass.simpleName}: ${t.message ?: ""}"))
        } finally {
            executor.shutdown()
        }
        return resultRef.get()
    }

    fun setNodeText(node: AccessibilityNodeInfo, text: String): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }
}
