package com.openminis.app.proactive.patrol

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.FileObserver
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.openminis.app.logging.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 「主动巡检」调度：进程活着用进程内计时器；进程不在时靠 AlarmManager 单闹钟
 * （只登记下一次巡检时刻）把 App 拉起；patrol.json / 规则文件改动由
 * FileObserver 唤醒重排。默认每天 09:00、21:00 两次，不额外频繁唤醒。
 */
object PatrolScheduler {

    private const val TAG = "ProactivePatrol"
    const val ACTION_FIRE = "com.openminis.app.proactive.patrol.action.FIRE"
    private const val REQUEST_CODE = 0x5041_5452
    private const val ALARM_EARLY_DELAY_MS = 2_000L
    private const val MAX_SLEEP_STEP_MS = 30 * 60_000L
    private const val SPIN_GUARD_MS = 60_000L

    private val installed = AtomicBoolean(false)
    private val wakeSignal = Channel<Unit>(Channel.CONFLATED)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var fileObserver: FileObserver? = null

    /**
     * 下一次触发时刻：若最近的计划时刻已过且上次运行早于它（进程死过/错过），
     * 尽快补跑（now+2s）；否则取下一个计划时刻。
     */
    fun nextTriggerMs(times: List<String>, lastRunAtMs: Long, now: Long, zone: ZoneId = ZoneId.systemDefault()): Long {
        val next = PatrolSchedule.nextDueMs(times, now, zone)
        val recent = mostRecentSlotMs(times, now, zone) ?: return next
        return if (lastRunAtMs < recent) maxOf(now + ALARM_EARLY_DELAY_MS, recent) else next
    }

    private fun mostRecentSlotMs(times: List<String>, now: Long, zone: ZoneId): Long? {
        val parsed = times.mapNotNull { PatrolSchedule.parseTimeOfDay(it) }.sorted()
        if (parsed.isEmpty()) return null
        val zoned = Instant.ofEpochMilli(now).atZone(zone)
        val today = zoned.toLocalDate()
        val slots = parsed.map { today.atTime(it).atZone(zone).toInstant().toEpochMilli() }
        return slots.filter { it <= now }.maxOrNull()
            ?: today.minusDays(1).atTime(parsed.last()).atZone(zone).toInstant().toEpochMilli()
    }

    fun install(context: Context) {
        val app = context.applicationContext
        if (!installed.compareAndSet(false, true)) {
            reschedule(app)
            return
        }
        runCatching {
            ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) {
                    scope.launch {
                        runCatching { maybeRunDue(app, "foreground") }
                            .onFailure { AppLogger.warning(TAG, "foreground patrol failed: ${it.message}") }
                        wakeSignal.trySend(Unit)
                    }
                }
            })
        }.onFailure { AppLogger.warning(TAG, "lifecycle observer install failed: ${it.message}") }
        startWatchingConfig(app)
        scope.launch { loop(app) }
        AppLogger.info(TAG, "installed; config=${PatrolConfigStore.file(app).absolutePath}")
    }

    private suspend fun maybeRunDue(app: Context, source: String) {
        val now = System.currentTimeMillis()
        val config = PatrolConfigStore.load(app)
        if (!config.enabled) return
        val rt = PatrolRuntimeStore.current(app)
        val recent = mostRecentSlotMs(config.times, now, ZoneId.systemDefault()) ?: return
        if (rt.lastRunAtMs < recent) {
            ProactivePatrolEngine.runDue(app, now, source = source)
        }
    }

    /** 重新计算并登记单闹钟；返回下次触发毫秒（停用时为 null）。 */
    fun replan(context: Context, now: Long = System.currentTimeMillis()): Long? {
        val app = context.applicationContext
        val config = PatrolConfigStore.load(app)
        val alarmManager = app.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        val pi = buildPendingIntent(app)
        if (!config.enabled) {
            if (alarmManager != null) {
                alarmManager.cancel(pi)
                pi.cancel()
            }
            PatrolRuntimeStore.updateSchedule(app, enabled = false, nextDueAtMs = 0L)
            return null
        }
        val rt = PatrolRuntimeStore.current(app)
        val triggerAt = nextTriggerMs(config.times, rt.lastRunAtMs, now)
        if (alarmManager != null) {
            try {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                AppLogger.debug(TAG, "alarmed next=$triggerAt (in ${triggerAt - now}ms)")
            } catch (e: SecurityException) {
                try {
                    alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                    AppLogger.debug(TAG, "alarmed (inexact) next=$triggerAt")
                } catch (t: Throwable) {
                    AppLogger.warning(TAG, "alarm failed: ${t.message}")
                }
            }
        }
        PatrolRuntimeStore.updateSchedule(app, enabled = true, nextDueAtMs = triggerAt)
        return triggerAt
    }

    fun reschedule(context: Context) {
        val app = context.applicationContext
        runCatching { replan(app) }.onFailure { AppLogger.warning(TAG, "reschedule failed: ${it.message}") }
        wakeSignal.trySend(Unit)
    }

    private suspend fun loop(app: Context) {
        while (true) {
            val next = runCatching { replan(app) }.getOrNull()
            if (next == null) {
                wakeSignal.receive()
                continue
            }
            val now = System.currentTimeMillis()
            val wait = next - now
            if (wait <= 0) {
                val config = PatrolConfigStore.load(app)
                if (config.enabled) {
                    val r = ProactivePatrolEngine.runDue(app, System.currentTimeMillis(), source = "timer")
                    if (r.busy) withTimeoutOrNull(SPIN_GUARD_MS) { wakeSignal.receive() }
                } else {
                    withTimeoutOrNull(SPIN_GUARD_MS) { wakeSignal.receive() }
                }
                continue
            }
            withTimeoutOrNull(minOf(wait, MAX_SLEEP_STEP_MS)) { wakeSignal.receive() }
        }
    }

    private fun buildPendingIntent(app: Context): PendingIntent {
        val intent = Intent(app, PatrolAlarmReceiver::class.java).setAction(ACTION_FIRE)
        return PendingIntent.getBroadcast(
            app, REQUEST_CODE, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun startWatchingConfig(app: Context) {
        val dir = PatrolConfigStore.file(app).parentFile
        val target = if (dir != null && dir.isDirectory) dir else dir?.parentFile
        if (target == null || !target.isDirectory) return
        val watchDir = dir?.isDirectory == true
        val observer = object : FileObserver(
            target.absolutePath,
            FileObserver.CLOSE_WRITE or FileObserver.MOVED_TO or FileObserver.CREATE or
                FileObserver.DELETE or FileObserver.MOVED_FROM or FileObserver.ATTRIB,
        ) {
            override fun onEvent(event: Int, path: String?) {
                val relevant = path == null ||
                    path.startsWith("patrol.json") ||
                    path.startsWith("prompt.md") ||
                    (!watchDir && path == "proactive")
                if (!relevant) return
                if (!watchDir && path == "proactive" && dir?.isDirectory == true) {
                    runCatching { stopWatching() }
                    startWatchingConfig(app)
                }
                wakeSignal.trySend(Unit)
            }
        }
        try {
            observer.startWatching()
            fileObserver = observer
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "FileObserver failed: ${t.message}")
        }
    }

    private fun stopWatching() {
        runCatching { fileObserver?.stopWatching() }
        fileObserver = null
    }
}
