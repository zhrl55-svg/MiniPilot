package com.openminis.app.scheduled

import java.util.concurrent.ConcurrentHashMap

/**
 * [T-conditional-trigger] PLAN sec.4 / sec.3.3 -- the combination-logic layer for
 * [ConditionSpec.AllOf] / [ConditionSpec.AnyOf]. [ScheduledConditionTriggers]
 * owns the actual signal listening (battery broadcast, Wi-Fi network
 * callback, geofence, notification events); this object is the pure,
 * stateful piece in between: it remembers each continuous leaf's current
 * truth value and decides, from that plus "which event leaf just fired" (if
 * any), whether a task's whole condition tree is true right now.
 *
 * The central rule (PLAN sec.3.3, repeated here because it is the one detail
 * that is easy to get wrong): [ConditionSpec.BatteryBelow] / [WifiSsidChanged]
 * / [GeoFence] are CONTINUOUS -- once true they stay true until the
 * underlying signal changes back, not just for the instant of the crossing.
 * [NotificationKeyword] / [NotificationSemantic] are EVENTS -- true only at
 * the instant their notification arrives. [evaluate] treats the two
 * differently: continuous leaves read [snapshot], event leaves compare their
 * own [ConditionSpec.leafId] against [firedEventLeafId] and are true only
 * when they match (so an event leaf that is NOT the one that just fired is
 * always false in a single evaluation -- there is no "it already fired
 * earlier" memory for events, by design).
 */
object ScheduledConditionEvaluator {

    /**
     * Current truth value of every continuous leaf this process has heard
     * about at least once, keyed by [ConditionSpec.leafId]. A leaf nobody has
     * ever reported a reading for is treated as false by [evaluate] (absent
     * from the map), which is the conservative choice: a task should not
     * fire because of a signal it never actually observed.
     */
    private val leafState = ConcurrentHashMap<String, Boolean>()

    /**
     * The last composed ([evaluate]) result seen for each task id. Firing is
     * edge-triggered on THIS value, not on the leaf's own crossing: PLAN sec.8
     * acceptance test 6 requires that `AllOf([BatteryBelow(20), WifiSsidChanged("home")])`
     * fires exactly once, at the moment both are true together, no matter
     * which one became true last -- i.e. the edge is on the composed result,
     * not on either leaf individually.
     */
    private val taskLastResult = ConcurrentHashMap<String, Boolean>()

    /** Read-only snapshot for tests / diagnostics. */
    fun snapshot(): Map<String, Boolean> = leafState.toMap()

    /** Current value of one continuous leaf (false if never reported). */
    fun currentLeafState(leafId: String): Boolean = leafState[leafId] ?: false

    /** Forget everything -- tests only (a real process never needs this). */
    internal fun resetForTest() {
        leafState.clear()
        taskLastResult.clear()
    }

    /**
     * Pure function: given a condition tree and the current truth of every
     * continuous leaf (by [ConditionSpec.leafId]), decide whether it is true.
     * [firedEventLeafId] names the ONE event leaf considered true in this
     * evaluation (null when this call is not evaluating in response to an
     * event, e.g. a continuous-leaf-only re-check); every other event leaf
     * is false. Safe to call directly in unit tests (PLAN sec.8 item 8).
     */
    fun evaluate(spec: ConditionSpec, snapshot: Map<String, Boolean>, firedEventLeafId: String?): Boolean =
        when (spec) {
            is ConditionSpec.BatteryBelow, is ConditionSpec.WifiSsidChanged, is ConditionSpec.GeoFence ->
                snapshot[spec.leafId()] ?: false
            is ConditionSpec.NotificationKeyword, is ConditionSpec.NotificationSemantic ->
                firedEventLeafId != null && spec.leafId() == firedEventLeafId
            is ConditionSpec.AllOf -> spec.children.all { evaluate(it, snapshot, firedEventLeafId) }
            is ConditionSpec.AnyOf -> spec.children.any { evaluate(it, snapshot, firedEventLeafId) }
        }

    /**
     * A continuous leaf's value changed (or is being reported for the first
     * time). Updates the snapshot, then re-evaluates every task that
     * references [leafId] anywhere in its tree and reports the new composed
     * result through [onComposedResult] for each -- the caller (
     * [ScheduledConditionTriggers]) decides what "fire" means (claim + run).
     *
     * [tasks] is passed in rather than read from the store here so this
     * stays testable without Android / a real [ScheduledTaskStore]; the
     * production caller passes `ScheduledTaskManager(context).list()`.
     */
    fun onContinuousLeafChanged(
        leafId: String,
        isTrue: Boolean,
        tasks: List<ScheduledTask>,
        onComposedResult: (ScheduledTask, Boolean) -> Unit,
    ) {
        leafState[leafId] = isTrue
        val snap = snapshot()
        for (task in tasks) {
            if (!task.enabled || task.triggerKind != ScheduledTriggerKind.CONDITIONAL) continue
            val spec = ConditionSpec.decode(task.conditionSpec) ?: continue
            if (spec.collectLeaves().none { it.isLeaf && it.leafId() == leafId }) continue
            val result = evaluate(spec, snap, firedEventLeafId = null)
            reportAndMaybeFire(task.id, result, onComposedResult, task)
        }
    }

    /**
     * An event leaf ([ConditionSpec.NotificationKeyword] /
     * [ConditionSpec.NotificationSemantic]) fired for [task]. Unlike the
     * continuous path, this does one-shot tree evaluation (PLAN sec.3.3: no
     * snapshot storage for events) and -- because the event occurrence IS
     * the edge -- fires immediately on a true result rather than comparing
     * against [taskLastResult]. Still updates [taskLastResult] so a
     * subsequent continuous-leaf change does not treat this moment as the
     * previous state.
     */
    fun onEventLeafFired(task: ScheduledTask, firedLeafId: String, onFire: (ScheduledTask) -> Unit) {
        val spec = ConditionSpec.decode(task.conditionSpec) ?: return
        val result = evaluate(spec, snapshot(), firedEventLeafId = firedLeafId)
        taskLastResult[task.id] = result
        if (result) onFire(task)
    }

    /** Shared edge-detection: fires [task] through [onComposedResult] only on a false -> true transition. */
    private fun reportAndMaybeFire(
        taskId: String,
        result: Boolean,
        onComposedResult: (ScheduledTask, Boolean) -> Unit,
        task: ScheduledTask,
    ) {
        val last = taskLastResult.put(taskId, result) ?: false
        if (!last && result) onComposedResult(task, true)
    }

    /**
     * Seed [taskLastResult] for [task] from the CURRENT snapshot without
     * firing, so a task that starts out already satisfied (e.g. re-enabled
     * while the phone is already below the battery threshold) does not fire
     * the instant listening begins -- it fires on the NEXT transition, like
     * every other edge in this file. Idempotent; safe to call repeatedly
     * (e.g. once per [ScheduledConditionTriggers.ensureListening] task scan).
     */
    fun primeTask(task: ScheduledTask) {
        val spec = ConditionSpec.decode(task.conditionSpec) ?: return
        taskLastResult.putIfAbsent(task.id, evaluate(spec, snapshot(), firedEventLeafId = null))
    }

    /** Drop bookkeeping for a task that was deleted or disabled, so a future re-enable primes fresh. */
    fun forgetTask(taskId: String) {
        taskLastResult.remove(taskId)
    }
}
