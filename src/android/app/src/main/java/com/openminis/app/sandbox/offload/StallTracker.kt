package com.openminis.app.sandbox.offload

/**
 * Counts consecutive action steps that left the screen unchanged.
 *
 * [m-20270101-001] Pure logic, no Android dependency — unit-tested in
 * StallTrackerTest.
 *
 * Only *action* steps (tap / input / ...) feed this counter: observation
 * steps (wait / assert / sleep) neither reset nor advance it, so a flow
 * that waits for a slow load is never mistaken for a stall.
 */
internal class StallTracker(threshold: Int) {

    private val threshold: Int

    init {
        require(threshold >= 1) { "threshold must be >= 1" }
        this.threshold = threshold
    }

    private var streak = 0

    /**
     * Record one action step's outcome.
     *
     * @param changed true when the screen signature differs from before the step.
     * @return true when [threshold] consecutive unchanged action steps have
     *   been observed — the caller stops the flow.
     */
    fun observe(changed: Boolean): Boolean {
        streak = if (changed) 0 else streak + 1
        return streak >= threshold
    }
}
