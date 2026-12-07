package com.openminis.app.a11yflow

import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import pocketagent.core.contract.QuickAppLaunchActions
import pocketagent.engines.a11y.A11yAction
import pocketagent.engines.a11y.A11yDriver
import pocketagent.engines.a11y.A11yFailureReason
import pocketagent.engines.a11y.A11yIntent
import pocketagent.engines.a11y.A11yNode
import pocketagent.engines.a11y.A11yOutcome
import pocketagent.engines.a11y.A11ySnapshot
import pocketagent.engines.a11y.A11yStatus
import pocketagent.engines.a11y.A11yTarget
import com.openminis.app.accessibility.MinisAccessibilityService

/** 纯决策函数，便于 JVM 单测；Android 调用只在 driver 内。 */
internal object MinisA11yDriverPolicy {
    enum class TapRoute { CLICK, ANCESTOR, GESTURE, REJECT }

    fun launchActionAllowed(action: String?): Boolean =
        action != null && action in QuickAppLaunchActions.ALLOWED

    fun tapRoute(
        nodeClickable: Boolean,
        ancestorClickable: Boolean,
        flowGestureFallback: Boolean,
    ): TapRoute = when {
        nodeClickable -> TapRoute.CLICK
        ancestorClickable -> TapRoute.ANCESTOR
        flowGestureFallback -> TapRoute.GESTURE
        else -> TapRoute.REJECT
    }
}

/**
 * B2 宿主驱动：只把 MinisAccessibilityService 的当前树映射成快照，
 * 并按语义目标重新定位后点击；坐标手势只在流程闭包显式允许时使用。
 */
class MinisA11yDriver(private val context: Context) : A11yDriver {

    override fun available(): Boolean = MinisAccessibilityService.getInstance() != null

    override fun androidApiLevel(): Int = Build.VERSION.SDK_INT

    override fun snapshot(): A11ySnapshot {
        val service = MinisAccessibilityService.getInstance()
            ?: error("accessibility service is not running")
        val root = service.rootInActiveWindow
            ?: error("accessibility root window is unavailable")
        val foreground = service.foregroundPackage().first
            ?: root.packageName?.toString()
        return A11yFlowTreeMapper.map(
            root = NodeInfoHost(root),
            foregroundPackage = foreground,
            window = root.windowId.takeIf { it >= 0 }?.toString(),
        )
    }

    override fun act(intent: A11yIntent, node: A11yNode?): A11yOutcome = when (intent.action) {
        A11yAction.TAP -> tap(intent)
        A11yAction.INPUT -> input(intent)
        A11yAction.LAUNCH -> launch(intent)
        else -> failure(A11yFailureReason.INVALID_INTENT)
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
        val root = service.rootInActiveWindow
            ?: return failure(A11yFailureReason.DRIVER_ERROR)
        val node = if (target == null) {
            when (val editables = editableNodes(root)) {
                Editables.None -> return failure(A11yFailureReason.NOT_FOUND)
                Editables.Many -> return failure(A11yFailureReason.AMBIGUOUS_TARGET)
                is Editables.One -> editables.node
            }
        } else {
            when (val match = find(root, target)) {
                is Match.Unique -> match.node
                Match.None -> return failure(A11yFailureReason.NOT_FOUND)
                is Match.Many -> return failure(A11yFailureReason.AMBIGUOUS_TARGET)
            }
        }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val ok = try {
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } catch (_: Throwable) {
            false
        }
        return if (ok) A11yOutcome(A11yStatus.OK) else failure(A11yFailureReason.DRIVER_ERROR)
    }

