package com.openminis.app.proactive.patrol

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.openminis.app.MinisApp
import com.openminis.app.logging.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/**
 * 「主动巡检」闹钟落点：进程不在时由 AlarmManager 拉起，等子系统就绪后
 * 跑一轮巡检（采集 → 判断 → 值得才通知/投会话）。广播用 goAsync 延长，
 * 完成后重排下一次单闹钟。
 */
class PatrolAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != PatrolScheduler.ACTION_FIRE) return
        val appCtx = context.applicationContext
        AppLogger.info("ProactivePatrol", "alarm fired")
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                withTimeout(HANDOFF_TIMEOUT_MS) {
                    if (appCtx is MinisApp) {
                        var waited = 0L
                        while (!appCtx.subsystemsReady() && waited < SUBSYSTEM_WAIT_MS) {
                            delay(500L)
                            waited += 500L
                        }
                        if (!appCtx.subsystemsReady()) {
                            AppLogger.warning("ProactivePatrol", "alarm fired but subsystems not ready after ${waited}ms — skipping")
                            return@withTimeout
                        }
                    }
                    ProactivePatrolEngine.runDue(appCtx, source = "alarm")
                }
            } catch (t: Throwable) {
                AppLogger.warning("ProactivePatrol", "alarm run failed: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                runCatching { PatrolScheduler.replan(appCtx) }
                pending.finish()
            }
        }
    }

    companion object {
        private const val SUBSYSTEM_WAIT_MS = 20_000L
        private const val HANDOFF_TIMEOUT_MS = 55_000L
    }
}
