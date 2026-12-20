package com.openminis.app.scheduled

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import com.openminis.app.logging.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * [T-conditional-trigger] PLAN sec.4 -- listens to the signal sources a
 * [ScheduledTriggerKind.CONDITIONAL] task's [ConditionSpec] leaves can name,
 * and fires a task the moment its whole tree becomes true. Architecturally
 * this is the CONDITIONAL sibling of [ScheduledCompletionTriggers] (event
 * driven, no AlarmManager, [ScheduledTaskManager.claimOneShotFire] before
 * running) -- see that file's doc comment for the shape this one was
 * deliberately modeled on.
 *
 * Per-leaf-type responsibility (PLAN implementation order, sec.9):
 *  - Phase 1 [BatteryBelow]: a persistent `ACTION_BATTERY_CHANGED` receiver.
 *  - Phase 2 [ConditionSpec.NotificationKeyword]: subscribes
 *    [com.openminis.app.offload.NotificationInbox.events] and does a plain
 *    substring match.
 *  - Phase 3 [ConditionSpec.NotificationSemantic]: same subscription, but
 *    hands the match decision to [ScheduledConditionJudge] (a single-turn
 *    model call, rate-limited).
 *  - Phase 4 [WifiSsidChanged]: a [ConnectivityManager.NetworkCallback].
 *  - Phase 5 [GeoFence]: starts/stops [ScheduledGeoFenceService], which hosts
 *    AMap's `GeoFenceClient`, and receives its transition callback via
 *    [onGeoFenceTransition].
 *
 * Phase 6/7 (PLAN sec.3.3 combination semantics) lives in
 * [ScheduledConditionEvaluator] -- every leaf update funnels through it
 * rather than firing directly, so the continuous-state-vs-event distinction
 * and the AllOf/AnyOf tree evaluation are handled in exactly one place.
 */
object ScheduledConditionTriggers {

    private const val TAG = "ScheduledConditionTriggers"

    private val started = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var batteryReceiver: BroadcastReceiver? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    /** null = "not currently on any Wi-Fi network". Last reading only, for change-detection. */
    @Volatile private var lastWifiSsid: String? = null

    /**
     * Start every listener this process needs (idempotent -- cheap to call
     * on every [ScheduledTaskManager.create] / `update` / `setEnabled` /
     * `rescheduleAll` for a CONDITIONAL task, exactly like
     * [ScheduledCompletionTriggers.ensureListening]). Also re-primes the
     * evaluator for every enabled CONDITIONAL task and re-syncs the GeoFence
     * service's fence list, both of which DO need to run on every call (a
     * newly created task, or a task whose spec changed, needs this even once
     * the receivers are already registered).
     */
    fun ensureListening(context: Context) {
        val app = context.applicationContext
        if (started.compareAndSet(false, true)) {
            registerBatteryReceiver(app)
            registerWifiCallback(app)
            subscribeNotificationEvents(app)
            AppLogger.info(TAG, "listeners started (battery + wifi + notifications)")
        }
        primeAllTasks(app)
        syncGeoFenceService(app)
    }

    // ---------------------------------------------------------------
    // Shared plumbing
    // ---------------------------------------------------------------

    /** Leaves of type [T] across every enabled CONDITIONAL task's tree, deduped. */
    private inline fun <reified T : ConditionSpec> conditionalLeaves(tasks: List<ScheduledTask>): List<T> {
        val out = LinkedHashSet<T>()
        for (t in tasks) {
            if (!t.enabled || t.triggerKind != ScheduledTriggerKind.CONDITIONAL) continue
            val spec = ConditionSpec.decode(t.conditionSpec) ?: continue
            out += spec.collectLeavesOfType<T>()
        }
        return out.toList()
    }

    /**
     * Re-primes [ScheduledConditionEvaluator] for every enabled CONDITIONAL
     * task (no-op if already primed -- see [ScheduledConditionEvaluator.primeTask])
     * and forgets bookkeeping for anything no longer enabled/CONDITIONAL, so
     * a later re-enable primes fresh instead of reusing a stale composed
     * result.
     */
    private fun primeAllTasks(context: Context) {
        val tasks = ScheduledTaskManager(context).list()
        for (t in tasks) {
            if (t.enabled && t.triggerKind == ScheduledTriggerKind.CONDITIONAL) {
                ScheduledConditionEvaluator.primeTask(t)
            } else {
                ScheduledConditionEvaluator.forgetTask(t.id)
            }
        }
    }

    /** Push one continuous leaf's new reading through the evaluator; fires any task that newly becomes true. */
    private fun updateContinuousLeaf(context: Context, leafId: String, isTrue: Boolean, tasks: List<ScheduledTask>) {
        if (ScheduledConditionEvaluator.currentLeafState(leafId) == isTrue) return
        ScheduledConditionEvaluator.onContinuousLeafChanged(leafId, isTrue, tasks) { task, _ -> fireTask(context, task) }
    }

