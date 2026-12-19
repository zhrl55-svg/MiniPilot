package com.openminis.app.a11yflow

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceExecutionLockTest {

    @Test
    fun `only_holder_token_can_release`() {
        DeviceExecutionLock.release()
        val a = DeviceExecutionLock.tryAcquireOwned("A")
        assertNotNull("空闲时应能获取", a)
        a!!
        try {
            val wrong = a.copy(owner = "B")
            assertFalse("错误 token 不能释放", DeviceExecutionLock.release(wrong))
            assertTrue("错误 token 释放后锁仍被持有", DeviceExecutionLock.isHeld())
            DeviceExecutionLock.release()
            assertTrue("旧 release() 后锁仍被持有", DeviceExecutionLock.isHeld())
        } finally {
            assertTrue("持有者 A 的 token 可以释放", DeviceExecutionLock.release(a))
        }
        assertFalse("释放后锁空闲", DeviceExecutionLock.isHeld())
    }

    @Test
    fun `cancel_flag_resets_on_next_acquire`() {
        DeviceExecutionLock.release()
        val first = DeviceExecutionLock.tryAcquireOwned("A")
        assertNotNull(first)
        first!!
        DeviceExecutionLock.requestCancel()
        assertTrue(DeviceExecutionLock.isCancelRequested())
        assertTrue(DeviceExecutionLock.release(first))

        val second = DeviceExecutionLock.tryAcquireOwned("A")
        assertNotNull(second)
        try {
            assertFalse("下一次成功获取应重置取消标志", DeviceExecutionLock.isCancelRequested())
        } finally {
            assertTrue(DeviceExecutionLock.release(second!!))
        }
    }

    @Test
    fun `second_acquire_fails_while_held`() {
        DeviceExecutionLock.release()
        val a = DeviceExecutionLock.tryAcquireOwned("A")
        assertNotNull(a)
        try {
            assertNull("持有期间第二个 owner 获取失败", DeviceExecutionLock.tryAcquireOwned("B"))
            assertFalse("持有期间 legacy tryAcquire 也失败", DeviceExecutionLock.tryAcquire())
        } finally {
            assertTrue(DeviceExecutionLock.release(a!!))
        }
    }
}
