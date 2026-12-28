package com.openminis.app.sandbox.offload

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * self-improve card 2026-12-17-65052de0-3: `minis-scheduled create --time`
 * without `--repeat` makes a one-shot task and the reply used to look the
 * same as a daily one. The reminder fires only for that implicit default.
 */
class ScheduledOneShotReminderTest {

    private fun args(vararg argv: String) = OffloadArgs(argv.toList())

    private fun trigger(vararg argv: String) =
        ScheduledTaskOffloadHandler.parseTrigger(args(*argv)) { "task-id" }

    @Test
    fun `time without repeat is flagged as one-shot`() {
        val a = args("--time", "07:30")
        assertTrue(ScheduledTaskOffloadHandler.needsOneShotReminder(a, trigger("--time", "07:30")))
    }

    @Test
    fun `explicit daily repeat or cron trigger is not flagged`() {
        val daily = args("--time", "07:30", "--repeat", "daily")
        assertFalse(ScheduledTaskOffloadHandler.needsOneShotReminder(daily, trigger("--time", "07:30", "--repeat", "daily")))
        val cron = args("--time", "07:30", "--trigger", "cron")
        assertFalse(ScheduledTaskOffloadHandler.needsOneShotReminder(cron, trigger("--time", "07:30", "--trigger", "cron")))
    }

    @Test
    fun `explicit once and after triggers are not flagged`() {
        val once = args("--time", "07:30", "--repeat", "once")
        assertFalse(ScheduledTaskOffloadHandler.needsOneShotReminder(once, trigger("--time", "07:30", "--repeat", "once")))
        val after = args("--after", "30m")
        assertFalse(ScheduledTaskOffloadHandler.needsOneShotReminder(after, trigger("--after", "30m")))
    }
}
