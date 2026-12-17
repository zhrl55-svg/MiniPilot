package com.openminis.app.a11yflow

import java.util.concurrent.atomic.AtomicBoolean

/**
 * 设备屏幕的互斥锁抽象：屏幕只有一块，所有能驱动无障碍屏幕的入口
 * （聊天工具路径、shell CLI 单例 handler、调试 RPC handler）必须共用同一把锁。
 */
interface ScreenLock {
    fun tryAcquire(): Boolean
    fun release()
}

/**
 * 进程级单实例屏幕锁（非重入、fail-fast）。
 *
 * [tryAcquire] 第一次返回 true；持有期间再次调用返回 false，不会阻塞等待。
 * 使用 [AtomicBoolean] 的 CAS，保证跨线程/跨协程只有一方能拿到锁。
 * 调用方必须在 finally 中 [release]。
 */
object DeviceExecutionLock : ScreenLock {
    private val held = AtomicBoolean(false)

    override fun tryAcquire(): Boolean = held.compareAndSet(false, true)

    override fun release() {
        held.set(false)
    }

    /** 仅测试/诊断用。 */
    fun isHeld(): Boolean = held.get()
}

/**
 * 空锁：给已经持有 [DeviceExecutionLock] 的外层调用者使用，
 * 避免其内部再创建 handler 时自锁。
 */
object NoOpScreenLock : ScreenLock {
    override fun tryAcquire(): Boolean = true

    override fun release() = Unit
}
