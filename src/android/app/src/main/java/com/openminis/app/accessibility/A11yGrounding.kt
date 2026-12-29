package com.openminis.app.accessibility

/**
 * Grounding helpers for `android-a11y-cli`: the pure half of "find an
 * element → click it → prove it worked".
 *
 * Everything here is free of `AccessibilityNodeInfo` on purpose, so the
 * decision logic can be unit-tested on the JVM. The handler maps a live node
 * onto [NodeSnap] and calls in here; nothing in this file touches a framework
 * type.
 *
 * Two problems, two mechanisms:
 *
 * 1. **Node ids do not survive a re-dump.** `ui dump` allocates a fresh
 *    `nodeId` every time, so an id captured seconds earlier may already point
 *    at a recycled view, and the agent is left tapping a remembered
 *    coordinate. [fingerprint] derives a *content* identity from
 *    (role, viewId, label, package) instead: it survives re-dumps, and it
 *    changes exactly when the element itself changed. [staleDiff] compares two
 *    fingerprints and names the difference, so the agent is told *what*
 *    changed ("the button now reads 登录中") instead of just "gone".
 *
 * 2. **"The second result" is a deterministic question.** [selectOrdinal]
 *    turns a 1-based ordinal ("第二个") into the node a human would pick:
 *    top to bottom, then left to right within a row — reading order, not the
 *    adapter order a RecyclerView reports.
 */
object A11yGrounding {

    /**
     * A node reduced to the facts that decide identity and staleness.
     *
     * [label] is the name the agent was shown (`ui dump`'s `name` field):
     * the node's own text/description, or the label aggregated from its
     * children when the node itself carries none.
     */
    data class NodeSnap(
        val role: String,
        val label: String,
        val viewId: String,
        val packageName: String,
        val centerX: Int,
        val centerY: Int,
    )

    /** What changed between two snapshots of the same element. */
    enum class StaleKind {
        /** Nothing that identifies the element changed. */
        SAME,
        /** The element's own text/label changed. */
        CONTENT,
        /** The element moved on screen. */
        MOVED,
        /** The element's role or viewId changed — a different widget. */
        REPLACED,
    }

    data class StaleDiff(val kind: StaleKind, val detail: String)

    /**
     * A stable, content-derived identity for an element.
     *
     * Role and viewId say *what kind of widget* it is; the label says *which
     * one*; the package keeps two identically-named widgets in different apps
     * apart. Position is deliberately **excluded**: a fingerprint that moved
     * with the element could not be used to detect that the element itself
     * changed, which is the whole point.
     *
     * The result is 8 hex characters — short enough to sit in a `ui dump` row
     * without bloating the prompt, and still specific enough to name one
     * element among a few hundred.
     */
    fun fingerprint(snap: NodeSnap): String =
        hex(fnv1a(listOf(snap.role, snap.viewId, snap.label, snap.packageName).joinToString("")))

    /**
     * Compares the snapshot the agent saw against the one that is live now,
     * and names the difference.
     */
    fun staleDiff(expected: NodeSnap, current: NodeSnap): StaleDiff {
        if (expected.role != current.role || expected.viewId != current.viewId) {
            return StaleDiff(
                StaleKind.REPLACED,
                "role/viewId changed: ${expected.role}/${expected.viewId.ifBlank { "-" }} " +
                    "→ ${current.role}/${current.viewId.ifBlank { "-" }}",
            )
        }
        if (expected.label != current.label) {
            return StaleDiff(
                StaleKind.CONTENT,
                "label changed: \"${expected.label}\" → \"${current.label}\"",
            )
        }
        if (expected.centerX != current.centerX || expected.centerY != current.centerY) {
            return StaleDiff(
                StaleKind.MOVED,
                "moved: (${expected.centerX},${expected.centerY}) → (${current.centerX},${current.centerY})",
            )
        }
        return StaleDiff(StaleKind.SAME, "unchanged")
    }