    override fun tapPoint(x: Int, y: Int): A11yOutcome {
        val service = MinisAccessibilityService.getInstance()
            ?: return failure(A11yFailureReason.UNAVAILABLE)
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

    /** 收集可编辑节点：优先 isEditable，兼容未标记的 EditText。 */
    private fun editableNodes(root: AccessibilityNodeInfo): Editables {
        val found = mutableListOf<AccessibilityNodeInfo>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            val cls = node.className?.toString().orEmpty()
            if (node.isEditable || cls == "android.widget.EditText") found += node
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
        val root = service.rootInActiveWindow
            ?: return failure(A11yFailureReason.DRIVER_ERROR)
        val match = find(root, target)
        val targetNode = when (match) {
            is Match.Unique -> match.node
            Match.None -> return failure(A11yFailureReason.NOT_FOUND)
            is Match.Many -> return failure(A11yFailureReason.AMBIGUOUS_TARGET)
        }
        val route = MinisA11yDriverPolicy.tapRoute(
            nodeClickable = targetNode.isClickable,
            ancestorClickable = clickableAncestor(targetNode) != null,
            flowGestureFallback = intent.flowGestureFallback,
        )
        return when (route) {
            MinisA11yDriverPolicy.TapRoute.CLICK ->
                clickOrGesture(service, targetNode, intent.flowGestureFallback)
            MinisA11yDriverPolicy.TapRoute.ANCESTOR -> {
                val ancestor = clickableAncestor(targetNode)
                    ?: return failure(A11yFailureReason.NOT_CLICKABLE)
                clickOrGesture(service, ancestor, intent.flowGestureFallback)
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
        val ok = service.dispatchSimpleGesture(
            Path().apply {
                moveTo(bounds.centerX().toFloat(), bounds.centerY().toFloat())
                lineTo(bounds.centerX() + 0.1f, bounds.centerY() + 0.1f)
            },
            startTime = 0L,
            durationMs = 50L,
        )
        return if (ok) A11yOutcome(A11yStatus.OK) else failure(A11yFailureReason.DRIVER_ERROR)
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
            if (cur.isClickable) return cur
            cur = try { cur.parent } catch (_: Throwable) { null }
            depth++
        }
        return null
    }

    private fun find(root: AccessibilityNodeInfo, target: A11yTarget): Match {
        val qualifiers = listOfNotNull(
            target.resourceId?.takeIf { it.isNotBlank() }?.let { "id" to it },
            target.text?.takeIf { it.isNotBlank() }?.let { "text" to it },
            target.description?.takeIf { it.isNotBlank() }?.let { "description" to it },
        )
        if (qualifiers.isEmpty()) return Match.None
        val found = mutableListOf<AccessibilityNodeInfo>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            val text = node.text?.toString().orEmpty()
            val description = node.contentDescription?.toString().orEmpty()
            val id = node.viewIdResourceName.orEmpty()
            if ((id.isNotBlank() || text.isNotBlank() || description.isNotBlank()) &&
                qualifiers.all { (kind, expected) ->
                    when (kind) {
                        "id" -> id == expected
                        "text" -> text == expected
                        else -> description == expected
                    }
                }
            ) {
                found += node
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(queue::addLast)
            }
        }
        return when {
            found.isEmpty() -> Match.None
            found.size == 1 -> Match.Unique(found.single())
            else -> Match.Many(found.size)
        }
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

    private class NodeInfoHost(private val node: AccessibilityNodeInfo) : HostA11yNode {
        override val text: String = node.text?.toString().orEmpty()
        override val description: String = node.contentDescription?.toString().orEmpty()
        override val resourceId: String = node.viewIdResourceName.orEmpty()
        override val bounds: String = Rect().also { node.getBoundsInScreen(it) }
            .let { "${it.left},${it.top},${it.right},${it.bottom}" }
        override val clickable: Boolean = node.isClickable
        override val sensitive: Boolean? = if (node.isPassword) true else false
        override val children: List<HostA11yNode>
            get() = (0 until node.childCount).mapNotNull { index ->
                node.getChild(index)?.let(::NodeInfoHost)
            }
    }

    private companion object {
        const val MAX_ANCESTOR_DEPTH = 5
        const val FOREGROUND_WAIT_MS = 1_500L
        const val FOREGROUND_POLL_MS = 100L
    }
}
