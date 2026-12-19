package com.openminis.app.a11yflow

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.accessibilityservice.AccessibilityService
import android.os.PowerManager
import android.view.Display
import android.view.accessibility.AccessibilityWindowInfo
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.accessibility.AccessibilityNodeInfo
import androidx.annotation.RequiresApi
import pocketagent.core.contract.QuickAppLaunchActions
import pocketagent.engines.a11y.A11yAction
import pocketagent.engines.a11y.A11yDirection
import pocketagent.engines.a11y.A11yDriver
import pocketagent.engines.a11y.A11yFailureReason
import pocketagent.engines.a11y.A11yIntent
import pocketagent.engines.a11y.A11yNode
import pocketagent.engines.a11y.A11yOutcome
import pocketagent.engines.a11y.A11yRevision
import pocketagent.engines.a11y.A11ySnapshot
import pocketagent.engines.a11y.A11yStatus
import pocketagent.engines.a11y.A11yTarget
import com.openminis.app.accessibility.MinisAccessibilityService
import com.openminis.app.logging.AppLogger

/** 纯决策函数，便于 JVM 单测；Android 调用只在 driver 内。 */
internal object MinisA11yDriverPolicy {
    enum class TapRoute { CLICK, ANCESTOR, GESTURE, REJECT }

    fun launchActionAllowed(action: String?): Boolean =
        action != null && action in QuickAppLaunchActions.ALLOWED

    /** 设备可用：未锁屏且屏幕处于交互状态；否则不读取也不操作任何窗口。 */
    fun deviceUsable(keyguardLocked: Boolean, interactive: Boolean): Boolean = !keyguardLocked && interactive

    /** 只有默认显示上的非输入法、非无障碍叠加层窗口才作为前台内容来源。 */
    fun windowEligible(displayId: Int, type: Int): Boolean =
        displayId == Display.DEFAULT_DISPLAY &&
            type != AccessibilityWindowInfo.TYPE_INPUT_METHOD &&
            type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY

    /**
     * [device-verify ALP-AL00/API 29] AccessibilityWindowInfo.getDisplayId() 是
     * API 30 才有的方法：低版本调用会抛 NoSuchMethodError（Error 不是 Exception，
     * 会穿透 DebugServer 的 catch(Exception) 并取消整个接受循环）。API < 30 时
     * 不触碰该 accessor，一律按默认屏处理（Android 11 之前无障碍窗口只在默认屏）。
     */
    fun windowDisplayId(apiLevel: Int, readDisplayId: () -> Int): Int =
        if (apiLevel >= Build.VERSION_CODES.R) readDisplayId() else Display.DEFAULT_DISPLAY

    /** 窗口筛选结果：eligible 之外（输入法/副屏）的窗口即使 active 也不参与前台判断。 */
    data class EligibleWindows<T>(val eligible: List<T>, val active: T?)

    fun <T> selectEligibleWindows(
        windows: List<T>,
        displayId: (T) -> Int,
        type: (T) -> Int,
        isActive: (T) -> Boolean,
    ): EligibleWindows<T> {
        val eligible = windows.filter { windowEligible(displayId(it), type(it)) }
        return EligibleWindows(
            eligible = eligible,
            active = eligible.firstOrNull(isActive),
        )
    }

    /** rootInActiveWindow 的归属窗口必须属于合格窗口集合，避免采到输入法/副屏内容。 */
    fun activeRootWindowEligible(windowId: Int, eligibleWindowIds: Set<Int>): Boolean =
        windowId in eligibleWindowIds

    /** 基于旧快照的意图遇到新 revision 即视为过期，空白 token 不做校验。 */
    fun isStale(basedOnRevision: String?, currentRevision: String): Boolean =
        !basedOnRevision.isNullOrBlank() && basedOnRevision != currentRevision

    /** 系统/宿主窗口：空白、android、systemui、launcher 都不算真实前台应用。 */
    fun isSystemPackage(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return true
        return packageName == "android" ||
            packageName == "com.android.systemui" ||
            packageName.contains("launcher", ignoreCase = true)
    }

    /**
     * 快照包名优先取第一个非空且非系统包的 root；悬浮窗可能排在主窗口前面且无包名，
     * 真机上还会瞬时混入 android 系统窗口。只有系统窗口时退回第一个非空包，
     * 保持由上层判 out_of_scope 的行为。
     */
    fun foregroundPackage(candidates: List<String?>): String? {
        val nonEmpty = candidates.filter { !it.isNullOrBlank() }
        return nonEmpty.firstOrNull { !isSystemPackage(it) } ?: nonEmpty.firstOrNull()
    }

