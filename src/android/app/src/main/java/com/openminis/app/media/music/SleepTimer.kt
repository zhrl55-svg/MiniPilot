package com.openminis.app.media.music

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 可重设、可取消的睡眠定时器。
 *
 * 放在 [CoroutineScope]（播放器的 Main.immediate scope）上，到期触发 [onExpire]；
 * 重新 [start] 重置计时，[cancel] 取消且幂等。自动连播不会重置它，只有显式调用
 * `MusicPlayerController` 的用户操作入口或到期/取消才会改变它。
 */
class SleepTimer(private val scope: CoroutineScope) {

    private var job: Job? = null

    val isActive: Boolean
        get() = job?.isActive == true

    fun start(durationMs: Long, onExpire: () -> Unit) {
        job?.cancel()
        job = scope.launch {
            delay(durationMs)
            onExpire()
        }
    }

    fun cancel() {
        job?.cancel()
        job = null
    }
}