    private fun fireEventLeaf(context: Context, task: ScheduledTask, leafId: String) {
        ScheduledConditionEvaluator.onEventLeafFired(task, leafId) { t -> fireTask(context, t) }
    }

    /**
     * Claim the task's one-shot fire and dispatch it, mirroring
     * [ScheduledCompletionTriggers.onUpstreamFinished]'s claim-then-run shape
     * exactly (same reason: a condition can be reported true by more than
     * one signal source in quick succession -- e.g. a continuous leaf
     * re-check racing an event leaf -- and [ScheduledTaskManager.claimOneShotFire]
     * is what makes only one of them actually win).
     */
    private fun fireTask(context: Context, task: ScheduledTask) {
        scope.launch {
            val manager = ScheduledTaskManager(context)
            if (!manager.claimOneShotFire(task.id)) {
                AppLogger.info(TAG, "condition task ${task.id.take(8)} already claimed -- skipping duplicate fire")
                return@launch
            }
            ScheduledConditionEvaluator.forgetTask(task.id)
            AppLogger.info(TAG, "condition met -> firing ${task.id.take(8)} \"${task.label}\"")
            // [GH#197 precedent, same rule as ScheduledTaskAlarmReceiver] Never
            // wait here -- this runs on the shared `scope`, not inside any
            // BroadcastReceiver's goAsync window, but waitForCompletion=false
            // is still correct: the caller (a battery/wifi/notification
            // callback thread, or this coroutine) has nothing useful to do
            // with the agent loop's result, and ScheduledAgentRunner finishes
            // mark-fired + the completion notification off its own bgScope
            // regardless.
            ScheduledAgentRunner.run(context, task, waitForCompletion = false, scheduledFire = true)
        }
    }

    // ---------------------------------------------------------------
    // Phase 1: BatteryBelow
    // ---------------------------------------------------------------

    private fun registerBatteryReceiver(context: Context) {
        if (batteryReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                onBatteryChanged(context, intent)
            }
        }
        // ACTION_BATTERY_CHANGED is sticky: registering delivers the current
        // reading synchronously, which is also what seeds leafState before
        // the first primeAllTasks() call in ensureListening() runs.
        context.registerReceiver(receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        batteryReceiver = receiver
    }

