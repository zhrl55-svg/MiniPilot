package com.openminis.app.accessibility

import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Short-lived cache mapping opaque string IDs (e.g. "a3f2") to live
 * AccessibilityNodeInfo references. AccessibilityNodeInfo has no durable
 * identity across calls — `ui dump` allocates fresh objects every time
 * the framework re-enumerates the tree, but the AI agent expects to
 * reference a node by id seconds later in `tap node a3f2`.
 *
 * Entries expire after [TTL_MS] or when [clear] is called (e.g. on
 * service destroy).
 *
 * The registry also remembers, per node, what the element looked like when
 * it was dumped. That snapshot is what makes a *stale* target detectable:
 * a recycled list row keeps its node id but now shows something else, so
 * the agent must be told "the row now reads 购物车" instead of having a
 * blind click land on the wrong item.
 *
 * Snapshots are additionally indexed by content fingerprint, so a
 * `tap fingerprint <fp>` that no longer resolves can say *what* changed
 * rather than only that the target is gone.
 */
class NodeRegistry {
    private data class Entry(
        val node: AccessibilityNodeInfo,
        val createdAt: Long,
        val snapshot: A11yGrounding.NodeSnap? = null,
    )

    private data class SnapshotEntry(
        val snapshot: A11yGrounding.NodeSnap,
        val createdAt: Long,
    )

    private val map = ConcurrentHashMap<String, Entry>()
    private val byFingerprint = ConcurrentHashMap<String, SnapshotEntry>()
    private val seq = AtomicLong(0)

    /**
     * Registers a node and returns its short-lived id.
     *
     * [snapshot] is the element's identity at this moment; passing it lets a
     * later call detect that the element changed under the agent's feet.
     */
    fun put(node: AccessibilityNodeInfo, snapshot: A11yGrounding.NodeSnap? = null): String {
        evictExpired()
        val id = nextId()
        val now = System.currentTimeMillis()
        map[id] = Entry(node, now, snapshot)
        if (snapshot != null) {
            byFingerprint[A11yGrounding.fingerprint(snapshot)] = SnapshotEntry(snapshot, now)
        }
        return id
    }

    fun get(id: String): AccessibilityNodeInfo? = entry(id)?.node

    /** The snapshot taken when [id] was registered, if any. */
    fun snapshotOf(id: String): A11yGrounding.NodeSnap? = entry(id)?.snapshot

    /** The last known shape of the element carrying [fingerprint]. */
    fun snapshotOfFingerprint(fingerprint: String): A11yGrounding.NodeSnap? {
        val e = byFingerprint[fingerprint] ?: return null
        if (System.currentTimeMillis() - e.createdAt > TTL_MS) {
            byFingerprint.remove(fingerprint)
            return null
        }
        return e.snapshot
    }

    fun clear() {
        map.clear()
        byFingerprint.clear()
    }

    private fun entry(id: String): Entry? {
        val e = map[id] ?: return null
        if (System.currentTimeMillis() - e.createdAt > TTL_MS) {
            map.remove(id)
            return null
        }
        return e
    }

    private fun evictExpired() {
        val now = System.currentTimeMillis()
        val it = map.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (now - e.value.createdAt > TTL_MS) it.remove()
        }
        val fit = byFingerprint.entries.iterator()
        while (fit.hasNext()) {
            val e = fit.next()
            if (now - e.value.createdAt > TTL_MS) fit.remove()
        }
    }

    private fun nextId(): String {
        return java.lang.Long.toString(seq.incrementAndGet() and 0xFFFFFL, 36).padStart(4, '0')
    }

    companion object {
        const val TTL_MS = 60_000L
    }
}
