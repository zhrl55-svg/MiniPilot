package com.openminis.app.a11yflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import pocketagent.engines.a11y.A11yLimits
import pocketagent.engines.a11y.A11yLocateResult
import pocketagent.engines.a11y.A11ySnapshot
import pocketagent.engines.a11y.A11yTarget

class A11yFlowTreeMapperTest {

    private class FakeNode(
        override val text: String = "",
        override val description: String = "",
        override val resourceId: String = "",
        override val bounds: String = "0,0,100,40",
        override val clickable: Boolean = false,
        override val sensitive: Boolean? = false,
        override val children: List<HostA11yNode> = emptyList(),
    ) : HostA11yNode

    private fun snapshotOf(vararg nodes: FakeNode) = A11ySnapshot(
        packageName = "com.huawei.fastapp",
        window = "快应用中心",
        nodes = nodes.map {
            pocketagent.engines.a11y.A11yNode(
                id = it.text.ifBlank { it.resourceId },
                text = it.text,
                description = it.description,
                resourceId = it.resourceId,
                bounds = it.bounds,
                clickable = it.clickable,
                sensitive = it.sensitive,
            )
        },
        text = nodes.joinToString(" ") { it.text },
    )

    @Test
    fun `duplicate view ids map to unique path ids`() {
        val duplicate = FakeNode(text = "美团外卖", resourceId = "app:id/icon")
        val root = FakeNode(children = listOf(duplicate, duplicate))

        val snapshot = A11yFlowTreeMapper.map(root, "com.huawei.fastapp", "快应用中心")

        assertEquals(3, snapshot.nodes.size)
        assertEquals(3, snapshot.nodes.map { it.id }.toSet().size)
        assertEquals("com.huawei.fastapp", snapshot.packageName)
        assertEquals("快应用中心", snapshot.window)
    }

    @Test
    fun `sensitive flag is preserved and unknown stays null`() {
        val root = FakeNode(children = listOf(
            FakeNode(text = "密码", sensitive = true),
            FakeNode(text = "搜索", sensitive = false),
            FakeNode(text = "未知", sensitive = null),
        ))

        val snapshot = A11yFlowTreeMapper.map(root, null, null)

        assertEquals(listOf(false, true, false, null), snapshot.nodes.map { it.sensitive })
        assertEquals("unknown_window", snapshot.window)
    }

    @Test
    fun `locate returns found for clickable node`() {
        val snapshot = snapshotOf(FakeNode(text = "美团外卖", clickable = true))

        val result = A11yFlowTreeMapper.locate(
            snapshot,
            A11yTarget(text = "美团外卖"),
            allowGestureFallback = false,
        )

        assertTrue(result is A11yLocateResult.Found)
    }

    @Test
    fun `locate allows gesture fallback only when requested`() {
        val snapshot = snapshotOf(FakeNode(text = "美团外卖", clickable = false))

        assertNull(A11yFlowTreeMapper.locate(
            snapshot,
            A11yTarget(text = "美团外卖"),
            allowGestureFallback = true,
        ))
        assertTrue(A11yFlowTreeMapper.locate(
            snapshot,
            A11yTarget(text = "美团外卖"),
            allowGestureFallback = false,
        ) is A11yLocateResult.NotClickable)
    }

    @Test
    fun `locate reports ambiguity and missing target`() {
        val duplicate = snapshotOf(
            FakeNode(text = "美团外卖", clickable = true),
            FakeNode(text = "美团外卖", clickable = true),
        )
        assertTrue(A11yFlowTreeMapper.locate(
            duplicate,
            A11yTarget(text = "美团外卖"),
            allowGestureFallback = false,
        ) is A11yLocateResult.Ambiguous)

        assertTrue(A11yFlowTreeMapper.locate(
            snapshotOf(FakeNode(text = "搜索")),
            A11yTarget(text = "美团外卖"),
            allowGestureFallback = false,
        ) is A11yLocateResult.NotFound)
    }