    fun tapRoute(
        nodeClickable: Boolean,
        ancestorClickable: Boolean,
        flowGestureFallback: Boolean,
        ancestorTooBroad: Boolean = false,
        flowAncestorTap: Boolean = false,
    ): TapRoute = when {
        // 快应用中心入口：文本节点不可点，可点击祖先是真正承载图标+文字的卡片。
        flowAncestorTap && ancestorClickable -> TapRoute.ANCESTOR
        // 流程显式允许手势时优先坐标手势：部分 RPK 页面用无障碍 CLICK 打开后
        // 内容树不会挂载，按文本自身中心触摸才能正常进入。
        flowGestureFallback -> TapRoute.GESTURE
        nodeClickable -> TapRoute.CLICK
        ancestorClickable && !ancestorTooBroad -> TapRoute.ANCESTOR
        else -> TapRoute.REJECT
    }

    /** 与树映射器一致：零面积或反转的 bounds 不参与定位，避免隐藏节点造成歧义。 */
    fun visibleBounds(left: Int, top: Int, right: Int, bottom: Int): Boolean =
        right > left && bottom > top

    /** 纵向滚动几何：按屏幕尺寸居中，位移约为屏高的 22.7%（原 2640 屏上约 600px）。 */
    data class ScrollGesture(val x: Float, val startY: Float, val endY: Float)

    fun scrollGesture(width: Int, height: Int, direction: A11yDirection?): ScrollGesture? {
        if (width <= 0 || height <= 0) return null
        // 手指方向与内容移动方向相反：DOWN（向下翻、露出下方内容）要求手指从下往上滑，
        // 即 endY < startY。2026-12-17 真机实测：手指下滑只会把内容往回拉，页面在顶部时
        // 纹丝不动；旧的 DOWN=endY>startY 方向写反了。
        val sign = when (direction) {
            A11yDirection.DOWN -> -1f
            A11yDirection.UP -> 1f
            else -> return null
        }
        val x = width / 2f
        val startY = height / 2f
        return ScrollGesture(
            x = x,
            startY = startY,
            endY = startY + sign * height * SCROLL_HEIGHT_RATIO,
        )
    }

    private const val SCROLL_HEIGHT_RATIO = 0.227f

    /** 内容滚动位移：DOWN 让内容上移（delta > 0），UP 反之；横向不支持。 */
    fun scrollDelta(direction: A11yDirection?): Int = when (direction) {
        A11yDirection.DOWN -> 600
        A11yDirection.UP -> -600
        else -> 0
    }

    /** 与 SemanticLocator 对齐：支持 textContains，供驱动重新定位时使用。 */
    fun matchesTarget(
        text: String,
        description: String,
        resourceId: String,
        target: A11yTarget,
    ): Boolean {
        val qualifiers = listOfNotNull(
            target.resourceId?.takeIf { it.isNotBlank() }?.let { "id" to it },
            target.text?.takeIf { it.isNotBlank() }?.let { "text" to it },
            target.description?.takeIf { it.isNotBlank() }?.let { "description" to it },
            target.textContains?.takeIf { it.isNotBlank() }?.let { "contains" to it },
        )
        if (qualifiers.isEmpty()) return false
        if (text.isBlank() && description.isBlank() && resourceId.isBlank()) return false
        return qualifiers.all { (kind, expected) ->
            when (kind) {
                "id" -> resourceId == expected
                "text" -> text == expected
                "contains" -> text.contains(expected)
                else -> description == expected
            }
        }
    }

    /**
     * 敏感 inputType：文本密码 / 可见密码 / 网页密码 / 数字密码。
     * 只看 class+variation 位，忽略大小写与自动完成等 flag 位。
     */
    private val SENSITIVE_INPUT_MASKS = setOf(0x81, 0x91, 0xe1, 0x12)

    fun sensitiveInputType(inputType: Int): Boolean =
        (inputType and (InputType.TYPE_MASK_CLASS or InputType.TYPE_MASK_VARIATION)) in SENSITIVE_INPUT_MASKS

    /** performAction 前的唯一敏感判定：节点自报密码框或敏感 inputType 都不写。 */
    fun sensitiveEditor(isPassword: Boolean, inputType: Int): Boolean =
        isPassword || sensitiveInputType(inputType)

    /** 写后回读：读不到（不可刷新/不暴露文本）时放行，只在明确不一致时判失败。 */
    fun writeVerification(expected: String, observed: String?): Boolean =
        observed == null || observed == expected

