package com.openminis.app.proactive

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import com.openminis.app.agent.jobs.AgentJobRegistry
import com.openminis.app.logging.AppLogger
import com.openminis.app.offload.HealthManager
import com.openminis.app.offload.NotificationInbox
import com.openminis.app.offload.ScheduledNotificationStore
import com.openminis.app.scheduled.ScheduledTaskManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * 把本机各事实来源读成 [DailyFeedCard]。
 *
 * 读取全部在 IO 线程完成；每个来源都单独兜底，某个来源失败/没权限只是少一条，
 * 不影响其它来源。不写任何新账本，不调用模型。
 *
 * 展示的是全部历史动态（不再只限今天）：定时任务执行记录、已送达提醒、
 * 通知、后台任务与话题跟踪结果都会按时间跨天展示；话题的网络刷新由
 * [TopicTracker.refreshIfDue] 在后台单独触发，不阻塞这里的加载。
 */
/** 动态卡里来自本地事实源的原始输入；晨间总结复用同一份读取。 */
data class DailyFeedInputs(
    val events: List<CalendarEventInput> = emptyList(),
    val reminders: List<ReminderInput> = emptyList(),
    val health: HealthInput? = null,
    val topics: List<TopicFollowUpInput> = emptyList(),
)

object DailyFeedLoader {

    private const val TAG = "DailyFeed"
    private const val DAY_MS = 86_400_000L

    suspend fun loadInputs(
        context: Context,
        now: Long = System.currentTimeMillis(),
    ): DailyFeedInputs = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val zone = ZoneId.systemDefault()
        val events = runCatching { readCalendarEvents(app, now, zone) }
            .onFailure { AppLogger.warning(TAG, "calendar read failed: ${it.message}") }
            .getOrDefault(emptyList())
        val reminders = runCatching { readReminders(app) }.getOrDefault(emptyList())
        val health = runCatching { readHealth(app) }.getOrDefault(null)
        val topics = runCatching { TopicTracker.loadFollowUps(app) }.getOrDefault(emptyList())
        DailyFeedInputs(events = events, reminders = reminders, health = health, topics = topics)
    }

    suspend fun load(context: Context, now: Long = System.currentTimeMillis()): DailyFeedCard =
        withContext(Dispatchers.IO) {
            val app = context.applicationContext
            val zone = ZoneId.systemDefault()
            val inputs = loadInputs(app, now)
            val events = inputs.events
            val tasks = runCatching { ScheduledTaskManager(app).list() }.getOrDefault(emptyList())
            val reminders = inputs.reminders
            val health = inputs.health
            val notifications = runCatching {
                NotificationInbox.recent(50).map {
                    NotificationInput(it.packageName, it.appName, it.title, it.postedAt)
                }
            }.getOrDefault(emptyList())
            val jobs = runCatching {
                AgentJobRegistry.list().map { job ->
                    BackgroundJobInput(
                        id = job.id,
                        title = job.title,
                        active = job.isActive,
                        sessionId = job.runSessionId,
                        finishedAtMs = job.finishedAtMs,
                        detail = job.resultText ?: job.summaryLine,
                    )
                }
            }.getOrDefault(emptyList())

            val topics = inputs.topics

            val digestItems = runCatching {
                val dateKey = Instant.ofEpochMilli(now).atZone(zone).toLocalDate().toString()
                val sid = MorningDigestStore.sessionId(app)
                MorningDigestStore.loadItems(app, dateKey).mapIndexed { index, item ->
                    DigestItemInput(
                        id = index.toString(),
                        title = item.title,
                        detail = item.detail.ifBlank { null },
                        sessionId = sid,
                    )
                }
            }.getOrDefault(emptyList())

            DailyFeedBuilder.build(
                now = now,
                zone = zone,
                events = events,
                tasks = tasks,
                reminders = reminders,
                health = health,
                notifications = notifications,
                jobs = jobs,
                topics = topics,
                digestItems = digestItems,
                hiddenKeys = DailyFeedHidden.loadHidden(app),
                mutedKinds = DailyFeedHidden.loadMutedKinds(app),
            )
        }

    private fun readCalendarEvents(context: Context, now: Long, zone: ZoneId): List<CalendarEventInput> {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return emptyList()
        }
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val startMs = today.atStartOfDay(zone).toInstant().toEpochMilli()
        val endMs = today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val projection = arrayOf(
            CalendarContract.Events._ID,
            CalendarContract.Events.TITLE,
            CalendarContract.Events.DTSTART,
            CalendarContract.Events.DTEND,
            CalendarContract.Events.ALL_DAY,
            CalendarContract.Events.EVENT_LOCATION,
        )
        val selection = "${CalendarContract.Events.DTSTART} >= ? AND ${CalendarContract.Events.DTSTART} <= ?"
        val selectionArgs = arrayOf((startMs - DAY_MS).toString(), (endMs + DAY_MS).toString())
        val out = ArrayList<CalendarEventInput>()
        context.contentResolver.query(
            CalendarContract.Events.CONTENT_URI,
            projection,
            selection,
            selectionArgs,
            "${CalendarContract.Events.DTSTART} ASC",
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndexOrThrow(CalendarContract.Events._ID)
            val titleIdx = cursor.getColumnIndexOrThrow(CalendarContract.Events.TITLE)
            val startIdx = cursor.getColumnIndexOrThrow(CalendarContract.Events.DTSTART)
            val endIdx = cursor.getColumnIndexOrThrow(CalendarContract.Events.DTEND)
            val allDayIdx = cursor.getColumnIndexOrThrow(CalendarContract.Events.ALL_DAY)
            val locIdx = cursor.getColumnIndexOrThrow(CalendarContract.Events.EVENT_LOCATION)
            while (cursor.moveToNext() && out.size < 30) {
                val start = cursor.getLong(startIdx)
                if (start <= 0L) continue
                val allDay = cursor.getInt(allDayIdx) != 0
                val eventDate = if (allDay) {
                    Instant.ofEpochMilli(start).atZone(ZoneOffset.UTC).toLocalDate()
                } else {
                    Instant.ofEpochMilli(start).atZone(zone).toLocalDate()
                }
                if (eventDate != today) continue
                val end = cursor.getLong(endIdx).takeIf { !cursor.isNull(endIdx) && it > 0L }
                out += CalendarEventInput(
                    id = cursor.getLong(idIdx),
                    title = cursor.getString(titleIdx).orEmpty(),
                    startMs = start,
                    endMs = end,
                    allDay = allDay,
                    location = cursor.getString(locIdx),
                )
            }
        }
        return out
    }

    private fun readReminders(context: Context): List<ReminderInput> {
        val store = ScheduledNotificationStore(context)
        val records = (store.active() + store.history(100)).distinctBy { it.id }
        return records.map { r ->
            ReminderInput(
                id = r.id,
                title = r.title,
                body = r.body,
                triggerAtMs = r.triggerAtMs,
                state = when (r.state) {
                    ScheduledNotificationStore.State.PENDING -> ReminderState.PENDING
                    ScheduledNotificationStore.State.DELIVERING -> ReminderState.DELIVERING
                    ScheduledNotificationStore.State.DELIVERED -> ReminderState.DELIVERED
                    ScheduledNotificationStore.State.FAILED -> ReminderState.FAILED
                    ScheduledNotificationStore.State.CANCELLED -> ReminderState.CANCELLED
                },
                deliveredAtMs = r.deliveredAtMs,
                error = r.error,
            )
        }
    }

    private suspend fun readHealth(context: Context): HealthInput? {
        if (!HealthManager.isAvailable(context)) return null
        val steps = runCatching { HealthManager.readStepsYesterday(context) }.getOrNull()
        val sleep = runCatching { HealthManager.readSleepLastNight(context) }.getOrNull()
        if (steps == null && sleep == null) return null
        return HealthInput(
            stepsYesterday = steps,
            sleepLastNightMinutes = sleep?.toMinutes(),
        )
    }
}

