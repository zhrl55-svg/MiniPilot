package com.openminis.app.a11yflow

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * 设备屏幕的互斥锁抽象：屏幕只有一块，所有能驱动无障碍屏幕的入口
 * （聊天工具路径、shell CLI 单例 handler、调试 RPC handler）必须共用同一把锁。
 */
interface ScreenLock {
    fun tryAcquire(): Boolean
    fun release()

    /**
     * 以持有者身份获取锁，成功返回一次性令牌；失败返回 null。
     * 调用方必须把令牌原样交给 [release] 释放，其他 token 释放无效。
     */
    fun tryAcquireOwned(owner: String): DeviceExecutionLock.Token?

    /** 仅当 [token] 仍是当前持有者的同一令牌时才释放并返回 true。 */
    fun release(token: DeviceExecutionLock.Token): Boolean
}

/**
 * 进程级单实例屏幕锁（非重入、fail-fast）。
 *
 * [tryAcquire] / [tryAcquireOwned] 第一次成功；持有期间再次调用返回失败，不会阻塞等待。
 * 使用 [AtomicReference] 的 CAS，保证跨线程/跨协程只有一方能拿到锁。
 * 持有者令牌按引用同一性（`===`）校验，防止上一代/他人令牌误释放当前持有者。
 * 调用方必须在 finally 中释放。
 */
object DeviceExecutionLock : ScreenLock {
    /** 一次成功获取的持有者令牌。 */
    data class Token(val id: Long, val owner: String)

    private val holder = AtomicReference<Token?>(null)
    private val seq = AtomicLong(0)

    /** 会话级取消标志；成功获取锁时重置。后续流程在步骤间轮询。 */
    @Volatile
    private var cancelled = false

    /** legacy tryAcquire() 的令牌，供兼容的 release() 使用。 */
    @Volatile
    private var legacyToken: Token? = null

    override fun tryAcquireOwned(owner: String): Token? {
        val token = Token(seq.incrementAndGet(), owner)
        if (!holder.compareAndSet(null, token)) return null
        cancelled = false
        return token
    }

    override fun tryAcquire(): Boolean {
        val token = tryAcquireOwned("legacy") ?: return false
        legacyToken = token
        return true
    }

    override fun release(token: Token): Boolean {
        while (true) {
            val current = holder.get() ?: return false
            if (current !== token) return false
            if (holder.compareAndSet(current, null)) {
                if (legacyToken === token) legacyToken = null
                return true
            }
        }
    }

    override fun release() {
        val token = legacyToken ?: return
        legacyToken = null
        release(token)
    }

    /** 请求取消当前/下一次设备执行；标志在下次成功获取锁时重置。 */
    fun requestCancel() {
        cancelled = true
    }

    /** 是否已请求取消设备执行（供执行流程在步骤间轮询）。 */
    fun isCancelRequested(): Boolean = cancelled

    /** 仅测试/诊断用。 */
    fun isHeld(): Boolean = holder.get() != null
}

/**
 * 空锁：给已经持有 [DeviceExecutionLock] 的外层调用者使用，
 * 避免其内部再创建 handler 时自锁。
 */
object NoOpScreenLock : ScreenLock {
    override fun tryAcquire(): Boolean = true

    override fun release() = Unit

    override fun tryAcquireOwned(owner: String): DeviceExecutionLock.Token =
        DeviceExecutionLock.Token(0L, owner)

    override fun release(token: DeviceExecutionLock.Token): Boolean = true
}
