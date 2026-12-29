package com.openminis.app.accessibility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure contract tests for the grounding helpers.
 *
 * These pin the two promises the `android-a11y-cli` makes to the agent: a
 * fingerprint identifies an element across re-dumps, and an ordinal picks
 * what a human would call "the second one".
 */
class A11yGroundingTest {

    private fun snap(
        role: String = "Button",
        label: String = "登录",
        viewId: String = "com.x:id/login",
        pkg: String = "com.x",
        x: Int = 100,
        y: Int = 200,
    ) = A11yGrounding.NodeSnap(role, label, viewId, pkg, x, y)

    @Test
    fun `a fingerprint survives a re-dump of the same element`() {
        val a = snap()
        val b = snap()
        assertEquals(A11yGrounding.fingerprint(a), A11yGrounding.fingerprint(b))
    }

    @Test
    fun `a fingerprint survives the element moving`() {
        // The whole point: the node id changes on every dump and the
        // coordinate goes stale as soon as the list scrolls, but the
        // element is still the same element.
        val before = snap(x = 100, y = 200)
        val after = snap(x = 100, y = 640)
        assertEquals(A11yGrounding.fingerprint(before), A11yGrounding.fingerprint(after))
    }

    @Test
    fun `a fingerprint changes when the label changes`() {
        assertNotEquals(
            A11yGrounding.fingerprint(snap(label = "登录")),
            A11yGrounding.fingerprint(snap(label = "登录中")),
        )
    }

    @Test
    fun `a fingerprint changes when the role or the viewId changes`() {
        assertNotEquals(
            A11yGrounding.fingerprint(snap(role = "Button")),
            A11yGrounding.fingerprint(snap(role = "Text")),
        )
        assertNotEquals(
            A11yGrounding.fingerprint(snap(viewId = "com.x:id/login")),
            A11yGrounding.fingerprint(snap(viewId = "com.x:id/logout")),
        )
    }

    @Test
    fun `the same widget in two apps has two fingerprints`() {
        assertNotEquals(
            A11yGrounding.fingerprint(snap(pkg = "com.a")),
            A11yGrounding.fingerprint(snap(pkg = "com.b")),
        )
    }

    @Test
    fun `stale detection names what changed`() {
        val remembered = snap(label = "登录", x = 10, y = 20)

        val content = A11yGrounding.staleDiff(remembered, snap(label = "登录中", x = 10, y = 20))
        assertEquals(A11yGrounding.StaleKind.CONTENT, content.kind)
        assertTrue(content.detail.contains("登录中"))

        val moved = A11yGrounding.staleDiff(remembered, snap(label = "登录", x = 10, y = 900))
        assertEquals(A11yGrounding.StaleKind.MOVED, moved.kind)

        val replaced = A11yGrounding.staleDiff(remembered, snap(role = "Text", label = "登录", x = 10, y = 20))
        assertEquals(A11yGrounding.StaleKind.REPLACED, replaced.kind)

        val same = A11yGrounding.staleDiff(remembered, snap(label = "登录", x = 10, y = 20))
        assertEquals(A11yGrounding.StaleKind.SAME, same.kind)
    }

    @Test
    fun `identity ignores the label so a renamed element is still recognised`() {
        assertTrue(A11yGrounding.sameIdentity(snap(label = "登录"), snap(label = "登录中")))
        assertTrue(!A11yGrounding.sameIdentity(snap(viewId = "a"), snap(viewId = "b")))
    }

    @Test
    fun `an ordinal picks the nth element in reading order`() {
        // Laid out as two rows of two: a b / c d. Reading order is a, b, c, d
        // — top to bottom, then left to right — not adapter order.
        val a = snap(label = "a", x = 10, y = 10)
        val b = snap(label = "b", x = 200, y = 10)
        val c = snap(label = "c", x = 10, y = 100)
        val d = snap(label = "d", x = 200, y = 100)
        val all = listOf(a, b, c, d)

        fun labelAt(ordinal: Int): String? =
            A11yGrounding.selectOrdinal(all, ordinal)?.let { all[it].label }

        assertEquals("a", labelAt(1))
        assertEquals("b", labelAt(2))
        assertEquals("c", labelAt(3))
        assertEquals("d", labelAt(4))
    }

    @Test
    fun `an out of range ordinal selects nothing`() {
        val one = snap()
        assertNull(A11yGrounding.selectOrdinal(listOf(one), 2))
        assertNull(A11yGrounding.selectOrdinal(listOf(one), 0))
        assertNull(A11yGrounding.selectOrdinal(emptyList(), 1))
    }

    @Test
    fun `the tree diff lists what appeared and what disappeared`() {
        val diff = A11yGrounding.diff(
            listOf("商品A", "¥12", "购物车"),
            listOf("商品B", "¥12", "购物车", "结算"),
        )
        assertEquals(listOf("商品B", "结算"), diff.added)
        assertEquals(listOf("商品A"), diff.removed)
        assertTrue(diff.changed)
    }

    @Test
    fun `an unchanged screen has an empty diff`() {
        val diff = A11yGrounding.diff(listOf("a", "b"), listOf("a", "b"))
        assertTrue(diff.added.isEmpty())
        assertTrue(diff.removed.isEmpty())
        assertTrue(!diff.changed)
    }

    @Test
    fun `the diff ignores blank labels`() {
        val diff = A11yGrounding.diff(listOf("a", "", "  "), listOf("a"))
        assertTrue(diff.added.isEmpty())
        assertTrue(diff.removed.isEmpty())
    }

    @Test
    fun `a fingerprint is 8 hex characters`() {
        val fp = A11yGrounding.fingerprint(snap())
        assertEquals(8, fp.length)
        assertTrue(fp.all { it in "0123456789abcdef" })
    }

    @Test
    fun `ordinal treats slightly uneven y on the same row as one line`() {
        // Two items on the same visual row, their centres a few px apart:
        // the left one still reads before the right one.
        val left = snap(label = "left", x = 100, y = 205)
        val right = snap(label = "right", x = 500, y = 200)
        val ordered = listOf(right, left)
        assertEquals(1, A11yGrounding.selectOrdinal(ordered, 1))
        assertEquals(0, A11yGrounding.selectOrdinal(ordered, 2))
    }

    @Test
    fun `an aggregate container is refused as a tap target`() {
        // A list whose own label is empty but which aggregates its children's
        // words: tapping it lands on whatever happens to sit at its centre.
        assertTrue(A11yGrounding.isAggregateContainer(ownLabel = "", actionable = false, hasActionableAncestor = false))
    }

    @Test
    fun `a clickable row is not an aggregate container`() {
        // Settings rows expose no text of their own and are clickable: they
        // must keep working.
        assertFalse(A11yGrounding.isAggregateContainer(ownLabel = "", actionable = true, hasActionableAncestor = false))
    }

    @Test
    fun `a node with a clickable ancestor is not an aggregate container`() {
        assertFalse(A11yGrounding.isAggregateContainer(ownLabel = "", actionable = false, hasActionableAncestor = true))
    }

    @Test
    fun `a passive node with its own label is not an aggregate container`() {
        // A status-bar label is passive but names itself.
        assertFalse(A11yGrounding.isAggregateContainer(ownLabel = "4G", actionable = false, hasActionableAncestor = false))
    }
}
