package com.openminis.app.proactive.watch

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.openminis.app.MinisApp
import com.openminis.app.logging.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/**
 * 「关注检查」闹钟的落点：进程不在时由 AlarmManager 把 App 拉起，跑一遍到期条目。
 * 广播本身很快 finish（goAsync + 超时上限），后续下次闹钟由引擎运行完后重排。
 */
class ProactiveWatchAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ProactiveWatchScheduler.ACTION_FIRE) return
        val app = context.applicationContext
        AppLogger.info("ProactiveWatch", "alarm fired")
        val pending = goAsync()
        val appCtx = app
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                withTimeout(HANDOFF_TIMEOUT_MS) {
                    if (appCtx is MinisApp && !appCtx.subsystemsReady()) {
                        AppLogger.warning("ProactiveWatch", "alarm fired but subsystems not ready — skipping")
                        return@withTimeout
                    }
                    ProactiveWatchEngine.runDue(appCtx, source = "alarm")
                }
            } catch (t: Throwable) {
                AppLogger.warning("ProactiveWatch", "alarm run failed: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                runCatching { ProactiveWatchScheduler.replan(appCtx) }
                pending.finish()
            }
        }
    }

    companion object {
        private const val HANDOFF_TIMEOUT_MS = 9_000L
    }
}
