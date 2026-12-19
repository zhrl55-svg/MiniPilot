package com.openminis.app.a11yflow

import android.os.Handler
import android.os.Looper
import com.openminis.app.logging.AppLogger
import com.openminis.app.service.BackgroundApprovalOverlay
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * [JR-05] 触摸打断确认弹窗：在流程/原语的安全检查点阻塞当前线程，
 * 复用 BackgroundApprovalOverlay 的叠加卡片询问“是否停止当前任务？”。
 *
 * 返回 true 表示停止，false 表示继续。无法显示弹窗、超时或线程被中断
 * 一律按停止处理，保持 fail-closed。
 */
internal const val A11Y_INTERRUPT_TIMEOUT_MS = 30_000L

internal object A11yInterruptPrompt {
    const val TIMEOUT_MS = A11Y_INTERRUPT_TIMEOUT_MS

    private const val TAG = "A11yInterrupt"
    private val main by lazy { Handler(Looper.getMainLooper()) }

    @Volatile
    private var activeId: String? = null

    fun ask(timeoutMs: Long = TIMEOUT_MS): Boolean {
        if (BackgroundApprovalOverlay.sink == null) return true
        val id = "a11y-${System.nanoTime()}"
        activeId = id
        val settled = CountDownLatch(1)
        val stop = AtomicBoolean(true)
        main.post {
            if (BackgroundApprovalOverlay.sink == null) {
                settled.countDown()
                return@post
            }
            BackgroundApprovalOverlay.onInterruptPrompt(
                id = id,
                title = "检测到触摸",
                body = "是否停止当前任务？",
                onStop = {
                    stop.set(true)
                    settled.countDown()
                },
                onContinue = {
                    stop.set(false)
                    settled.countDown()
                },
            )
        }
        val answered = try {
            settled.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            false
        }
        if (!answered) stop.set(true)
        clear(id)
        AppLogger.info(TAG, "interrupt prompt answered=$answered stop=${stop.get()}")
        return stop.get()
    }

    /** 流程结束时兜底移除尚未清理的弹窗。 */
    fun hideIfShowing() {
        activeId?.let { clear(it) }
    }

    private fun clear(id: String) {
        val cleared = CountDownLatch(1)
        main.post {
            if (activeId == id) activeId = null
            BackgroundApprovalOverlay.onInterruptPromptCleared(id)
            cleared.countDown()
        }
        try {
            cleared.await(500, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            // 流程线程已被中断；主线程清理仍会继续执行。
        }
    }
}
