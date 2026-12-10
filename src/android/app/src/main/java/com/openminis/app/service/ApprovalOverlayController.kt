package com.openminis.app.service

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.openminis.app.MainActivity
import com.openminis.app.agent.userask.UserAskCenter
import com.openminis.app.agent.userask.UserAskState
import com.openminis.app.config.confirm.ConfigConfirmationGate
import com.openminis.app.logging.AppLogger
import com.openminis.app.ui.chat.LocalActionApprovalCenter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * [T-android-approval-overlay] The actual WindowManager host for
 * [BackgroundApprovalOverlay].
 *
 * A TYPE_APPLICATION_OVERLAY window is used when the user granted
 * "display over other apps". When that is missing but the accessibility
 * service is alive, TYPE_ACCESSIBILITY_OVERLAY is used instead (it needs no
 * separate permission and is exactly what the service already runs for).
 *
 * The window is deliberately NOT_FOCUSABLE: the card can be tapped, but the
 * target app keeps input focus and the IME. Free-form answers are the one
 * exception, and they are a deliberate tap on "打开 MiniPilot 回答" rather than
 * an automatic Activity launch.
 */
class ApprovalOverlayController private constructor(private val context: Context) :
    BackgroundApprovalOverlay.Sink {

    private val windowManager: WindowManager =
        (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager)
    private var view: View? = null
    private var params: WindowManager.LayoutParams? = null
    private var shownKey: String? = null
    private var hostContext: Context = context
    private var windowType: Int = 0

    override fun show(card: BackgroundApprovalOverlay.Card) {
        val key = buildKey(card)
        if (key == shownKey && view != null) return
        val host = chooseHost() ?: run {
            AppLogger.warning(TAG, "no overlay permission and no accessibility service; card stays a notification")
            return
        }
        hostContext = host.first
        windowType = host.second
        removeView()
        val wm = hostContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = context.resources.displayMetrics
        val width = (metrics.widthPixels - dp(MARGIN_DP) * 2).coerceAtLeast(dp(220))
        val lp = WindowManager.LayoutParams(
            width,
            WindowManager.LayoutParams.WRAP_CONTENT,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = statusBarHeight() + dp(TOP_DP)
            // The card is the only touch target; everything outside it goes to
            // the app underneath (FLAG_NOT_TOUCH_MODAL above).
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        val content = buildView(card)
        runCatching {
            wm.addView(content, lp)
            view = content
            params = lp
            shownKey = key
            AppLogger.info(TAG, "showing ${card.id} type=$windowType")
        }.onFailure {
            AppLogger.warning(TAG, "addView failed: ${it.javaClass.simpleName}: ${it.message}")
            shownKey = null
        }
    }

    override fun hide() {
        removeView()
        shownKey = null
    }

    override fun openActivity(reason: String) {
        AppLogger.info(TAG, "openActivity reason=$reason")
        runCatching {
            context.startActivity(
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            )
        }.onFailure { AppLogger.warning(TAG, "openActivity failed: ${it.message}") }
    }

    private fun removeView() {
        val v = view ?: return
        val wm = hostContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        runCatching { wm.removeViewImmediate(v) }
            .onFailure { AppLogger.warning(TAG, "removeView failed: ${it.message}") }
        view = null
        params = null
    }

    private fun chooseHost(): Pair<Context, Int>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)) {
            return context to if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
        }
        val service = com.openminis.app.accessibility.MinisAccessibilityService.getInstance()
        return service?.let {
            it to WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        }
    }

    private fun buildView(card: BackgroundApprovalOverlay.Card): View {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = rounded(Color.WHITE, dp(16).toFloat(), stroke = 0xFFE5E7EB.toInt())
            elevation = dp(10).toFloat()
        }
        root.addView(TextView(context).apply {
            text = "MiniPilot · 后台确认"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(0xFF6B7280.toInt())
            letterSpacing = 0.02f
        })
        root.addView(TextView(context).apply {
            text = card.title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(0xFF111827.toInt())
            setPadding(0, dp(4), 0, dp(4))
        })
        if (card.body.isNotBlank()) {
            val body = TextView(context).apply {
                text = card.body
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(0xFF374151.toInt())
                setLineSpacing(0f, 1.1f)
                maxLines = 10
                ellipsize = TextUtils.TruncateAt.END
            }
            val scroll = ScrollView(context).apply {
                isFillViewport = false
                addView(body)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
            }
            // Cap height without measuring the whole card at once.
            scroll.post {
                if (scroll.height > dp(MAX_BODY_HEIGHT_DP)) {
                    scroll.layoutParams = scroll.layoutParams.apply { height = dp(MAX_BODY_HEIGHT_DP) }
                    scroll.requestLayout()
                }
            }
            root.addView(scroll, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ))
        }
        card.footer?.takeIf { it.isNotBlank() }?.let {
            root.addView(TextView(context).apply {
                text = it
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(0xFF9CA3AF.toInt())
                setPadding(0, dp(4), 0, 0)
            })
        }
        card.actions.forEach { action ->
            root.addView(actionView(action), LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) })
        }
        return root
    }

    private fun actionView(action: BackgroundApprovalOverlay.Action): View {
        val bg = when {
            action.destructive -> rounded(0xFFDC2626.toInt(), dp(10).toFloat())
            action.primary -> rounded(0xFF2563EB.toInt(), dp(10).toFloat())
            else -> rounded(0xFFF3F4F6.toInt(), dp(10).toFloat(), stroke = 0xFFD1D5DB.toInt())
        }
        return TextView(context).apply {
            text = action.label
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(if (action.primary || action.destructive) Color.WHITE else 0xFF111827.toInt())
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = bg
            isClickable = true
            isFocusable = false
            setOnClickListener {
                // The click itself must never start an Activity; only the
                // explicit fallback action's own callback may do that.
                runCatching { action.onClick() }
                    .onFailure { AppLogger.warning(TAG, "action failed: ${it.message}") }
            }
        }
    }

    private fun rounded(color: Int, radius: Float, stroke: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(color)
            cornerRadius = radius
            stroke?.let { setStroke(dp(1), it) }
        }

    private fun statusBarHeight(): Int {
        val id = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) context.resources.getDimensionPixelSize(id) else dp(24)
    }

    private fun dp(value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    private fun buildKey(card: BackgroundApprovalOverlay.Card): String = buildString {
        append(card.id).append('|').append(card.title).append('|').append(card.body)
        card.actions.forEach { append('|').append(it.label) }
    }

    companion object {
        private const val TAG = "ApprovalOverlay"
        private const val MARGIN_DP = 12
        private const val TOP_DP = 8
        private const val MAX_BODY_HEIGHT_DP = 260

        private var scope: CoroutineScope? = null
        private var installed: ApprovalOverlayController? = null

        /** Called once from MinisApp.onCreate. Idempotent. */
        @Synchronized
        fun install(app: com.openminis.app.MinisApp) {
            if (installed != null) return
            val controller = ApprovalOverlayController(app)
            installed = controller
            BackgroundApprovalOverlay.sink = controller
            val s = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { scope = it }

            s.launch {
                combine(app.isAppForegroundFlow, UserAskCenter.asks) { fg, asks -> fg to asks }
                    .collect { (fg, asks) ->
                        BackgroundApprovalOverlay.onForegroundChanged(fg)
                        BackgroundApprovalOverlay.onAsksChanged(
                            asks.values.filter { it.state == UserAskState.PENDING },
                            fg,
                        )
                    }
            }
            s.launch {
                combine(app.isAppForegroundFlow, LocalActionApprovalCenter.pending) { fg, p -> fg to p }
                    .collect { (fg, pending) ->
                        if (pending == null) {
                            BackgroundApprovalOverlay.onLocalApprovalCleared()
                        } else {
                            val action = pending.action
                            val options = mutableListOf<Pair<String, String?>>()
                            if (action.choices.isNotEmpty()) {
                                action.choices.forEach { options += it.title to it.id }
                                options += "取消" to CANCEL
                            } else {
                                options += "取消" to CANCEL
                                options += (if (action.destructive) "确认执行" else "确认") to null
                            }
                            if (action.amountOptionsCents.isNotEmpty() || action.allowCustomAmount) {
                                options += "打开 MiniPilot 选择金额" to OPEN_APP
                            }
                            BackgroundApprovalOverlay.onLocalApproval(
                                id = action.id,
                                title = action.title,
                                summary = action.summary,
                                options = options,
                                onOption = { choice ->
                                    when (choice) {
                                        CANCEL -> pending.cancel()
                                        OPEN_APP -> controller.openActivity("local-amount")
                                        else -> pending.confirm(choice)
                                    }
                                },
                                appForeground = fg,
                            )
                        }
                    }
            }
            s.launch {
                combine(app.isAppForegroundFlow, ConfigConfirmationGate.pending) { fg, p -> fg to p }
                    .collect { (fg, pending) ->
                        if (pending == null) {
                            BackgroundApprovalOverlay.onConfigCleared()
                        } else {
                            BackgroundApprovalOverlay.onConfigPending(
                                change = pending,
                                appForeground = fg,
                                onApprove = { ConfigConfirmationGate.userApprove(pending.items) },
                                onReject = { ConfigConfirmationGate.userReject() },
                            )
                        }
                    }
            }
        }

        private const val CANCEL = "__cancel__"
        private const val OPEN_APP = "__open_app__"
    }
}
