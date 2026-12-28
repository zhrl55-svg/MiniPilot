package com.openminis.app.scheduled

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * self-improve 2026-12-15..27 threshold cards: wall-clock tasks fire late when
 * the phone freezes the app, so calendar triggers are armed with
 * AlarmManager.setAlarmClock; relative triggers keep the exact allow-while-idle
 * API and no system alarm indicator.
 */
class ScheduledAlarmKindTest {
    @Test
    fun `calendar triggers use the alarm-clock channel`() {
        assertTrue(ScheduledTaskManager.usesAlarmClock(ScheduledTriggerKind.CALENDAR))
    }

    @Test
    fun `relative and event triggers keep the quiet channel`() {
        assertFalse(ScheduledTaskManager.usesAlarmClock(ScheduledTriggerKind.AFTER))
        assertFalse(ScheduledTaskManager.usesAlarmClock(ScheduledTriggerKind.INTERVAL))
        assertFalse(ScheduledTaskManager.usesAlarmClock(ScheduledTriggerKind.ON_COMPLETION))
        assertFalse(ScheduledTaskManager.usesAlarmClock(ScheduledTriggerKind.CONDITIONAL))
    }
}