    /**
     * 写后回读等待：快应用/WebView 的 ACTION_SET_TEXT 落地后节点文本可能异步刷新，
     * 立刻回读会读到旧空串。轮询到截止时间，读到匹配或不可观测即通过；
     * 超时仍明确不一致才失败关闭。
     */
    fun writeVerificationWithPoll(
        expected: String,
        timeoutMs: Long,
        pollMs: Long,
        clock: () -> Long,
        sleep: (Long) -> Unit,
        read: () -> String?,
    ): Boolean {
        if (writeVerification(expected, read())) return true
        val deadline = clock() + timeoutMs
        while (clock() < deadline) {
            sleep(pollMs)
            if (writeVerification(expected, read())) return true
        }
        return false
    }

    /**
     * IME 回退：仅当节点树找不到输入框、API 33+、编辑器包名与前台一致且不是敏感类型。
     * 有节点时必须走 JR-04 的敏感拦截与写后回读路径，不能被这里绕过。
     */
    fun imeFallbackAllowed(
        nodeFound: Boolean,
        apiLevel: Int,
        packageMatches: Boolean,
        inputType: Int,
    ): Boolean = !nodeFound &&
        apiLevel >= Build.VERSION_CODES.TIRAMISU &&
        packageMatches &&
        !sensitiveInputType(inputType)
}

/**
 * B2 宿主驱动：只把 MinisAccessibilityService 的当前树映射成快照，
 * 并按语义目标重新定位后点击；坐标手势只在流程闭包显式允许时使用。
 */
class MinisA11yDriver(private val context: Context) : A11yDriver {

    override fun available(): Boolean =
        MinisAccessibilityService.getInstance() != null && deviceUsable()

    /** 锁屏或息屏时驱动不可用，失败原因映射为 UNAVAILABLE（不执行任何动作）。 */
    private fun deviceUsable(): Boolean {
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        return MinisA11yDriverPolicy.deviceUsable(
            keyguardLocked = keyguard?.isKeyguardLocked ?: true,
            interactive = power?.isInteractive ?: false,
        )
    }

    override fun androidApiLevel(): Int = Build.VERSION.SDK_INT

    /**
     * 前台应用的所有窗口 root。快应用店铺页底部「去结算」是悬浮条
     * （独立窗口），只取 active root 会把它漏掉；这里按活动窗口包名
     * 合并同包窗口，保留主内容与悬浮条。
     */
    private fun foregroundRoots(service: MinisAccessibilityService): List<AccessibilityNodeInfo> {
        val rawWindows = runCatching { service.windows }.getOrDefault(emptyList())
        // 先过滤再选 active：不合格窗口（输入法/副屏）即使 active 也不能决定前台包名。
        val selection = MinisA11yDriverPolicy.selectEligibleWindows(
            windows = rawWindows,
            displayId = { window ->
                MinisA11yDriverPolicy.windowDisplayId(Build.VERSION.SDK_INT) { window.displayId }
            },
            type = { it.type },
            isActive = { it.isActive },
        )
        val windows = selection.eligible
        val all = windows.mapNotNull { it.root }
        fun pkg(root: AccessibilityNodeInfo?): String? =
            root?.packageName?.toString()?.takeIf { it.isNotBlank() }
        val activeRoot = runCatching { selection.active?.root }.getOrNull()
        val eligibleIds = windows.mapNotNull { runCatching { it.id }.getOrNull() }.toSet()
        val activeInWindow = runCatching { service.rootInActiveWindow }.getOrNull()
            ?.takeIf { root ->
                runCatching {
                    MinisA11yDriverPolicy.activeRootWindowEligible(root.windowId, eligibleIds)
                }.getOrDefault(false)
            }
        // 包名候选顺序：active root -> rootInActiveWindow -> 其余窗口；
        // 交给 foregroundPackage 跳过 android/systemui/launcher 等系统窗口。
        val ordered = (listOf(activeRoot, activeInWindow) + windows.map { it.root })
            .map(::pkg)
        val withoutHost = ordered.map { p -> p?.takeUnless { it == context.packageName } }
        val foreground = MinisA11yDriverPolicy.foregroundPackage(withoutHost)
            .takeIf { !MinisA11yDriverPolicy.isSystemPackage(it) }
            ?: MinisA11yDriverPolicy.foregroundPackage(ordered)
        // 同包窗口 + 无包名的浮层子窗口（RPK 的底部悬浮购物车条常在这里）。
        // 输入法/副屏窗口已由 windowEligible 过滤，不会混进页面快照。
        val selected = windows
            .filter { window ->
                val p = pkg(window.root)
                p == foreground || p == null
            }
            .mapNotNull { it.root }
            .ifEmpty { all }
        selected.forEach { root -> runCatching { root.refresh() } }
        return selected.distinctBy { System.identityHashCode(it) }
    }

