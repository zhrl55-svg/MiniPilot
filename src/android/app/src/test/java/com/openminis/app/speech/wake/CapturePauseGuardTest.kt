package com.openminis.app.speech.wake

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-hold-to-talk-mic-conflict] 按住说话期间唤醒引擎抢麦的回归测试。
 *
 * 真机证据：audio_flinger 显示 pid 20736 同时有 3 路 active AudioRecord；
 * 10:02:44 按住说话 → 10:02:48 KWS 命中「小派」4 次 → 电平塌到 5~11。
 * 根因是唤醒引擎异步启动未受暂停保护：pause 时 engine==null，
 * 启动完成后又发布第二路录音。
 */
class CapturePauseGuardTest {

    @Test
    fun `pause between start snapshot and publish invalidates the engine`() {
        val guard = CapturePauseGuard()
        val token = guard.snapshot()
        guard.pause()
        assertTrue(guard.isStale(token))
    }

    @Test
    fun `no pause keeps the engine valid`() {
        val guard = CapturePauseGuard()
        val token = guard.snapshot()
        assertFalse(guard.isStale(token))
    }

    @Test
    fun `resume does not resurrect a stale start`() {
        val guard = CapturePauseGuard()
        val token = guard.snapshot()
        guard.pause()
        guard.resume()
        // 代际已经变了：旧的启动即便在 resume 之后完成也必须销毁
        assertTrue(guard.isStale(token))
    }

    @Test
    fun `a start after resume gets a fresh valid token`() {
        val guard = CapturePauseGuard()
        guard.pause()
        guard.resume()
        val newToken = guard.snapshot()
        assertFalse(guard.isStale(newToken))
    }

    @Test
    fun `second pause invalidates a start begun during first pause`() {
        val guard = CapturePauseGuard()
        guard.pause()
        val token = guard.snapshot()
        guard.resume()
        guard.pause()
        assertTrue(guard.isStale(token))
    }
}
