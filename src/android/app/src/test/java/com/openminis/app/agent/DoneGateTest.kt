package com.openminis.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [m-20270102-003] P0-1 R4：云端主链路 done 门。
 */
class DoneGateTest {

    @Test
    fun `bare done acknowledgements are recognised`() {
        listOf("done", "Done!", "完成", "已完成。", "好了", "任务完成", "OK", "finished", "搞定了！").forEach {
            assertTrue("expected bare done: $it", DoneGate.isBareDone(it))
        }
    }

    @Test
    fun `substantive replies are not bare done`() {
        listOf(
            "已完成，文件写到了 /tmp/a.txt",
            "失败了，权限不够，我换了个方式重试",
            "done — I wrote 3 files",
            "",
            "   ",
        ).forEach {
            assertFalse("must not be bare done: $it", DoneGate.isBareDone(it))
        }
    }

    @Test
    fun `nudge only after a failed tool batch and only once`() {
        assertTrue(DoneGate.shouldNudge(lastToolBatchFailed = true, nudgesUsed = 0, turnText = "done"))
        assertFalse(DoneGate.shouldNudge(lastToolBatchFailed = false, nudgesUsed = 0, turnText = "done"))
        assertFalse(DoneGate.shouldNudge(lastToolBatchFailed = true, nudgesUsed = 1, turnText = "done"))
        assertFalse(DoneGate.shouldNudge(lastToolBatchFailed = true, nudgesUsed = 0, turnText = "已修复并重新执行成功"))
        assertEquals(1, DoneGate.MAX_NUDGES)
    }

    @Test
    fun `reminder tells the model not to end on a bare done`() {
        assertTrue(DoneGate.REMINDER.contains("<system-reminder>"))
        assertTrue(DoneGate.REMINDER.contains("失败"))
        assertTrue(DoneGate.REMINDER.contains("重试"))
    }
}