    override fun snapshot(): A11ySnapshot {
        val service = MinisAccessibilityService.getInstance()
            ?: error("accessibility service is not running")
        if (!deviceUsable()) error("device is locked or screen is off")
        val roots = foregroundRoots(service)
        if (roots.isEmpty()) error("accessibility root window is unavailable")
        val foreground = MinisA11yDriverPolicy.foregroundPackage(
            roots.map { it.packageName?.toString() },
        )
        return A11yFlowTreeMapper.map(
            root = CompositeHostNode(roots.map(::NodeInfoHost)),
            foregroundPackage = foreground,
            window = roots.first().windowId.takeIf { it >= 0 }?.toString(),
        )
    }

    override fun act(intent: A11yIntent, node: A11yNode?): A11yOutcome {
        // 锁屏/息屏时设备不可用：直接返回 UNAVAILABLE，不做快照扫描也不下发任何动作。
        if (!deviceUsable()) return failure(A11yFailureReason.UNAVAILABLE)
        if (!intent.basedOnRevision.isNullOrBlank()) {
            // 只对带观察令牌的意图做二次快照扫描，避免所有动作多走一次全树遍历。
            val current = runCatching { A11yRevision.stamp(snapshot()) }.getOrNull()
                ?: return failure(A11yFailureReason.DRIVER_ERROR)
            if (MinisA11yDriverPolicy.isStale(intent.basedOnRevision, current.revision)) {
                return A11yOutcome(A11yStatus.FAILED, A11yFailureReason.STALE_CONTEXT)
            }
        }
        return when (intent.action) {
            A11yAction.TAP -> tap(intent)
            A11yAction.INPUT -> input(intent)
            A11yAction.LAUNCH -> launch(intent)
            A11yAction.BACK -> back()
            A11yAction.SCROLL -> scroll(intent)
            else -> failure(A11yFailureReason.INVALID_INTENT)
        }
    }

    /** 流程内滚动：只做纵向、只用于把屏外候选滚进视口。 */
    private fun scroll(intent: A11yIntent): A11yOutcome {
        val service = MinisAccessibilityService.getInstance()
            ?: return failure(A11yFailureReason.UNAVAILABLE)
        val delta = MinisA11yDriverPolicy.scrollDelta(intent.direction)
        if (delta == 0) return failure(A11yFailureReason.INVALID_INTENT)
        val metrics = service.resources.displayMetrics
        val gesture = MinisA11yDriverPolicy.scrollGesture(
            metrics.widthPixels,
            metrics.heightPixels,
            intent.direction,
        ) ?: return failure(A11yFailureReason.INVALID_INTENT)
        val path = Path().apply {
            moveTo(gesture.x, gesture.startY)
            lineTo(gesture.x, gesture.endY)
        }
        val ok = runCatching { service.dispatchSimpleGesture(path, 0, 300, 3000) }
            .getOrDefault(false)
        return if (ok) A11yOutcome(A11yStatus.OK) else failure(A11yFailureReason.DRIVER_ERROR)
    }

