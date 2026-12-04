package com.openminis.app.pocketagent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [P1-1/P1-2 pocket_capability] Governance and execution codes must reach the
 * user as the exact wording from design §5.10. A code that falls through to a
 * generic message is a review finding, so the five contract-critical codes are
 * pinned verbatim; the fallback is pinned only on the parts that must always
 * be present (the 12306 framing and the code itself).
 */
class PocketCapabilityErrorsTest {

    @Test
    fun `NO_GRANT explains the missing authorization`() {
        assertEquals(
            "没有查询车票的授权，已拒绝执行。",
            PocketCapabilityErrors.human("NO_GRANT"),
        )
    }

    @Test
    fun `E_CAPABILITY_UNREGISTERED explains the unregistered surface`() {
        assertEquals(
            "这个能力还没有登记到执行面，已拒绝执行。",
            PocketCapabilityErrors.human("E_CAPABILITY_UNREGISTERED"),
        )
    }

    @Test
    fun `E_CAPABILITY_CONTEXT explains the contract mismatch`() {
        assertEquals(
            "契约与执行面登记不一致（契约可能被改过），已拒绝执行。",
            PocketCapabilityErrors.human("E_CAPABILITY_CONTEXT"),
        )
    }

    @Test
    fun `E_AUDIT_WRITE_FAILED says execution stopped`() {
        assertEquals(
            "审计写入失败，已停止执行。",
            PocketCapabilityErrors.human("E_AUDIT_WRITE_FAILED"),
        )
    }

    @Test
    fun `E_DEVICE_BUSY asks the user to wait`() {
        assertEquals(
            "正在查询上一趟车票，请稍候。",
            PocketCapabilityErrors.human("E_DEVICE_BUSY"),
        )
    }

    @Test
    fun `browser failures and proxy gate have human wording`() {
        assertEquals("12306 这次没查成：超时。", PocketCapabilityErrors.human("E_TIMEOUT"))
        assertEquals("12306 这次没查成：要求人工验证。", PocketCapabilityErrors.human("E_BLOCKED"))
        assertEquals(
            "当前浏览器代理已开启，请先关闭代理后重试。",
            PocketCapabilityErrors.human("E_PROXY_ACTIVE"),
        )
    }

    @Test
    fun `unknown code falls back to a 12306 failure that keeps the code`() {
        val text = PocketCapabilityErrors.human("E_SOMETHING_NEW")

        assertTrue(text.contains("12306 这次没查成"))
        assertTrue(text.contains("E_SOMETHING_NEW"))
        assertFalse(text.isBlank())
    }

    @Test
    fun `null or blank code still returns a usable sentence`() {
        assertTrue(PocketCapabilityErrors.human(null).contains("12306 这次没查成"))
        assertTrue(PocketCapabilityErrors.human("  ").contains("12306 这次没查成"))
    }
}
