package com.openminis.app.proactive

import com.openminis.app.scheduled.ConditionSpec
import com.openminis.app.scheduled.ScheduledRepeatMode
import com.openminis.app.scheduled.ScheduledRun
import com.openminis.app.scheduled.ScheduledTask
import com.openminis.app.scheduled.ScheduledTriggerKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class DailyFeedTest {

    private val zone = ZoneId.of("Asia/Shanghai")
    private val now = ZonedDateTime.of(2026, 12, 20, 10, 0, 0, 0, zone).toInstant().toEpochMilli()
    private val startOfDay = ZonedDateTime.of(2026, 12, 20, 0, 0, 0, 0, zone).toInstant().toEpochMilli()

    private fun task(
        id: String,
        label: String = id,
        enabled: Boolean = true,
        triggerKind: ScheduledTriggerKind = ScheduledTriggerKind.CALENDAR,
        runHistory: List<ScheduledRun> = emptyList(),
        conditionSpec: String? = null,
    ) = ScheduledTask(
        id = id,
        label = label,
        timeOfDayHour = 15,
        timeOfDayMinute = 0,
        repeatMode = ScheduledRepeatMode.ONCE,
        prompt = "prompt",
        enabled = enabled,
        createdAt = now,
        triggerKind = triggerKind,
        conditionSpec = conditionSpec,
        runHistory = runHistory,
    )

    @Test
    fun `today feed collects each source with provenance and excludes tomorrow`() {
        val card = DailyFeedBuilder.build(
            now = now,
            zone = zone,
            events = listOf(
                CalendarEventInput(1, "牙医", startOfDay + 3 * 3_600_000L, null, false, "诊所"),
                CalendarEventInput(2, "明天的会", startOfDay + 26 * 3_600_000L, null, false, null),
            ),
            tasks = listOf(
                task(
                    id = "t1",
                    label = "下午提醒",
                    runHistory = listOf(
                        ScheduledRun(startOfDay + 8 * 3_600_000L, "s1", "今天已经执行过", ok = true),
                    ),
                ),
            ),
            reminders = listOf(
                ReminderInput("r1", "喝水", "起来走走", startOfDay + 11 * 3_600_000L, ReminderState.PENDING),
            ),
            health = HealthInput(stepsYesterday = 8432, sleepLastNightMinutes = 402),
            notifications = listOf(
                NotificationInput("com.example.chat", "微信", "张三发来一条消息", startOfDay + 9 * 3_600_000L),
            ),
        )

        val titles = card.items.map { it.title }
        assertTrue(titles.any { it == "牙医" })
        assertFalse(titles.any { it.contains("明天的会") })
        assertTrue(titles.any { it.contains("下午提醒") && it.contains("将在 15:00 触发") })
        assertTrue(titles.any { it.contains("下午提醒") && it.contains("已执行") })
        assertTrue(titles.any { it == "提醒：喝水" })
        assertTrue(titles.any { it == "昨日步数：8,432 步" })
        assertTrue(titles.any { it == "昨晚睡眠：6h 42m" })
        assertTrue(titles.any { it == "微信：张三发来一条消息" })
        // Every item carries a source label; notification body is never included.
        assertTrue(card.items.all { it.sourceLabel.isNotBlank() })
        assertTrue(card.items.filter { it.kind == DailyFeedKind.NOTIFICATION }.all { it.detail == null })
        // Provenance action for calendar / task / health.
        assertTrue(card.items.any { it.action == DailyFeedAction.OpenCalendar })
        assertTrue(card.items.any { it.action is DailyFeedAction.OpenTaskRuns })
        assertTrue(card.items.any { it.action == DailyFeedAction.OpenSettings })
    }

    @Test
    fun `failed run and failed reminder are alerts`() {
        val card = DailyFeedBuilder.build(
            now = now,
            zone = zone,
            tasks = listOf(
                task(
                    id = "t-fail",
                    label = "备份",
                    runHistory = listOf(
                        ScheduledRun(startOfDay + 8 * 3_600_000L, null, "timeout", ok = false),
                    ),
                ),
            ),
            reminders = listOf(
                ReminderInput(
                    "r-fail", "吃药", null, startOfDay + 9 * 3_600_000L,
                    ReminderState.FAILED, error = "通知权限被关闭",
                ),
            ),
        )
        val alerts = card.items.filter { it.kind == DailyFeedKind.ALERT }
        assertEquals(2, alerts.size)
        assertTrue(alerts.all { it.important })
        assertTrue(alerts.any { it.title.contains("备份") && it.title.contains("执行失败") })
        assertTrue(alerts.any { it.title.contains("吃药") && it.detail == "通知权限被关闭" })
    }

    @Test
    fun `hidden keys and muted kinds filter items and report hidden count`() {
        val full = DailyFeedBuilder.build(
            now = now,
            zone = zone,
            events = listOf(
                CalendarEventInput(1, "牙医", startOfDay + 3 * 3_600_000L, null, false, null),
            ),
            health = HealthInput(stepsYesterday = 100),
        )
        val calKey = full.items.first { it.kind == DailyFeedKind.CALENDAR }.key
        val filtered = DailyFeedBuilder.build(
            now = now,
            zone = zone,
            events = listOf(
                CalendarEventInput(1, "牙医", startOfDay + 3 * 3_600_000L, null, false, null),
            ),
            health = HealthInput(stepsYesterday = 100),
            hiddenKeys = setOf(calKey),
            mutedKinds = setOf(DailyFeedKind.HEALTH),
        )
        assertTrue(filtered.items.isEmpty())
        assertEquals(2, filtered.hiddenCount)
    }

    @Test
    fun `conditional waiting task uses Chinese condition description`() {
        val spec = ConditionSpec.AllOf(
            listOf(
                ConditionSpec.BatteryBelow(20),
                ConditionSpec.WifiSsidChanged("home"),
            ),
        )
        val card = DailyFeedBuilder.build(
            now = now,
            zone = zone,
            tasks = listOf(
                task(
                    id = "cond",
                    label = "回家充电",
                    triggerKind = ScheduledTriggerKind.CONDITIONAL,
                    conditionSpec = spec.encode(),
                ),
            ),
        )
        val waiting = card.items.firstOrNull { it.title.contains("正在等待触发") }
        assertNotNull(waiting)
        assertTrue(waiting!!.detail!!.contains("电量低于 20% 且 连接「home」Wi-Fi"))
    }

    @Test
    fun `history from earlier days is kept rather than limited to today`() {
        val twoDaysAgo = startOfDay - 2 * 86_400_000L + 8 * 3_600_000L
        val card = DailyFeedBuilder.build(
            now = now,
            zone = zone,
            tasks = listOf(
                task(
                    id = "t-old",
                    label = "每日简报",
                    runHistory = listOf(
                        ScheduledRun(twoDaysAgo, "s-old", "两天前的执行结果", ok = true),
                        ScheduledRun(startOfDay + 8 * 3_600_000L, "s-today", "今天的结果", ok = true),
                    ),
                ),
            ),
            reminders = listOf(
                ReminderInput(
                    "r-old", "交房租", null, twoDaysAgo, ReminderState.DELIVERED,
                    deliveredAtMs = twoDaysAgo,
                ),
            ),
            jobs = listOf(
                BackgroundJobInput("job-old", "整理收藏", false, "sess-1", twoDaysAgo, "已完成"),
            ),
        )
        val titles = card.items.map { it.title }
        assertEquals(2, card.items.count { it.title.contains("每日简报") && it.title.contains("已执行") })
        assertTrue(titles.any { it == "提醒已送达：交房租" })
        assertTrue(titles.any { it == "后台任务完成：整理收藏" })
        val oldRun = card.items.first { it.key == "run:t-old:$twoDaysAgo" }
        assertEquals("12月18日 08:00", oldRun.timeText)
        // newest first
        assertEquals(twoDaysAgo, card.items.last().timeMs)
    }

    @Test
    fun `topic follow-ups are emitted with provenance and source link`() {
        val published = startOfDay + 9 * 3_600_000L
        val card = DailyFeedBuilder.build(
            now = now,
            zone = zone,
            topics = listOf(
                TopicFollowUpInput(
                    id = "topic:1:abc",
                    topicId = "topic:1",
                    topicLabel = "Solana",
                    title = "Solana 生态发布新版本",
                    detail = "摘要内容",
                    url = "https://example.com/news",
                    publishedAtMs = published,
                    fetchedAtMs = published,
                    sourceSessionId = "sess-topic",
                ),
            ),
        )
        val item = card.items.single()
        assertEquals(DailyFeedKind.TOPIC, item.kind)
        assertEquals("话题 · Solana", item.sourceLabel)
        assertEquals("Solana 生态发布新版本", item.title)
        assertEquals("摘要内容", item.detail)
        assertEquals(DailyFeedAction.OpenUrl("https://example.com/news"), item.action)
        assertEquals(published, item.timeMs)
    }

    @Test
    fun `relative time text covers today yesterday and older dates`() {
        val sameDay = startOfDay + 9 * 3_600_000L
        assertEquals("1小时前", DailyFeedBuilder.relativeTimeText(sameDay, now, zone))
        assertEquals("30分钟前", DailyFeedBuilder.relativeTimeText(now - 30 * 60_000L, now, zone))
        assertEquals("昨天 20:00", DailyFeedBuilder.relativeTimeText(
            startOfDay - 4 * 3_600_000L, now, zone,
        ))
        assertEquals("12月18日 08:00", DailyFeedBuilder.relativeTimeText(
            startOfDay - 2 * 86_400_000L + 8 * 3_600_000L, now, zone,
        ))
        assertEquals("今天 15:00", DailyFeedBuilder.relativeTimeText(
            startOfDay + 15 * 3_600_000L, now, zone,
        ))
    }

    @Test
    fun `empty inputs produce an empty feed rather than invented items`() {
        val card = DailyFeedBuilder.build(now = now, zone = zone)
        assertTrue(card.items.isEmpty())
        assertEquals(0, card.hiddenCount)
    }

    @Test
    fun `digest items render as important reminder entries linking to the digest session`() {
        val card = DailyFeedBuilder.build(
            now = now,
            zone = zone,
            digestItems = listOf(
                DigestItemInput(id = "0", title = "交电费", detail = "今天截止", sessionId = "sess-1"),
                DigestItemInput(id = "1", title = "快递到驿站"),
            ),
        )
        val digest = card.items.filter { it.kind == DailyFeedKind.DIGEST }
        assertEquals(2, digest.size)
        assertTrue(digest.all { it.important })
        assertEquals("提醒事项", digest.first().sourceLabel)
        assertEquals(DailyFeedAction.OpenChat("sess-1"), digest.first { it.title == "交电费" }.action)
        assertEquals(null, digest.first { it.title == "快递到驿站" }.action)
    }

    @Test
    fun `digest kind respects mute and hidden filters`() {
        val muted = DailyFeedBuilder.build(
            now = now,
            zone = zone,
            digestItems = listOf(DigestItemInput(id = "0", title = "交电费")),
            mutedKinds = setOf(DailyFeedKind.DIGEST),
        )
        assertTrue(muted.items.none { it.kind == DailyFeedKind.DIGEST })
        assertEquals(1, muted.hiddenCount)
        val hidden = DailyFeedBuilder.build(
            now = now,
            zone = zone,
            digestItems = listOf(DigestItemInput(id = "0", title = "交电费")),
            hiddenKeys = setOf("digest:${cardDateKey()}:0"),
        )
        assertTrue(hidden.items.none { it.kind == DailyFeedKind.DIGEST })
    }

    @Test
    fun `digest items sort to the top above timed items`() {
        val card = DailyFeedBuilder.build(
            now = now,
            zone = zone,
            events = listOf(CalendarEventInput(1, "牙医", startOfDay + 3 * 3_600_000L, null, false, null)),
            digestItems = listOf(DigestItemInput(id = "0", title = "交电费")),
        )
        assertEquals(DailyFeedKind.DIGEST, card.items.first().kind)
    }

    private fun cardDateKey() = "2026-12-20"
}
