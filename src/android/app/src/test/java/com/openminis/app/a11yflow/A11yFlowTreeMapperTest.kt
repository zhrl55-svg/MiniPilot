package com.openminis.app.a11yflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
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
