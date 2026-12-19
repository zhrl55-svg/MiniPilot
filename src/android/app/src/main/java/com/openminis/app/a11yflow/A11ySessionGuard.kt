package com.openminis.app.a11yflow

import pocketagent.engines.a11y.A11yFailureReason

/**
 * [JR-05] 会话守卫：在流程/原语的每个安全检查点调用。
 *
 * 显式取消直接终止；触摸代数变化时先询问用户是否停止，选择继续则吸收
 * 当前触摸代数后继续；TTL 超时仍返回 SESSION_TIMEOUT。
 */
internal class A11ySessionGuard(
    private val touchEpoch: () -> Long,
    private val cancelRequested: () -> Boolean,
    private val clock: () -> Long,
    private val deadlineMs: Long,
    private val askUser: (Long) -> Boolean,
    private val promptTimeoutMs: Long = A11Y_INTERRUPT_TIMEOUT_MS,
) {
    private var baselineTouchEpoch: Long = touchEpoch()

    @Synchronized
    fun evaluate(): A11yFailureReason? {
        val epoch = touchEpoch()
        if (epoch != baselineTouchEpoch) {
            if (cancelRequested()) return A11yFailureReason.USER_INTERRUPTED
            val stop = askUser(promptTimeoutMs)
            if (stop) return A11yFailureReason.USER_INTERRUPTED
            // 弹窗期间用户可能继续触摸或按按钮；继续后吸收最新代数，不再重复提示。
            baselineTouchEpoch = touchEpoch()
        }
        return when {
            cancelRequested() -> A11yFailureReason.USER_INTERRUPTED
            clock() >= deadlineMs -> A11yFailureReason.SESSION_TIMEOUT
            else -> null
        }
    }
}
