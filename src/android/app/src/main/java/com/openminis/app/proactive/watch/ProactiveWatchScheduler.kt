package com.openminis.app.proactive.watch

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
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 「关注检查」的调度：进程活着时用进程内计时器按最早到期时间唤醒自己；
 * 进程不在时靠 AlarmManager 闹钟（每次只对「最早到期的那一条」设一个闹钟，
 * hourly 只是上限，不额外频繁唤醒）。watchlist.json 变动由 FileObserver
 * 通知进程内计时器立刻重排——新加的条目（无 last_checked）视为立即到期。
 *
 * 与 minis-scheduled（ScheduledTaskManager）完全独立：这里没有引用它。
 */
object ProactiveWatchScheduler {

    private const val TAG = "ProactiveWatch"
    const val ACTION_FIRE = "com.openminis.app.proactive.watch.action.FIRE"
    private const val REQUEST_CODE = 0x5057_4C57
    /** 到期条目设闹钟时至少留一点余量，避免递归立刻再触发。 */
    private const val ALARM_EARLY_DELAY_MS = 2_000L
    private const val MAX_SLEEP_STEP_MS = 30 * 60_000L
    private const val SPIN_GUARD_MS = 60_000L

    private val installed = AtomicBoolean(false)
    private val wakeSignal = Channel<Unit>(Channel.CONFLATED)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var fileObserver: FileObserver? = null

    /** 从 MinisApp.onCreate 调用，幂等。 */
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
                        runCatching { ProactiveWatchEngine.runDue(app, source = "foreground") }
                            .onFailure { AppLogger.warning(TAG, "foreground check failed: ${it.message}") }
                        wakeSignal.trySend(Unit)
                    }
                }
            })
        }.onFailure { AppLogger.warning(TAG, "lifecycle observer install failed: ${it.message}") }
        startWatchingWatchlist(app)
        scope.launch { loop(app) }
        AppLogger.info(TAG, "installed; watchlist=${WatchlistStore.file(app).absolutePath}")
    }

    /**
     * 重新计算最早到期时间并登记闹钟；返回下次到期毫秒（没有可检查条目为 null）。
     * 供引擎每次运行后、开机/更新后、清单变动后调用。
     */
    fun replan(context: Context, now: Long = System.currentTimeMillis()): Long? {
        val app = context.applicationContext
        val snapshot = WatchlistStore.load(app)
        val active = snapshot.items.count { it.isActive }
        val next = WatchSchedule.nextDueMs(snapshot.items, now)
        val alarmManager = app.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        if (alarmManager != null) {
            val pi = buildPendingIntent(app)
            if (next != null) {
                val triggerAt = maxOf(next, now + ALARM_EARLY_DELAY_MS)
                // Re-arm with the SAME PendingIntent (no cancel/cancel() first):
                // set* replaces the existing alarm for this PendingIntent.
                // Cancelling the PendingIntent record first made AlarmManager
                // keep the old alarm orphaned (its token no longer matched the
                // next getBroadcast record), piling up one alarm per replan
                // (observed in dumpsys alarm on 2026-12-31).
                try {
                    alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                    AppLogger.debug(TAG, "alarmed next=$triggerAt (in ${triggerAt - now}ms)")
                } catch (e: SecurityException) {
                    try {
                        alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                        AppLogger.debug(TAG, "alarmed (inexact) next=$triggerAt (in ${triggerAt - now}ms)")
                    } catch (t: Throwable) {
                        AppLogger.warning(TAG, "alarm failed: ${t.message}")
                    }
                }
            } else {
                alarmManager.cancel(pi)
                pi.cancel()
            }
        }
        WatchRuntimeStore.updateSchedule(app, active, next ?: 0L)
        return next
    }

    /** 开机 / 应用更新后重新登记（AlarmManager 会丢掉全部闹钟）。 */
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
                val r = ProactiveWatchEngine.runDue(app, System.currentTimeMillis(), source = "timer")
                val after = runCatching { WatchSchedule.nextDueMs(WatchlistStore.load(app).items, System.currentTimeMillis()) }.getOrNull()
                if (r.busy || (after != null && after <= System.currentTimeMillis())) {
                    withTimeoutOrNull(SPIN_GUARD_MS) { wakeSignal.receive() }
                }
                continue
            }
            withTimeoutOrNull(minOf(wait, MAX_SLEEP_STEP_MS)) { wakeSignal.receive() }
        }
    }

    private fun buildPendingIntent(app: Context): PendingIntent {
        val intent = Intent(app, ProactiveWatchAlarmReceiver::class.java).setAction(ACTION_FIRE)
        return PendingIntent.getBroadcast(
            app, REQUEST_CODE, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun startWatchingWatchlist(app: Context) {
        val dir = WatchlistStore.dir(app)
        val target = if (dir.isDirectory) dir else dir.parentFile
        if (target == null || !target.isDirectory) return
        val watchDir = dir.isDirectory
        val observer = object : FileObserver(
            target.absolutePath,
            FileObserver.CLOSE_WRITE or FileObserver.MOVED_TO or FileObserver.CREATE or
                FileObserver.DELETE or FileObserver.MOVED_FROM or FileObserver.ATTRIB,
        ) {
            override fun onEvent(event: Int, path: String?) {
                val relevant = path == null ||
                    path.startsWith("watchlist.json") ||
                    (!watchDir && path == "proactive")
                if (!relevant) return
                if (!watchDir && path == "proactive" && dir.isDirectory) {
                    stopObserver()
                    startWatchingWatchlist(app)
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

    private fun stopObserver() {
        runCatching { fileObserver?.stopWatching() }
        fileObserver = null
    }
}
