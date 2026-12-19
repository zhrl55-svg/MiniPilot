package com.openminis.app.a11yflow

import pocketagent.engines.a11y.A11yLimits
import pocketagent.engines.a11y.A11yLocateResult
import pocketagent.engines.a11y.A11yNode
import pocketagent.engines.a11y.A11ySnapshot
import pocketagent.engines.a11y.A11yTarget

/**
 * 宿主无障碍树的纯数据投影。Android 的 AccessibilityNodeInfo 在
 * MinisA11yDriver 中适配成该接口，map/locate 因此可在 JVM 单测中验证。
 */
interface HostA11yNode {
    val text: String
    val description: String
    val resourceId: String
    val bounds: String
    val clickable: Boolean
    val sensitive: Boolean?
    val children: List<HostA11yNode>
}

/**
 * 把宿主节点树转换成 pocket-agent 的快照；节点 id 使用路径保证唯一。
 * locate 返回 null 表示“节点不可点击但调用方显式允许手势兜底”。
 */
object A11yFlowTreeMapper {

    fun map(root: HostA11yNode?, foregroundPackage: String?, window: String?): A11ySnapshot {
        val nodes = mutableListOf<A11yNode>()
        // 计「已访问节点」而非「已追加节点」：全不可见节点不进快照，但递归仍必须
        // 有界触顶；同时深度封顶防止畸形深树爆栈。两处限制都在访问 children 之前判定，
        // 避免 NodeInfoHost.children getter 在触顶后仍物化整棵子树。
        var visited = 0
        fun walk(node: HostA11yNode, path: String, depth: Int) {
            if (visited >= A11yLimits.MAX_NODES || depth > A11yLimits.MAX_DEPTH) return
            visited++
            if (hasVisibleBounds(node.bounds)) {
                nodes += A11yNode(
                    id = path,
                    text = node.text,
                    description = node.description,
                    resourceId = node.resourceId,
                    bounds = node.bounds,
                    clickable = node.clickable,
                    sensitive = node.sensitive,
                )
            }
            if (visited >= A11yLimits.MAX_NODES || depth >= A11yLimits.MAX_DEPTH) return
            val children = node.children
            var index = 0
            while (index < children.size && visited < A11yLimits.MAX_NODES) {
                walk(children[index], "$path/$index", depth + 1)
                index++
            }
        }
        root?.let { walk(it, "0", 0) }
        return A11ySnapshot(
            packageName = foregroundPackage.orEmpty(),
            window = window?.takeIf { it.isNotBlank() } ?: "unknown_window",
            nodes = nodes,
            text = nodes.flatMap { listOf(it.text, it.description) }
                .filter { it.isNotBlank() }
                .joinToString(" "),
        )
    }

    fun locate(
        snapshot: A11ySnapshot,
        target: A11yTarget,
        allowGestureFallback: Boolean,
    ): A11yLocateResult? {
        val qualifiers = listOfNotNull(
            target.resourceId?.takeIf { it.isNotBlank() }?.let { "id" to it },
            target.text?.takeIf { it.isNotBlank() }?.let { "text" to it },
            target.description?.takeIf { it.isNotBlank() }?.let { "description" to it },
        )
        if (qualifiers.isEmpty()) return A11yLocateResult.NotFound
        val matches = snapshot.nodes.filter { node ->
            hasSemanticAnchor(node) && qualifiers.all { (kind, expected) ->
                when (kind) {
                    "id" -> node.resourceId == expected
                    "text" -> node.text == expected
                    else -> node.description == expected
                }
            }
        }
        if (matches.isEmpty()) return A11yLocateResult.NotFound
        if (matches.size > 1) return A11yLocateResult.Ambiguous(matches.size)
        val node = matches.single()
        return when {
            node.clickable -> A11yLocateResult.Found(node)
            allowGestureFallback -> null
            else -> A11yLocateResult.NotClickable
        }
    }

    private fun hasSemanticAnchor(node: A11yNode): Boolean =
        node.resourceId.isNotBlank() || node.text.isNotBlank() || node.description.isNotBlank()

    /** 越界或零面积的节点不可见，不能作为等待/点击目标。 */
    private fun hasVisibleBounds(value: String): Boolean {
        val parts = value.split(',').map { it.trim().toIntOrNull() ?: return false }
        return parts.size == 4 && parts[2] > parts[0] && parts[3] > parts[1]
    }
}