/**
 * 今日动态的隐藏/「少看此类」状态。与 [com.openminis.app.pocketagent.PocketTodayHidden]
 * 一样只保存视图层偏好，不动任何来源数据。
 */
object DailyFeedHidden {

    private const val PREFS = "daily_feed_view"
    private const val KEY_HIDDEN = "hidden_keys"
    private const val KEY_MUTED = "muted_kinds"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun loadHidden(context: Context): Set<String> =
        runCatching { prefs(context).getStringSet(KEY_HIDDEN, emptySet())?.toSet().orEmpty() }
            .getOrDefault(emptySet())

    fun hide(context: Context, key: String) {
        val current = loadHidden(context).toMutableSet()
        if (current.add(key)) {
            runCatching { prefs(context).edit().putStringSet(KEY_HIDDEN, current).apply() }
        }
    }

    fun loadMutedKinds(context: Context): Set<DailyFeedKind> = runCatching {
        prefs(context).getStringSet(KEY_MUTED, emptySet()).orEmpty()
            .mapNotNull { wire -> DailyFeedKind.entries.firstOrNull { it.wire == wire } }
            .toSet()
    }.getOrDefault(emptySet())

    fun muteKind(context: Context, kind: DailyFeedKind) {
        val current = loadMutedKinds(context).map { it.wire }.toMutableSet()
        if (current.add(kind.wire)) {
            runCatching { prefs(context).edit().putStringSet(KEY_MUTED, current).apply() }
        }
    }

    /** 撤销隐藏和「少看此类」，让被过滤的动态重新出现。 */
    fun restoreAll(context: Context) {
        runCatching { prefs(context).edit().remove(KEY_HIDDEN).remove(KEY_MUTED).apply() }
    }
}
