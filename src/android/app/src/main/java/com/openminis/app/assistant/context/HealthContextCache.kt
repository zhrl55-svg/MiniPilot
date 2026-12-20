package com.openminis.app.assistant.context

import android.content.Context
import com.openminis.app.logging.AppLogger
import com.openminis.app.offload.HealthManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.time.Duration

/**
 * [PLAN-health-connect v2 Step 3] Cached steps/sleep lines for the per-message
 * context block, modeled directly on [WeatherContextCache] -- same shape,
 * same reasoning: a model request must never wait on a Health Connect query
 * (which itself waits on a binder call into another app's process). This
 * cache is warmed by [refreshAsync] on a background coroutine and only ever
 * read by [cachedStepsLine]/[cachedSleepLine], which are pure reads of
 * whatever was last fetched.
 *
 * TTL is 20 minutes -- inside the plan's 15-30 minute range (section 3 of
 * PLAN-health-connect.md). Shorter than weather's 30 minutes because a step
 * count is cheap to refetch (no network call, no reverse geocode) and
 * "how many steps so far" is a line people actually re-ask about more often
 * within a session than the weather.
 *
 * Unlike weather/location, this cache is gated by TWO independent switches
 * that [ContextAssembler.collect] already checks before calling in here:
 * [ContextInjectionSettings.Config.health] (does the user want this in the
 * standing context at all) and the Health Connect READ_STEPS/READ_SLEEP
 * permission grant itself (checked implicitly: [HealthManager]'s read
 * functions return null with no permission, same as any other failure, so a
 * revoked grant just makes the line quietly disappear -- no crash, no stale
 * data, matching the plan's section 10 acceptance item 6).
 */
object HealthContextCache {

    private const val TAG = "HealthContext"
    private const val TTL_MS = 20 * 60 * 1000L
    private const val RETRY_MS = 5 * 60 * 1000L

    @Volatile private var stepsLine: String? = null
    @Volatile private var stepsAtMs: Long = 0L

    @Volatile private var sleepLine: String? = null
    @Volatile private var sleepAtMs: Long = 0L

    @Volatile private var lastAttemptMs: Long = 0L

    private val refreshLock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Whether a value fetched at [fetchedAtMs] is still fresh at [nowMs].
     * Pulled out as a pure function (rather than inlined per-field like
     * [WeatherContextCache] does) so the TTL hit/expiry boundary has a direct
     * unit test (HealthContextCacheTest) with no coroutine or Context
     * involved.
     */
    internal fun isFresh(fetchedAtMs: Long, nowMs: Long, ttlMs: Long = TTL_MS): Boolean =
        fetchedAtMs > 0L && nowMs - fetchedAtMs in 0..ttlMs

    fun cachedStepsLine(now: Long = System.currentTimeMillis()): String? {
        val line = stepsLine ?: return null
        return if (isFresh(stepsAtMs, now)) line else null
    }

    fun cachedSleepLine(now: Long = System.currentTimeMillis()): String? {
        val line = sleepLine ?: return null
        return if (isFresh(sleepAtMs, now)) line else null
    }

    /** Test/preview hook: inject a value directly without going through Health Connect. */
    internal fun primeForTest(steps: String?, stepsAtMs: Long, sleep: String?, sleepAtMs: Long) {
        this.stepsLine = steps
        this.stepsAtMs = stepsAtMs
        this.sleepLine = sleep
        this.sleepAtMs = sleepAtMs
    }

    /**
     * Refreshes whichever of steps/sleep is stale (or [force]d), rate-limited
     * the same way as [WeatherContextCache.refreshAsync] so a burst of
     * messages cannot start a burst of Health Connect queries.
     */
    fun refreshAsync(context: Context, force: Boolean = false) {
        val now = System.currentTimeMillis()
        synchronized(refreshLock) {
            if (!force && now - lastAttemptMs < RETRY_MS) return
            lastAttemptMs = now
        }
        val appContext = context.applicationContext
        scope.launch {
            try {
                if (!HealthManager.isAvailable(appContext)) return@launch
                val attemptMs = System.currentTimeMillis()
                if (force || cachedStepsLine(attemptMs) == null) {
                    val steps = HealthManager.readStepsYesterday(appContext)
                    if (steps != null) {
                        stepsLine = formatSteps(steps)
                        stepsAtMs = System.currentTimeMillis()
                    }
                }
                if (force || cachedSleepLine(attemptMs) == null) {
                    val sleep = HealthManager.readSleepLastNight(appContext)
                    if (sleep != null) {
                        sleepLine = formatSleep(sleep)
                        sleepAtMs = System.currentTimeMillis()
                    }
                }
            } catch (t: Throwable) {
                AppLogger.warning(TAG, "health context refresh failed: ${t.message}")
            }
        }
    }

    /** `8,432 steps` -- grouped so the model (and a user-visible preview) doesn't misread 8432 as "84.32". */
    internal fun formatSteps(steps: Int): String =
        "%,d steps".format(java.util.Locale.US, steps)

    /** `6h 42m` / `45m` (sub-hour sessions, e.g. a nap-only "last night"). */
    internal fun formatSleep(duration: Duration): String {
        val hours = duration.toHours()
        val minutes = duration.toMinutesPart()
        return if (hours > 0) "${hours}h ${minutes}m" else "${minutes}m"
    }
}