    /** 流程内返回：仅由 ensure_home 在子页面（搜索/店铺）调用，不带目标与文本。 */
    private fun back(): A11yOutcome {
        val service = MinisAccessibilityService.getInstance()
            ?: return failure(A11yFailureReason.UNAVAILABLE)
        val ok = runCatching { service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) }
            .getOrDefault(false)
        return if (ok) A11yOutcome(A11yStatus.OK) else failure(A11yFailureReason.DRIVER_ERROR)
    }

    /** 语义输入：按文本/描述重新定位唯一节点，再用 ACTION_SET_TEXT 写入。 */
    private fun input(intent: A11yIntent): A11yOutcome {
        val target = intent.target ?: return failure(A11yFailureReason.INVALID_INTENT)
        val text = intent.text ?: return failure(A11yFailureReason.INVALID_INTENT)
        return writeText(target, text)
    }

    override fun inputText(target: A11yTarget?, text: String): A11yOutcome =
        writeText(target, text)

    private fun writeText(target: A11yTarget?, text: String): A11yOutcome {
        val service = MinisAccessibilityService.getInstance()
            ?: return failure(A11yFailureReason.UNAVAILABLE)
        val roots = foregroundRoots(service)
        if (roots.isEmpty()) return failure(A11yFailureReason.DRIVER_ERROR)
        val node = if (target == null) {
            when (val editables = editableNodes(roots)) {
                Editables.None -> {
                    // 节点树找不到输入框时，API 33+ 可尝试 IME 回退；旧系统行为不变。
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        return imeFallback(service, roots, text)
                    }
                    return failure(A11yFailureReason.NOT_FOUND)
                }
                Editables.Many -> return failure(A11yFailureReason.AMBIGUOUS_TARGET)
                is Editables.One -> editables.node
            }
        } else {
            when (val match = find(roots, target)) {
                is Match.Unique -> match.node
                Match.None -> return failure(A11yFailureReason.NOT_FOUND)
                is Match.Many -> return failure(A11yFailureReason.AMBIGUOUS_TARGET)
            }
        }
        // 敏感字段（密码/验证码输入框）一律不写：先拦下，绝不调用 performAction。
        if (MinisA11yDriverPolicy.sensitiveEditor(node.isPassword, node.inputType)) {
            return failure(A11yFailureReason.SENSITIVE_BLOCKED)
        }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val ok = try {
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } catch (_: Throwable) {
            false
        }
        // 写入失败不重试：再写一次只会把不确定的编辑变成重复提交。
        if (!ok) return failure(A11yFailureReason.DRIVER_ERROR)
        // 写后回读：节点不可刷新或不暴露文本时 observed 为 null，按不可观测放行；
        // 快应用/WebView 的文本可能异步刷新，短暂轮询后再判明确不一致。
        fun observeText(): String? {
            val refreshed = runCatching { node.refresh() }.getOrNull()
            val hint = runCatching { node.isShowingHintText }.getOrDefault(false)
            return runCatching {
                if (refreshed != true) null
                else if (hint) ""
                else node.text?.toString()
            }.getOrNull()
        }
        val verifyStartedAt = System.currentTimeMillis()
        val verified = MinisA11yDriverPolicy.writeVerificationWithPoll(
            expected = text,
            timeoutMs = WRITE_VERIFY_TIMEOUT_MS,
            pollMs = WRITE_VERIFY_POLL_MS,
            clock = { System.currentTimeMillis() },
            sleep = { ms -> try { Thread.sleep(ms) } catch (_: InterruptedException) { } },
            read = ::observeText,
        )
        if (!verified) {
            val observed = observeText()
            AppLogger.info(
                "A11yInput",
                "write verification failed expectedLen=${text.length} " +
                    "observedLen=${observed?.length} observed=${observed ?: "<null>"} " +
                    "waitedMs=${System.currentTimeMillis() - verifyStartedAt} " +
                    "className=${node.className} resourceId=${node.viewIdResourceName} " +
                    "bounds=${Rect().also { node.getBoundsInScreen(it) }.toShortString()}",
            )
        }
        return if (verified) {
            A11yOutcome(A11yStatus.OK)
        } else {
            failure(A11yFailureReason.INPUT_NOT_VERIFIED)
        }
    }

    /**
     * API 33+ 的 IME 回退：部分输入框不暴露节点树，但无障碍 InputMethod 仍持有连接。
     * 先核对前台包名、输入 Started 状态与绑定，再按安全策略决定是否 commitText。
     */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun imeFallback(
        service: MinisAccessibilityService,
        roots: List<AccessibilityNodeInfo>,
        text: String,
    ): A11yOutcome {
        val ime = runCatching { service.inputMethod }.getOrNull()
            ?: return failure(A11yFailureReason.NOT_FOUND)
        val info = runCatching { ime.currentInputEditorInfo }.getOrNull()
        val connection = runCatching { ime.currentInputConnection }.getOrNull()
        val started = runCatching { ime.currentInputStarted }.getOrDefault(false)
        if (info == null || connection == null || !started) {
            return failure(A11yFailureReason.NOT_FOUND)
        }
        val foreground = MinisA11yDriverPolicy.foregroundPackage(
            roots.map { runCatching { it.packageName?.toString() }.getOrNull() },
        )
        val binding = service.currentImeBinding()
        // 包名必须三方一致：前台窗口、当前编辑器、onStartInput 记录的绑定。
        // binding 只在框架确实回调过 onStartInput 时校验；缺失时不新增 brief 之外的守卫。
        val bindingOk = binding == null || binding.packageName == info.packageName
        val packageMatches = !foreground.isNullOrBlank() &&
            foreground == info.packageName &&
            bindingOk
        // 敏感输入类型直接拦下，不能借 IME 回退绕过节点路径的 SENSITIVE_BLOCKED。
        if (MinisA11yDriverPolicy.sensitiveInputType(info.inputType)) {
            return failure(A11yFailureReason.SENSITIVE_BLOCKED)
        }
        if (!MinisA11yDriverPolicy.imeFallbackAllowed(
            nodeFound = false,
            apiLevel = Build.VERSION.SDK_INT,
            packageMatches = packageMatches,
            inputType = info.inputType,
        )) {
            return failure(A11yFailureReason.NOT_FOUND)
        }
        // 提交成功即视为 OK：没有节点可读，无法做写后回读；不重试避免重复提交。
        val committed = runCatching { connection.commitText(text, 1, null) }.isSuccess
        return if (committed) A11yOutcome(A11yStatus.OK) else failure(A11yFailureReason.DRIVER_ERROR)
    }

    override fun tapPoint(x: Int, y: Int): A11yOutcome {
        val service = MinisAccessibilityService.getInstance()
            ?: return failure(A11yFailureReason.UNAVAILABLE)
        postPointerTap(x.toFloat(), y.toFloat())
        val ok = service.dispatchSimpleGesture(
            Path().apply {
                moveTo(x.toFloat(), y.toFloat())
                lineTo(x + 0.1f, y + 0.1f)
            },
            startTime = 0L,
            durationMs = 50L,
        )
        return if (ok) A11yOutcome(A11yStatus.OK) else failure(A11yFailureReason.DRIVER_ERROR)
    }

    /** 坐标点击前重新观察画面；令牌过期或快照不可读都拒绝下发。 */
    override fun tapPoint(x: Int, y: Int, basedOnRevision: String?): A11yOutcome {
        MinisAccessibilityService.getInstance()
            ?: return failure(A11yFailureReason.UNAVAILABLE)
        if (!basedOnRevision.isNullOrBlank()) {
            val current = runCatching { A11yRevision.stamp(snapshot()) }.getOrNull()
                ?: return failure(A11yFailureReason.DRIVER_ERROR)
            if (MinisA11yDriverPolicy.isStale(basedOnRevision, current.revision)) {
                return failure(A11yFailureReason.STALE_CONTEXT)
            }
        }
        return tapPoint(x, y)
    }

    /** 收集可编辑节点：优先 isEditable，兼容未标记的 EditText。 */
    private fun editableNodes(roots: List<AccessibilityNodeInfo>): Editables {
        val found = mutableListOf<AccessibilityNodeInfo>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.addAll(roots)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            val cls = node.className?.toString().orEmpty()
            if (hasVisibleBounds(node) && (node.isEditable || cls == "android.widget.EditText")) {
                found += node
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let(queue::addLast)
        }
        return when {
            found.isEmpty() -> Editables.None
            found.size == 1 -> Editables.One(found.single())
            else -> Editables.Many
        }
    }

    private fun tap(intent: A11yIntent): A11yOutcome {
        val service = MinisAccessibilityService.getInstance()
            ?: return failure(A11yFailureReason.UNAVAILABLE)
        val target = intent.target ?: return failure(A11yFailureReason.INVALID_INTENT)
        val roots = foregroundRoots(service)
        if (roots.isEmpty()) return failure(A11yFailureReason.DRIVER_ERROR)
        val match = find(roots, target)
        val targetNode = when (match) {
            is Match.Unique -> match.node
            Match.None -> return failure(A11yFailureReason.NOT_FOUND)
            is Match.Many -> return failure(A11yFailureReason.AMBIGUOUS_TARGET)
        }
        val ancestor = clickableAncestor(targetNode)
        val targetArea = area(targetNode)
        val ancestorArea = ancestor?.let(::area) ?: 0L
        val ancestorTooBroad = targetArea > 0 && ancestorArea > targetArea * ANCESTOR_AREA_RATIO
        val route = MinisA11yDriverPolicy.tapRoute(
            nodeClickable = targetNode.isClickable,
            ancestorClickable = ancestor != null,
            flowGestureFallback = intent.flowGestureFallback,
            ancestorTooBroad = ancestorTooBroad,
            flowAncestorTap = intent.flowAncestorTap,
        )
        return when (route) {
            MinisA11yDriverPolicy.TapRoute.CLICK ->
                clickOrGesture(service, targetNode, intent.flowGestureFallback)
            MinisA11yDriverPolicy.TapRoute.ANCESTOR -> {
                val clickable = ancestor ?: return failure(A11yFailureReason.NOT_CLICKABLE)
                // 快应用中心入口的 clickable 容器可能 ACTION_CLICK 返回 true
                // 却不触发跳转；该入口显式要求祖先点击，直接用坐标手势点容器。
                if (intent.flowAncestorTap) {
                    tapCenter(service, clickable)
                } else {
                    clickOrGesture(service, clickable, intent.flowGestureFallback)
                }
            }
            MinisA11yDriverPolicy.TapRoute.GESTURE -> tapCenter(service, targetNode)
            MinisA11yDriverPolicy.TapRoute.REJECT -> failure(A11yFailureReason.NOT_CLICKABLE)
        }
    }

    private fun clickOrGesture(
        service: MinisAccessibilityService,
        node: AccessibilityNodeInfo,
        allowGesture: Boolean,
    ): A11yOutcome {
        val clicked = try {
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } catch (_: Throwable) {
            false
        }
        if (clicked) return A11yOutcome(A11yStatus.OK)
        return if (allowGesture) tapCenter(service, node) else failure(A11yFailureReason.DRIVER_ERROR)
    }

    private fun tapCenter(service: MinisAccessibilityService, node: AccessibilityNodeInfo): A11yOutcome {
        val bounds = Rect()
        try {
            node.getBoundsInScreen(bounds)
        } catch (_: Throwable) {
            return failure(A11yFailureReason.DRIVER_ERROR)
        }
        if (bounds.isEmpty) return failure(A11yFailureReason.NOT_CLICKABLE)
        val cx = bounds.centerX().toFloat()
        val cy = bounds.centerY().toFloat()
        postPointerTap(cx, cy)
        val ok = service.dispatchSimpleGesture(
            Path().apply {
                moveTo(cx, cy)
                lineTo(cx + 0.1f, cy + 0.1f)
            },
            startTime = 0L,
            durationMs = 50L,
        )
        return if (ok) A11yOutcome(A11yStatus.OK) else failure(A11yFailureReason.DRIVER_ERROR)
    }

    /** JR-09：只在调试开关打开时显示点击位置，开关读取失败按关闭处理。 */
    private fun postPointerTap(x: Float, y: Float) {
        val enabled = runCatching { PointerOverlaySwitchStore.load(context).enabled }.getOrDefault(false)
        OverlaySpec.postTapWhenEnabled(enabled, x, y) { px, py -> AgentPointerOverlay.postTap(px, py) }
    }

    private fun launch(intent: A11yIntent): A11yOutcome {
        val service = MinisAccessibilityService.getInstance()
            ?: return failure(A11yFailureReason.UNAVAILABLE)
        val action = intent.launchAction
        if (!MinisA11yDriverPolicy.launchActionAllowed(action)) {
            return failure(A11yFailureReason.INVALID_INTENT)
        }
        val targetPackage = intent.appPackage ?: return failure(A11yFailureReason.INVALID_INTENT)
        val started = try {
            context.startActivity(
                Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            true
        } catch (_: Throwable) {
            false
        }
        if (!started) return failure(A11yFailureReason.DRIVER_ERROR)
        val deadline = System.currentTimeMillis() + FOREGROUND_WAIT_MS
        while (System.currentTimeMillis() < deadline) {
            if (service.foregroundPackage().first == targetPackage) {
                return A11yOutcome(A11yStatus.OK)
            }
            Thread.sleep(FOREGROUND_POLL_MS)
        }
        return failure(A11yFailureReason.DRIVER_ERROR)
    }

    private fun clickableAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var cur = try { node.parent } catch (_: Throwable) { null }
        var depth = 0
        while (cur != null && depth < MAX_ANCESTOR_DEPTH) {
            if (cur.isClickable && hasVisibleBounds(cur)) return cur
            cur = try { cur.parent } catch (_: Throwable) { null }
            depth++
        }
        return null
    }

    private fun area(node: AccessibilityNodeInfo): Long {
        val rect = Rect()
        return try {
            node.getBoundsInScreen(rect)
            if (rect.isEmpty) 0L else rect.width().toLong() * rect.height().toLong()
        } catch (_: Throwable) {
            0L
        }
    }

    private fun hasVisibleBounds(node: AccessibilityNodeInfo): Boolean {
        val rect = Rect()
        return try {
            node.getBoundsInScreen(rect)
            MinisA11yDriverPolicy.visibleBounds(rect.left, rect.top, rect.right, rect.bottom)
        } catch (_: Throwable) {
            false
        }
    }

    private fun find(roots: List<AccessibilityNodeInfo>, target: A11yTarget): Match {
        val found = mutableListOf<AccessibilityNodeInfo>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.addAll(roots)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            val text = node.text?.toString().orEmpty()
            val description = node.contentDescription?.toString().orEmpty()
            val id = node.viewIdResourceName.orEmpty()
            if (hasVisibleBounds(node) &&
                MinisA11yDriverPolicy.matchesTarget(text, description, id, target)
            ) {
                found += node
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(queue::addLast)
            }
        }
        val narrowed = narrow(found)
        // 华为快应用中心：同一应用名会同时出现在应用卡片（app_name）和底部
        // 搜索建议列表里。卡片是真正的入口，优先选 app_name 节点，避免
        // 「美团外卖」两个匹配被判歧义而永远点不进去。
        val preferred = narrowed.filter { it.viewIdResourceName?.endsWith(":id/app_name") == true }
        val chosen = preferred.ifEmpty { narrowed }
        return when {
            chosen.isEmpty() -> Match.None
            chosen.size == 1 -> Match.Unique(chosen.single())
            else -> Match.Many(chosen.size)
        }
    }

    /** 与 SemanticLocator 同规则：剔除严格包含其它匹配的整页容器。 */
    private fun narrow(found: List<AccessibilityNodeInfo>): List<AccessibilityNodeInfo> {
        if (found.size <= 1) return found
        val rects = found.map { node -> Rect().also { node.getBoundsInScreen(it) } }
        return found.indices.filter { i ->
            rects.indices.none { j ->
                j != i && rects[i].contains(rects[j]) && !rects[j].contains(rects[i])
            }
        }.map { found[it] }
    }

    private fun failure(reason: A11yFailureReason): A11yOutcome =
        A11yOutcome(A11yStatus.FAILED, reason)

    private sealed interface Match {
        data class Unique(val node: AccessibilityNodeInfo) : Match
        data object None : Match
        data class Many(val count: Int) : Match
    }

    private sealed interface Editables {
        data class One(val node: AccessibilityNodeInfo) : Editables
        data object None : Editables
        data object Many : Editables
    }

    /** 把多个窗口 root 合并成一个虚拟根，保证悬浮条/子窗口节点不被丢掉。 */
    private class CompositeHostNode(
        override val children: List<HostA11yNode>,
    ) : HostA11yNode {
        override val text: String = ""
        override val description: String = ""
        override val resourceId: String = ""
        override val bounds: String = "0,0,0,0"
        override val clickable: Boolean = false
        override val sensitive: Boolean? = false
    }

    /**
     * @param inheritedBounds 最近的、有面积的祖先边界。RPK WebView 的虚拟文本
     *   节点经常上报 `[0,0][0,0]`（`xpos` 也是 0），如果直接按“零面积不可见”
     *   过滤，整页内容会被丢掉，只剩窗口壳；这里用祖先边界兜底，既能参与文本
     *   匹配/等待，也能用祖先区域做手势点击。
     */
    private class NodeInfoHost(
        private val node: AccessibilityNodeInfo,
        private val inheritedBounds: String? = null,
    ) : HostA11yNode {
        override val text: String = node.text?.toString().orEmpty()
        override val description: String = node.contentDescription?.toString().orEmpty()
        override val resourceId: String = node.viewIdResourceName.orEmpty()
        override val bounds: String = Rect().also { node.getBoundsInScreen(it) }.let { rect ->
            if (rect.width() > 0 && rect.height() > 0) {
                "${rect.left},${rect.top},${rect.right},${rect.bottom}"
            } else {
                inheritedBounds ?: "0,0,0,0"
            }
        }
        override val clickable: Boolean = node.isClickable
        override val sensitive: Boolean? =
            if (MinisA11yDriverPolicy.sensitiveEditor(node.isPassword, node.inputType)) true else false
        override val children: List<HostA11yNode>
            get() = (0 until node.childCount).mapNotNull { index ->
                node.getChild(index)?.let { NodeInfoHost(it, bounds) }
            }
    }

    private companion object {
        const val MAX_ANCESTOR_DEPTH = 5
        const val FOREGROUND_WAIT_MS = 1_500L
        const val FOREGROUND_POLL_MS = 100L
        const val WRITE_VERIFY_TIMEOUT_MS = 800L
        const val WRITE_VERIFY_POLL_MS = 50L
        private const val ANCESTOR_AREA_RATIO = 12L
    }
}