    /** True when two snapshots describe the same widget, whatever it now says. */
    fun sameIdentity(a: NodeSnap, b: NodeSnap): Boolean =
        a.role == b.role && a.viewId == b.viewId && a.packageName == b.packageName

    /**
     * Index (into [candidates]) of the [ordinal]-th candidate in reading
     * order, or null when the ordinal is out of range.
     *
     * "第二个结果" means second *as a human reads it*: top to bottom, then
     * left to right within a row. Sorting by (y, x) therefore, not by tree
     * order — the tree order of a RecyclerView is adapter order, which for a
     * two-column grid is not what the user sees.
     */
    fun selectOrdinal(candidates: List<NodeSnap>, ordinal: Int): Int? {
        if (ordinal < 1 || ordinal > candidates.size) return null
        // Group into visual lines first (two items on the same row rarely
        // share an exact centre y), then order left-to-right within a line.
        val byY = candidates.indices.sortedWith(
            compareBy({ candidates[it].centerY }, { candidates[it].centerX }),
        )
        val order = ArrayList<Int>(candidates.size)
        var row = mutableListOf<Int>()
        for (idx in byY) {
            if (row.isNotEmpty() &&
                candidates[idx].centerY - candidates[row.first()].centerY > ROW_TOLERANCE_PX
            ) {
                order += row.sortedBy { candidates[it].centerX }
                row = mutableListOf()
            }
            row.add(idx)
        }
        order += row.sortedBy { candidates[it].centerX }
        return order[ordinal - 1]
    }

    /**
     * Tree-level diff of two screens, by visible label.
     *
     * [before] and [after] are the label sets collected before and after the
     * action. The result lists what appeared and what disappeared — the
     * Android-native equivalent of OpenSky's pixel-block comparison, and a
     * far cheaper and more precise signal than a screenshot diff.
     *
     * Comparison is set-based on trimmed, non-blank labels.
     */
    fun diff(before: List<String>, after: List<String>): TreeDiff {
        val b = before.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val a = after.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        return TreeDiff(
            added = (a - b).toList(),
            removed = (b - a).toList(),
        )
    }

    data class TreeDiff(val added: List<String>, val removed: List<String>) {
        val changed: Boolean get() = added.isNotEmpty() || removed.isNotEmpty()
    }

    /**
     * True when the node is an *aggregate container*: a group that carries no
     * text of its own and only shows the words of its children.
     *
     * Tapping such a container is a silent wrong tap — the click lands on
     * whatever happens to sit at the container's centre, which is rarely what
     * the agent meant. The list container of a settings screen is the
     * classic case: its label reads like a sentence of every row on the
     * page, so it matches many searches and its centre is an arbitrary row.
     *
     * Three things keep a node out of this category, because they all mean
     * "this node is the thing to press":
     * - the node is actionable itself (a clickable row, a switch, a slider);
     * - the node has a clickable ancestor, which is where the tap would
     *   actually land;
     * - the node has a label of its own (a passive text label, a status-bar
     *   caption) and therefore names a specific thing.
     */
    fun isAggregateContainer(
        ownLabel: String,
        actionable: Boolean,
        hasActionableAncestor: Boolean,
    ): Boolean = ownLabel.isBlank() && !actionable && !hasActionableAncestor

    /**
     * 32-bit FNV-1a. Small, stable across processes and Android versions —
     * a fingerprint that depended on `String.hashCode` would be at the mercy
     * of the platform, and one that depended on object identity would be
     * useless.
     */
    private fun fnv1a(s: String): Int {
        var h = -2128831035 // 0x811C9DC5
        for (c in s) {
            h = h xor (c.code and 0xFF)
            h *= 16777619
        }
        return h
    }

    private fun hex(h: Int): String {
        val sb = StringBuilder(8)
        for (i in 7 downTo 0) {
            val v = (h ushr (i * 4)) and 0xF
            sb.append("0123456789abcdef"[v])
        }
        return sb.toString()
    }

    /** Vertical slack (px) within which two nodes count as one visual line. */
    private const val ROW_TOLERANCE_PX = 24
}
