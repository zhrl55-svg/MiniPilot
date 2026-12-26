package com.openminis.app.assistant.execution

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

data class MusicAttempt(
    val kind: String,
    val query: String,
    val foundPlaylist: Boolean,
    val startedTrack: Boolean,
)

data class GoodNightHooks(
    val setVolume: suspend (Int) -> Boolean,
    val playMusic: suspend (kind: String, query: String) -> MusicAttempt,
    val scheduleStop: (Long) -> Unit,
    val enableDnd: suspend () -> Boolean,
    val onLog: (String) -> Unit = {},
)

/**
 * 晚安快路径的后续动作编排（纯 Kotlin，可单测）。
 *
 * 时序契约：晚安问候语先交给语音播报；只有 [onGreetingFinished]（播完/超时/手动停止）
 * 或兜底超时 [fallbackDelayMs] 到达后，才执行「音量 50% → 睡眠歌单 → 15 分钟停止定时 → 免打扰」。
 * 同一个 [token] 全局最多执行一次；新的 [onGreetingReady] 会使旧 token 失效。
 */
class GoodNightRoutine(
    private val scope: CoroutineScope,
    private val hooks: GoodNightHooks,
    private val fallbackDelayMs: Long = DEFAULT_FALLBACK_DELAY_MS,
) {
    companion object {
        /**
         * 兜底触发延时：必须大于播报器 1.2s 延迟 + 60s 播报超时上限（75s）。
         * 正常情况（包括 TTS 根本不朗读）都会由播报结束回调立即触发，这个兜底只防回调丢失。
         */
        const val DEFAULT_FALLBACK_DELAY_MS: Long = 75_000L
        const val GREETING = "晚安，辛苦了一天，祝你今晚好梦，睡个好觉。"
        const val VOLUME_PERCENT = 50
        const val SLEEP_DURATION_MS: Long = 15 * 60 * 1000L
        val CANDIDATE_MUSIC: List<Pair<String, String>> = listOf(
            "scene" to "助眠",
            "scene" to "睡眠",
            "genre" to "轻音乐",
        )
    }

    private val lock = Any()
    private var nextToken = 0L
    private var pendingToken = 0L
    private var fallbackJob: Job? = null
    private var activeRunJob: Job? = null

    fun onGreetingReady(): Long {
        val token: Long
        synchronized(lock) {
            nextToken += 1
            token = nextToken
            pendingToken = token
            fallbackJob?.cancel()
            activeRunJob?.cancel()
            fallbackJob = scope.launch {
                delay(fallbackDelayMs)
                trigger(token)
            }
        }
        return token
    }

    fun onGreetingFinished(token: Long) {
        trigger(token)
    }

    private fun trigger(token: Long) {
        val jobToCancel: Job?
        synchronized(lock) {
            if (token != pendingToken) return
            pendingToken = 0L
            jobToCancel = fallbackJob
            fallbackJob = null
        }
        // 先取消等待 job，再用全新的子协程跑执行体，避免在 fallbackJob 自身被 cancel 的上下文里挂起。
        jobToCancel?.cancel()
        val runJob = scope.launch { executeRoutineSafely() }
        synchronized(lock) { activeRunJob = runJob }
    }

    private suspend fun executeRoutineSafely() {
        runCatching { executeRoutine() }.onFailure { t ->
            if (t is CancellationException) throw t
            safeLog("routine-error: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private suspend fun executeRoutine() {
        val volumeOk = try {
            hooks.setVolume(VOLUME_PERCENT)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            false
        }
        safeLog("volume=$VOLUME_PERCENT ok=$volumeOk")

        for ((kind, query) in CANDIDATE_MUSIC) {
            val attempt = try {
                hooks.playMusic(kind, query)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                null
            } ?: continue
            safeLog("music $kind/$query playlist=${attempt.foundPlaylist} started=${attempt.startedTrack}")
            // 一旦已经放出声音（即便内部回退热歌榜），不再继续切下一候选打断重放；
            // 只有完全没放出声音才继续尝试下一个候选关键词。
            if (attempt.startedTrack || attempt.foundPlaylist) break
        }
        hooks.scheduleStop(SLEEP_DURATION_MS)
        safeLog("sleep-timer scheduled ms=$SLEEP_DURATION_MS")

        val dndOk = try {
            hooks.enableDnd()
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            false
        }
        safeLog("dnd on ok=$dndOk")
    }

    private fun safeLog(msg: String) {
        runCatching { hooks.onLog(msg) }
    }
}
