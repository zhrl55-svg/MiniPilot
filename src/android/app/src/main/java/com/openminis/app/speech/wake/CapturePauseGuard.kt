package com.openminis.app.speech.wake

/**
 * [T-hold-to-talk-mic-conflict] 麦克风所有权交接的代际守卫。
 *
 * 唤醒引擎的启动是异步的（模型加载 + AudioRecord 创建在 IO 线程）。当
 * 应用内语音输入（按住说话 / 语音确认）抢麦时，如果引擎正在启动，
 * 旧的 stopEngine() 看到 engine==null 就什么也没做，随后异步启动完成时
 * 又把第二路 AudioRecord 发布出来 —— 两路采集并存，KWS 在按住说话期间
 * 继续命中，电平塌一个数量级。
 *
 * 规则：暂停递增 generation；启动开始时快照；发布前必须确认 generation
 * 没变。代际变化意味着麦克风已经被别人接管，新建的引擎只能销毁。
 */
internal class CapturePauseGuard {
    @Volatile
    private var generation = 0

    @Volatile
    private var paused = false

    fun pause() {
        generation++
        paused = true
    }

    fun resume() {
        paused = false
    }

    fun snapshot(): Int = generation

    fun isPaused(): Boolean = paused

    /** 暂停发生在这个启动之后 —— 新建的引擎必须销毁。 */
    fun isStale(token: Int): Boolean = token != generation || paused
}