    /** Same percent formula as ContextAssembler.batteryLine(), kept independent so this file has no UI-layer dependency. */
    private fun onBatteryChanged(context: Context, intent: Intent) {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level < 0 || scale <= 0) return
        val percent = level * 100 / scale
        val manager = ScheduledTaskManager(context)
        val tasks = manager.list()
        // [T-conditional-trigger] Crossing semantics (PLAN sec.4 Phase 1): a
        // leaf is "true" while percent is strictly below its threshold, for
        // as long as that holds -- not just at the instant of the crossing.
        // Edge detection (only fire once, on the false->true transition of
        // the task's COMPOSED result) lives in ScheduledConditionEvaluator,
        // not here -- this function only reports the current level.
        for (leaf in conditionalLeaves<ConditionSpec.BatteryBelow>(tasks)) {
            updateContinuousLeaf(context, leaf.leafId(), percent < leaf.percent, tasks)
        }
    }

    // ---------------------------------------------------------------
    // Phase 2 / 3: NotificationKeyword / NotificationSemantic
    // ---------------------------------------------------------------

    private fun subscribeNotificationEvents(context: Context) {
        scope.launch {
            com.openminis.app.offload.NotificationInbox.events.collect { entry ->
                runCatching { onNotificationEntry(context, entry) }
                    .onFailure { AppLogger.warning(TAG, "notification leaf scan failed: ${it.message}") }
            }
        }
    }

    private suspend fun onNotificationEntry(context: Context, entry: com.openminis.app.offload.NotificationInbox.Entry) {
        val tasks = ScheduledTaskManager(context).list()
            .filter { it.enabled && it.triggerKind == ScheduledTriggerKind.CONDITIONAL }
        for (task in tasks) {
            val spec = ConditionSpec.decode(task.conditionSpec) ?: continue
            for (leaf in spec.collectLeaves()) {
                when (leaf) {
                    is ConditionSpec.NotificationKeyword -> {
                        if (matchesApp(leaf.appPackage, entry.packageName) && containsKeyword(entry, leaf.keyword)) {
                            fireEventLeaf(context, task, leaf.leafId())
                        }
                    }
                    is ConditionSpec.NotificationSemantic -> {
                        if (matchesApp(leaf.appPackage, entry.packageName)) {
                            // [T-conditional-trigger Phase 3] The expensive,
                            // rate-limited path -- see ScheduledConditionJudge.
                            // Deliberately sequential (not launched in a new
                            // coroutine per leaf): NotificationInbox.events has
                            // a small buffer (8) and a model call is already
                            // rate-limited per leaf, so there is no latency
                            // benefit worth the added concurrency here.
                            val yes = ScheduledConditionJudge.judge(context, task, leaf, entry.title, entry.text)
                            if (yes) fireEventLeaf(context, task, leaf.leafId())
                        }
                    }
                    else -> Unit
                }
            }
        }
    }

    private fun matchesApp(leafPackage: String?, actualPackage: String): Boolean =
        leafPackage == null || leafPackage == actualPackage

    private fun containsKeyword(entry: com.openminis.app.offload.NotificationInbox.Entry, keyword: String): Boolean =
        entry.title.contains(keyword, ignoreCase = true) || entry.text.contains(keyword, ignoreCase = true)

    // ---------------------------------------------------------------
    // Phase 4: WifiSsidChanged
    // ---------------------------------------------------------------

    private fun registerWifiCallback(context: Context) {
        if (networkCallback != null) return
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = recomputeWifiState(context)
            override fun onLost(network: Network) = recomputeWifiState(context)
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = recomputeWifiState(context)
        }
        try {
            cm.registerDefaultNetworkCallback(callback)
            networkCallback = callback
            // Synchronous initial read -- do not wait for the first async
            // callback, which would leave leafState at its false default
            // during primeAllTasks() even if Wi-Fi is already connected.
            recomputeWifiState(context)
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "registerDefaultNetworkCallback failed: ${t.message}")
        }
    }

    /** Current Wi-Fi SSID (unquoted), or null when not connected via Wi-Fi at all. */
    private fun currentWifiSsid(context: Context): String? = try {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val network = cm?.activeNetwork
        val caps = network?.let { cm.getNetworkCapabilities(it) }
        if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            null
        } else {
            val fromCaps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                (caps.transportInfo as? WifiInfo)?.ssid
            } else {
                null
            }
            // [T-conditional-trigger] Fallback: on some OEM Android 12 builds
            // caps.transportInfo is null/redacted even with location granted;
            // WifiManager.connectionInfo still returns the SSID when
            // ACCESS_WIFI_STATE + location are granted (manifest declares both).
            @Suppress("DEPRECATION")
            val fromWm = (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
                ?.connectionInfo?.ssid
            normalizeSsid(fromCaps) ?: normalizeSsid(fromWm)
        }
    } catch (t: Throwable) {
        AppLogger.warning(TAG, "currentWifiSsid read failed: ${t.message}")
        null
    }

    private fun normalizeSsid(raw: String?): String? =
        raw?.trim('"')?.takeIf { it.isNotBlank() && it != "<unknown ssid>" }

    private fun recomputeWifiState(context: Context) {
        val ssid = currentWifiSsid(context)
        if (ssid == lastWifiSsid) return
        AppLogger.info(TAG, "wifi state changed: ssid=${ssid ?: "<none>"}")
        lastWifiSsid = ssid
        val manager = ScheduledTaskManager(context)
        val tasks = manager.list()
        for (leaf in conditionalLeaves<ConditionSpec.WifiSsidChanged>(tasks)) {
            val isTrue = ssid != null && (leaf.toSsid == null || leaf.toSsid == ssid)
            updateContinuousLeaf(context, leaf.leafId(), isTrue, tasks)
        }
    }

    // ---------------------------------------------------------------
    // Phase 5: GeoFence
    // ---------------------------------------------------------------

    /** Every GeoFence leaf across enabled CONDITIONAL tasks, deduped -- what [ScheduledGeoFenceService] syncs to AMap. */
    fun enabledGeoFenceLeaves(context: Context): List<ConditionSpec.GeoFence> =
        conditionalLeaves(ScheduledTaskManager(context).list())

    /** Start [ScheduledGeoFenceService] iff at least one enabled task needs it; stop it otherwise. */
    private fun syncGeoFenceService(context: Context) {
        val hasGeoFence = enabledGeoFenceLeaves(context).isNotEmpty()
        val intent = Intent(context, ScheduledGeoFenceService::class.java)
        if (hasGeoFence) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (t: Throwable) {
                AppLogger.warning(TAG, "starting ScheduledGeoFenceService failed: ${t.message}")
            }
        } else {
            runCatching { context.stopService(intent) }
        }
    }

    /**
     * Called by [ScheduledGeoFenceService] when AMap reports a transition.
     * [leafId] is the fired [ConditionSpec.GeoFence] leaf's own
     * [ConditionSpec.leafId] (the service uses the encoded leaf as AMap's
     * `customId`, so no separate id table is needed). [isTrue] is already
     * resolved against the leaf's own [ConditionSpec.GeoTransition] (ENTER
     * -> true while inside, EXIT -> true while outside) by the service.
     */
    fun onGeoFenceTransition(context: Context, leafId: String, isTrue: Boolean) {
        updateContinuousLeaf(context, leafId, isTrue, ScheduledTaskManager(context).list())
    }
}