    @Test
    fun `oversized_tree_is_capped_at_max_nodes`() {
        // 畸形树（超出上限的宽平铺 + 深链）必须在已访问节点数触顶时停止，
        // 快照/序列化不撑爆。根节点不可见，因此可见快照数 = MAX_NODES - 1。
        val invisible = "0,0,0,0"
        val wideChildren = (0 until A11yLimits.MAX_NODES + 20).map { index ->
            FakeNode(text = "node-$index")
        }
        val wideRoot = FakeNode(bounds = invisible, children = wideChildren)

        val wide = A11yFlowTreeMapper.map(wideRoot, "com.huawei.fastapp", "快应用中心")
        assertEquals(A11yLimits.MAX_NODES - 1, wide.nodes.size)
        assertEquals(A11yLimits.MAX_NODES - 1, wide.nodes.map { it.id }.toSet().size)
        assertEquals(A11yLimits.MAX_NODES - 1, wide.nodes.count { it.text.isNotBlank() })

        // 深链受深度上限约束：根节点深度 0，最多访问到深度 MAX_DEPTH。
        val deepChild = (0 until A11yLimits.MAX_NODES).fold(FakeNode(text = "chain")) {
                child, _ -> FakeNode(text = "chain", children = listOf(child))
            }
        val deepRoot = FakeNode(text = "chain", children = listOf(deepChild))

        val deep = A11yFlowTreeMapper.map(deepRoot, "com.huawei.fastapp", "快应用中心")
        assertEquals(A11yLimits.MAX_DEPTH + 1, deep.nodes.size)
        assertEquals(A11yLimits.MAX_DEPTH + 1, deep.nodes.map { it.id }.toSet().size)
        assertEquals(A11yLimits.MAX_DEPTH + 1, deep.nodes.count { it.text.isNotBlank() })
    }

    /** 记录遍历访问与 children getter 物化的不可见节点，验证触顶后真的停止。 */
    private class CountingNode(
        val index: Int,
        val visitedIndices: MutableSet<Int>,
        private val childNodes: List<HostA11yNode> = emptyList(),
    ) : HostA11yNode {
        override val text: String = ""
        override val description: String = ""
        override val resourceId: String = ""
        // map 对每个进入 walk 的节点读取一次 bounds；在这里记账才是真实访问顺序。
        override val bounds: String get() {
            visitedIndices += index
            return "0,0,0,0"
        }
        override val clickable: Boolean = false
        override val sensitive: Boolean? = false
        override val children: List<HostA11yNode> get() {
            childrenAccesses++
            return childNodes
        }

        val childrenAccessCount: Int get() = childrenAccesses
        private var childrenAccesses = 0
    }

    @Test
    fun `all_invisible_tree_stops_at_max_nodes`() {
        // 全不可见节点不进快照；旧实现只按 append 计数，会无界递归整棵树。
        // 新实现对每个已访问节点计数，触顶即停，绝不访问后续节点的 children。
        val visited = mutableSetOf<Int>()
        val total = A11yLimits.MAX_NODES + 50
        val children = (0 until total).map { CountingNode(it, visited) }
        val root = CountingNode(-1, visited, children)

        val snapshot = A11yFlowTreeMapper.map(root, "com.huawei.fastapp", "快应用中心")

        assertTrue("全不可见树快照必须为空", snapshot.nodes.isEmpty())
        assertEquals("已访问节点数触顶", A11yLimits.MAX_NODES, visited.size)
        assertTrue("尾部节点不得被访问", (A11yLimits.MAX_NODES - 1 until total).none { it in visited })
        assertEquals("根 children 只物化一次", 1, root.childrenAccessCount)
    }

    @Test
    fun `all_invisible_deep_chain_stops_at_max_depth`() {
        // 超深不可见链：既不能爆栈，也不能继续访问深度上限之外的 children。
        val visited = mutableSetOf<Int>()
        var node: HostA11yNode = CountingNode(0, visited)
        for (i in 1 until A11yLimits.MAX_NODES + 20) {
            node = CountingNode(i, visited, listOf(node))
        }
        val snapshot = A11yFlowTreeMapper.map(node, "com.huawei.fastapp", "快应用中心")

        assertTrue(snapshot.nodes.isEmpty())
        assertEquals("深度上限 + 1 层节点", A11yLimits.MAX_DEPTH + 1, visited.size)
    }

    @Test
    fun `off-screen nodes with invalid bounds are not exposed`() {
        val root = FakeNode(children = listOf(
            FakeNode(text = "美团外卖", bounds = "373,2527,587,2454", clickable = false),
            FakeNode(text = "美团外卖", bounds = "106,873,333,922", clickable = true),
        ))

        val snapshot = A11yFlowTreeMapper.map(root, "com.huawei.fastapp", "快应用中心")

        assertEquals(1, snapshot.nodes.count { it.text == "美团外卖" })
        assertTrue(A11yFlowTreeMapper.locate(
            snapshot,
            A11yTarget(text = "美团外卖"),
            allowGestureFallback = false,
        ) is A11yLocateResult.Found)
    }
}
