package com.openminis.app.assistant.execution

import android.app.NotificationManager
import android.content.Context
import com.openminis.app.llm.mnn.AssistantFastPath
import com.openminis.app.logging.AppLogger
import com.openminis.app.media.music.MusicPlayerController
import com.openminis.app.offload.ShizukuManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext

/**
 * 晚安快路径的应用级协调器：把问候语音播报与后续设备动作解耦。
 *
 * - [arm] 由 `LocalCapabilityExecutor.goodNight` 在返回问候正文时调用，登记一个 token。
 * - `ChatViewModel` 在播报器读完问候语（或超时/手动停播）后调 [onGreetingFinished]；
 *   若播报链路完全没回调，[GoodNightRoutine] 自带的兜底定时器也会触发。
 * - 后续动作运行在独立 SupervisorJob 上，切后台或离开会话都不会被中断。
 */
class GoodNightCoordinator private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    var lastArmedToken: Long = 0L
        private set

    private val hooks = GoodNightHooks(
        setVolume = { percent ->
            VolumeController.get(appContext).set(percent).success
        },
        playMusic = { kind, query ->
            val played = withContext(Dispatchers.Main) {
                MusicPlayerController.get(appContext).playRequest(kind, query, "", "")
            }
            MusicAttempt(
                kind = kind,
                query = query,
                foundPlaylist = played?.contextLabel?.startsWith("歌单") == true,
                startedTrack = played != null,
            )
        },
        scheduleStop = { ms ->
            MusicPlayerController.get(appContext).scheduleSleepTimer(ms)
        },
        enableDnd = {
            enableDndSilently()
        },
        onLog = { msg ->
            AppLogger.info(TAG, msg)
            runCatching { AssistantFastPath.trace(appContext, "good-night: $msg") }
        },
    )

    val routine: GoodNightRoutine = GoodNightRoutine(scope, hooks)

    fun arm(): Long {
        val token = routine.onGreetingReady()
        lastArmedToken = token
        AppLogger.info(TAG, "armed good-night token=$token")
        runCatching { AssistantFastPath.trace(appContext, "good-night: armed token=$token") }
        return token
    }

    fun onGreetingFinished(token: Long) {
        AppLogger.info(TAG, "greeting finished token=$token")
        runCatching { AssistantFastPath.trace(appContext, "good-night: greeting-finished token=$token") }
        routine.onGreetingFinished(token)
    }

    /**
     * 静默开启免打扰（priority 档，不拦截闹钟）：绝不打开系统设置页、绝不抛异常。
     *
     * 只走能真正驱动系统 NotificationManager 策略的路径：
     * 1. App 持有通知策略访问权限时直接 `setInterruptionFilter(PRIORITY)` 并用
     *    `currentInterruptionFilter` 校验真实状态（无需 Shizuku）。
     * 2. Shizuku `cmd notification set_dnd on` 后用 `currentInterruptionFilter`（或系统
     *    shell 读取的 `zen_mode` 非 0）确认策略已变。绝不把 `settings put zen_mode` 单独当成成功。
     */
    private suspend fun enableDndSilently(): Boolean {
        return try {
            if (isDndFilterActive()) {
                log("dnd already on")
                return true
            }

            val nm = appContext.getSystemService(NotificationManager::class.java)
            if (nm != null && nm.isNotificationPolicyAccessGranted) {
                runCatching {
                    nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
                }
                if (waitForDndOn()) {
                    log("dnd enabled via NotificationManager.setInterruptionFilter")
                    return true
                }
            }

            if (ShizukuManager.isReady()) {
                val r = ShizukuManager.runProcess(arrayOf("cmd", "notification", "set_dnd", "on"))
                log("dnd shizuku set_dnd exit=${r.exitCode}")
                if (r.exitCode == 0 && waitForDndOn()) {
                    log("dnd verified after set_dnd on")
                    return true
                }
            }
            false
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "enableDndSilently failed: ${t.message}")
            false
        }
    }

    /** 系统真实勿扰状态：优先 NotificationManager.currentInterruptionFilter，辅以 shell zen_mode。 */
    private fun isDndFilterActive(): Boolean {
        val nm = appContext.getSystemService(NotificationManager::class.java)
        if (nm != null) {
            val filter = runCatching { nm.currentInterruptionFilter }.getOrNull()
            if (filter != null && filter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN) {
                if (filter != NotificationManager.INTERRUPTION_FILTER_ALL) return true
            }
        }
        return false
    }

    private suspend fun waitForDndOn(): Boolean {
        repeat(READBACK_ATTEMPTS) { attempt ->
            if (isDndFilterActive()) return true
            if (attempt < READBACK_ATTEMPTS - 1) {
                kotlinx.coroutines.delay(READBACK_INTERVAL_MS)
            }
        }
        return false
    }

    private fun log(msg: String) {
        AppLogger.info(TAG, msg)
        runCatching { AssistantFastPath.trace(appContext, "good-night: $msg") }
    }

    companion object {
        private const val TAG = "GoodNight"
        private const val READBACK_ATTEMPTS = 4
        private const val READBACK_INTERVAL_MS = 150L

        @Volatile
        private var instance: GoodNightCoordinator? = null

        fun get(context: Context): GoodNightCoordinator =
            instance ?: synchronized(this) {
                instance ?: GoodNightCoordinator(context).also { instance = it }
            }
    }
}
