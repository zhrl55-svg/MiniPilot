package com.openminis.app.proactive

import com.openminis.app.scheduled.ConditionSpec
import com.openminis.app.scheduled.ScheduledRepeatMode
import com.openminis.app.scheduled.ScheduledTask
import com.openminis.app.scheduled.ScheduledTriggerKind
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * 今日「与你相关」的动态。
 *
 * 设计原则（借鉴 Muse 的动态页，但只取适合本机的部分）：
 *  - 每条动态都必须来自一个本地可查的事实来源（日程、定时任务、提醒、健康、
 *    通知标题、后台任务），带来源标签与时间；取不到就不生成，不推测、不编造。
 *  - 聚合是纯本地规则，不调用模型、不消耗额度；因此不需要后台常驻服务，
 *    每次打开今日卡时按当天数据重新计算即可。
 *  - 通知只取标题，不取正文；健康数据只在 Health Connect 可用且已授权时出现；
 *    日程只在已有日历读取权限时出现。
 *  - 「动态」不是待办：可以隐藏、少看此类，或交给 MiniPilot 让用户确认后再发。
 */
enum class DailyFeedKind(val wire: String) {
    CALENDAR("calendar"),
    SCHEDULE("schedule"),
    REMINDER("reminder"),
    HEALTH("health"),
    NOTIFICATION("notification"),
    BACKGROUND("background"),
    ALERT("alert"),
    TOPIC("topic"),
    DIGEST("digest"),
}

sealed class DailyFeedAction {
    data class OpenTaskRuns(val taskId: String) : DailyFeedAction()
    data class OpenChat(val sessionId: String) : DailyFeedAction()
    data object OpenScheduledTasks : DailyFeedAction()
    data object OpenCalendar : DailyFeedAction()
    data object OpenSettings : DailyFeedAction()
    data class OpenUrl(val url: String) : DailyFeedAction()
}

data class DailyFeedItem(
    val key: String,
    val kind: DailyFeedKind,
    val sourceLabel: String,
    val title: String,
    val detail: String? = null,
    val timeText: String? = null,
    val timeMs: Long? = null,
    val important: Boolean = false,
    val action: DailyFeedAction? = null,
)

data class DailyFeedCard(
    val dateKey: String,
    val items: List<DailyFeedItem>,
    /** 被隐藏或被「少看此类」过滤掉的条数（可恢复）。 */
    val hiddenCount: Int = 0,
)

/** 晨间总结产出的提醒事项，作为动态卡的一类条目展示。 */
data class DigestItemInput(
    val id: String,
    val title: String,
    val detail: String? = null,
    val sourceLabel: String = "提醒事项",
    val timeMs: Long? = null,
    val sessionId: String? = null,
)

data class CalendarEventInput(
    val id: Long,
    val title: String,
    val startMs: Long,
    val endMs: Long?,
    val allDay: Boolean,
    val location: String?,
)

enum class ReminderState { PENDING, DELIVERING, DELIVERED, FAILED, CANCELLED }

data class ReminderInput(
    val id: String,
    val title: String,
    val body: String?,
    val triggerAtMs: Long,
    val state: ReminderState,
    val deliveredAtMs: Long? = null,
    val error: String? = null,
)

data class NotificationInput(
    val packageName: String,
    val appName: String,
    val title: String,
    val postedAt: Long,
)

data class BackgroundJobInput(
    val id: String,
    val title: String,
    val active: Boolean,
    val sessionId: String?,
    val finishedAtMs: Long?,
    val detail: String?,
)

data class HealthInput(
    val stepsYesterday: Int? = null,
    val sleepLastNightMinutes: Long? = null,
)

internal object DailyFeedBuilder {

    private val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.US)
    private val DATE_TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("M月d日 HH:mm", Locale.CHINA)
    private const val MAX_ITEMS = 200
    private const val MAX_NOTIFICATIONS = 30
    private const val MAX_JOBS = 20

    fun build(
        now: Long,
        zone: ZoneId,
        events: List<CalendarEventInput> = emptyList(),
        tasks: List<ScheduledTask> = emptyList(),
        reminders: List<ReminderInput> = emptyList(),
        health: HealthInput? = null,
        notifications: List<NotificationInput> = emptyList(),
        jobs: List<BackgroundJobInput> = emptyList(),
        topics: List<TopicFollowUpInput> = emptyList(),
        digestItems: List<DigestItemInput> = emptyList(),
        hiddenKeys: Set<String> = emptySet(),
        mutedKinds: Set<DailyFeedKind> = emptySet(),
    ): DailyFeedCard {
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val dateKey = today.toString()
        val startMs = today.atStartOfDay(zone).toInstant().toEpochMilli()
        val endMs = today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()

        fun inToday(ms: Long?): Boolean = ms != null && ms >= startMs && ms < endMs
        fun time(ms: Long): String = Instant.ofEpochMilli(ms).atZone(zone).format(TIME_FMT)
        // 全量历史动态用相对/日期时间展示（今天 HH:mm / 昨天 / 3小时前 / 12月18日）。
        fun displayTime(ms: Long): String = relativeTimeText(ms, now, zone)

        val raw = ArrayList<DailyFeedItem>()

        // ── 日程 ────────────────────────────────────────────────────────────
        for (event in events) {
            if (!inToday(event.startMs)) continue
            val title = event.title.trim().ifBlank { "日程" }
            val location = event.location?.trim()?.takeIf { it.isNotBlank() }
            val detail = when {
                event.allDay -> listOfNotNull("全天", location).joinToString(" · ")
                location != null -> location
                event.endMs != null && event.endMs > event.startMs -> "到 ${time(event.endMs)}"
                else -> null
            }
            raw += DailyFeedItem(
                key = "cal:$dateKey:${event.id}",
                kind = DailyFeedKind.CALENDAR,
                sourceLabel = "日程",
                title = title,
                detail = detail,
                timeText = if (event.allDay) "全天" else time(event.startMs),
                timeMs = event.startMs,
                action = DailyFeedAction.OpenCalendar,
            )
        }

        // ── 定时任务 / 条件任务 ─────────────────────────────────────────────
        for (task in tasks) {
            val label = taskLabel(task)
            if (task.enabled) {
                val next = task.nextTriggerMs(now)
                if (next != null && inToday(next)) {
                    val overdue = next <= now
                    raw += DailyFeedItem(
                        key = "sched:$dateKey:${task.id}:$next",
                        kind = DailyFeedKind.SCHEDULE,
                        sourceLabel = "定时任务",
                        title = "「$label」${if (overdue) "已到触发时间" else "将在 ${time(next)} 触发"}",
                        detail = describeTrigger(task),
                        timeText = if (overdue) "现在" else time(next),
                        timeMs = next,
                        action = DailyFeedAction.OpenScheduledTasks,
                    )
                }
            }
            for (run in task.runHistory) {
                if (run.firedAt > endMs) continue
                val failed = !run.ok
                val preview = run.preview?.replace('\n', ' ')?.trim()?.takeIf { it.isNotBlank() }?.take(100)
                raw += DailyFeedItem(
                    key = "run:${task.id}:${run.firedAt}",
                    kind = if (failed) DailyFeedKind.ALERT else DailyFeedKind.SCHEDULE,
                    sourceLabel = "定时任务",
                    title = "「$label」${if (failed) "执行失败" else "已执行"}",
                    detail = preview ?: describeTrigger(task),
                    timeText = displayTime(run.firedAt),
                    timeMs = run.firedAt,
                    important = failed,
                    action = DailyFeedAction.OpenTaskRuns(task.id),
                )
            }
        }
        val waiting = tasks.filter {
            it.enabled && (it.triggerKind == ScheduledTriggerKind.CONDITIONAL ||
                it.triggerKind == ScheduledTriggerKind.ON_COMPLETION)
        }
        if (waiting.isNotEmpty()) {
            raw += DailyFeedItem(
                key = "cond-wait:$dateKey",
                kind = DailyFeedKind.SCHEDULE,
                sourceLabel = "条件任务",
                title = "${waiting.size} 个条件任务正在等待触发",
                detail = waiting.take(3).joinToString("；") { "${taskLabel(it)}：${describeTrigger(it)}" },
                timeText = "等待中",
                timeMs = null,
                action = DailyFeedAction.OpenScheduledTasks,
            )
        }

        // ── 提醒 ────────────────────────────────────────────────────────────
        for (reminder in reminders) {
            val title = reminder.title.trim().ifBlank { "未命名提醒" }
            when (reminder.state) {
                ReminderState.PENDING, ReminderState.DELIVERING -> if (inToday(reminder.triggerAtMs)) {
                    raw += DailyFeedItem(
                        key = "rem:$dateKey:${reminder.id}",
                        kind = DailyFeedKind.REMINDER,
                        sourceLabel = "提醒",
                        title = "提醒：$title",
                        detail = reminder.body?.trim()?.takeIf { it.isNotBlank() }?.take(80),
                        timeText = time(reminder.triggerAtMs),
                        timeMs = reminder.triggerAtMs,
                        action = DailyFeedAction.OpenScheduledTasks,
                    )
                }
                ReminderState.DELIVERED -> {
                    val at = reminder.deliveredAtMs ?: reminder.triggerAtMs
                    if (at <= endMs) {
                        raw += DailyFeedItem(
                            key = "rem-done:${reminder.id}:$at",
                            kind = DailyFeedKind.REMINDER,
                            sourceLabel = "提醒",
                            title = "提醒已送达：$title",
                            detail = null,
                            timeText = displayTime(at),
                            timeMs = at,
                        )
                    }
                }
                ReminderState.FAILED -> {
                    if (reminder.triggerAtMs <= endMs) {
                        raw += DailyFeedItem(
                            key = "rem-fail:${reminder.id}",
                            kind = DailyFeedKind.ALERT,
                            sourceLabel = "提醒",
                            title = "提醒未送达：$title",
                            detail = reminder.error?.trim()?.takeIf { it.isNotBlank() }?.take(100)
                                ?: "投递失败，请检查通知权限",
                            timeText = displayTime(reminder.triggerAtMs),
                            timeMs = reminder.triggerAtMs,
                            important = true,
                        )
                    }
                }
                ReminderState.CANCELLED -> Unit
            }
        }

        // ── 健康（Health Connect 可用且已授权时才有） ─────────────────────────
        health?.let { h ->
            h.stepsYesterday?.let { steps ->
                raw += DailyFeedItem(
                    key = "health:steps:$dateKey",
                    kind = DailyFeedKind.HEALTH,
                    sourceLabel = "健康",
                    title = "昨日步数：${formatInt(steps)} 步",
                    detail = "来自 Health Connect",
                    timeText = "昨日",
                    timeMs = startMs,
                    action = DailyFeedAction.OpenSettings,
                )
            }
            h.sleepLastNightMinutes?.let { minutes ->
                raw += DailyFeedItem(
                    key = "health:sleep:$dateKey",
                    kind = DailyFeedKind.HEALTH,
                    sourceLabel = "健康",
                    title = "昨晚睡眠：${formatSleep(minutes)}",
                    detail = "来自 Health Connect",
                    timeText = "昨晚",
                    timeMs = startMs,
                    action = DailyFeedAction.OpenSettings,
                )
            }
        }

        // ── 通知（只取标题，不取正文；进程内最近记录） ─────────────────────────
        notifications
            .filter { it.postedAt <= endMs && it.title.isNotBlank() }
            .distinctBy { it.packageName to it.title }
            .sortedByDescending { it.postedAt }
            .take(MAX_NOTIFICATIONS)
            .forEach { n ->
                raw += DailyFeedItem(
                    key = "notif:${n.packageName}:${n.postedAt}:${n.title.hashCode()}",
                    kind = DailyFeedKind.NOTIFICATION,
                    sourceLabel = "通知",
                    title = "${n.appName.ifBlank { n.packageName }}：${n.title.trim().take(40)}",
                    detail = null,
                    timeText = displayTime(n.postedAt),
                    timeMs = n.postedAt,
                )
            }

        // ── 后台任务 ────────────────────────────────────────────────────────
        jobs.take(MAX_JOBS).forEach { job ->
            val title = job.title.trim().ifBlank { "后台任务" }
            if (job.active) {
                raw += DailyFeedItem(
                    key = "job:${job.id}",
                    kind = DailyFeedKind.BACKGROUND,
                    sourceLabel = "后台任务",
                    title = "后台任务进行中：$title",
                    detail = job.detail?.replace('\n', ' ')?.trim()?.takeIf { it.isNotBlank() }?.take(100),
                    timeText = "进行中",
                    timeMs = null,
                    action = job.sessionId?.let { DailyFeedAction.OpenChat(it) },
                )
            } else if (job.finishedAtMs != null && job.finishedAtMs <= endMs) {
                raw += DailyFeedItem(
                    key = "job-done:${job.id}",
                    kind = DailyFeedKind.BACKGROUND,
                    sourceLabel = "后台任务",
                    title = "后台任务完成：$title",
                    detail = job.detail?.replace('\n', ' ')?.trim()?.takeIf { it.isNotBlank() }?.take(100),
                    timeText = displayTime(job.finishedAtMs),
                    timeMs = job.finishedAtMs,
                    action = job.sessionId?.let { DailyFeedAction.OpenChat(it) },
                )
            }
        }

        // ── 话题跟踪（agent 对讨论过话题的后续跟进） ───────────────────────────
        topics.forEach { followUp ->
            if (followUp.title.isBlank()) return@forEach
            val label = followUp.topicLabel.trim().ifBlank { "话题" }
            val at = followUp.publishedAtMs.takeIf { it > 0 && it <= endMs } ?: followUp.fetchedAtMs
            if (at > endMs) return@forEach
            raw += DailyFeedItem(
                key = "topic:${followUp.id}",
                kind = DailyFeedKind.TOPIC,
                sourceLabel = "话题 · $label",
                title = followUp.title.trim().take(120),
                detail = followUp.detail?.trim()?.takeIf { it.isNotBlank() }?.take(160)
                    ?: "与你讨论过的话题「$label」相关的后续内容",
                timeText = displayTime(at),
                timeMs = at,
                action = followUp.url?.trim()?.takeIf { it.isNotBlank() }
                    ?.let { DailyFeedAction.OpenUrl(it) }
                    ?: followUp.sourceSessionId?.let { DailyFeedAction.OpenChat(it) },
            )
        }

        // ── 晨间提醒（模型从短信/动态里挑出的值得提醒事项） ──────────────────
        digestItems.forEach { d ->
            raw += DailyFeedItem(
                key = "digest:$dateKey:${d.id}",
                kind = DailyFeedKind.DIGEST,
                sourceLabel = d.sourceLabel,
                title = d.title,
                detail = d.detail?.trim()?.takeIf { it.isNotBlank() }?.take(160),
                timeText = d.timeMs?.let(::displayTime) ?: "今天",
                timeMs = d.timeMs,
                important = true,
                action = d.sessionId?.let { DailyFeedAction.OpenChat(it) },
            )
        }

        val filtered = raw.filterNot { it.key in hiddenKeys || it.kind in mutedKinds }
        val hiddenCount = raw.size - filtered.size
        val sorted = filtered
            .sortedWith(
                // [morning-digest] 晨间提醒事项置顶，不被历史动态淹没。
                compareBy<DailyFeedItem> { it.kind != DailyFeedKind.DIGEST }
                    .thenBy { it.timeMs == null }
                    .thenByDescending { it.timeMs ?: 0L }
                    .thenBy { it.key },
            )
            .take(MAX_ITEMS)
        return DailyFeedCard(dateKey = dateKey, items = sorted, hiddenCount = hiddenCount)
    }

    internal fun taskLabel(task: ScheduledTask): String =
        task.label.trim().ifBlank {
            task.prompt.trim().lineSequence().firstOrNull()?.take(20)?.ifBlank { null } ?: "未命名任务"
        }

    internal fun describeTrigger(task: ScheduledTask): String = when (task.triggerKind) {
        ScheduledTriggerKind.CALENDAR -> {
            val repeat = when (task.repeatMode) {
                ScheduledRepeatMode.ONCE -> "一次"
                ScheduledRepeatMode.DAILY -> "每天"
                ScheduledRepeatMode.WEEKDAYS -> "工作日"
                ScheduledRepeatMode.CUSTOM -> "自定义"
            }
            String.format(Locale.US, "%02d:%02d · %s", task.timeOfDayHour, task.timeOfDayMinute, repeat)
        }
        ScheduledTriggerKind.AFTER -> "延时 ${formatDuration(task.delaySec ?: 0L)}"
        ScheduledTriggerKind.INTERVAL -> "每 ${formatDuration(task.intervalSec ?: 0L)}"
        ScheduledTriggerKind.ON_COMPLETION -> "等待「${task.onCompletionOf.orEmpty().take(8)}」完成"
        ScheduledTriggerKind.CONDITIONAL ->
            ConditionSpec.decode(task.conditionSpec)?.let { describeConditionZh(it) } ?: "条件触发"
    }

    internal fun describeConditionZh(spec: ConditionSpec): String = when (spec) {
        is ConditionSpec.BatteryBelow -> "电量低于 ${spec.percent}%"
        is ConditionSpec.WifiSsidChanged ->
            if (spec.toSsid == null) "连接任意 Wi-Fi" else "连接「${spec.toSsid}」Wi-Fi"
        is ConditionSpec.GeoFence -> {
            val dir = if (spec.transition == ConditionSpec.GeoTransition.ENTER) "进入" else "离开"
            "${dir} ${spec.radiusMeters} 米范围"
        }
        is ConditionSpec.NotificationKeyword -> {
            val app = spec.appPackage?.let { "（$it）" } ?: ""
            "通知含「${spec.keyword}」$app"
        }
        is ConditionSpec.NotificationSemantic -> {
            val app = spec.appPackage?.let { "（$it）" } ?: ""
            "通知符合「${spec.criterion}」$app"
        }
        is ConditionSpec.AllOf -> spec.children.joinToString(" 且 ") { describeConditionZh(it) }
        is ConditionSpec.AnyOf -> spec.children.joinToString(" 或 ") { describeConditionZh(it) }
    }

    /** 动态时间：未来的今天时刻写「今天 HH:mm」，过去按相对/日期显示。 */
    internal fun relativeTimeText(ms: Long, now: Long, zone: ZoneId): String {
        val z = Instant.ofEpochMilli(ms).atZone(zone)
        val nowZ = Instant.ofEpochMilli(now).atZone(zone)
        val diff = now - ms
        return when {
            diff < 0 -> if (z.toLocalDate() == nowZ.toLocalDate()) {
                "今天 ${z.format(TIME_FMT)}"
            } else {
                z.format(DATE_TIME_FMT)
            }
            diff < 60_000L -> "刚刚"
            diff < 3_600_000L -> "${diff / 60_000L}分钟前"
            z.toLocalDate() == nowZ.toLocalDate().minusDays(1) -> "昨天 ${z.format(TIME_FMT)}"
            diff < 86_400_000L -> "${diff / 3_600_000L}小时前"
            z.year == nowZ.year -> z.format(DATE_TIME_FMT)
            else -> "${z.year}年${z.monthValue}月${z.dayOfMonth}日"
        }
    }

    private fun formatDuration(sec: Long): String = when {
        sec >= 86_400 -> "${sec / 86_400}天"
        sec >= 3600 -> "${sec / 3600}小时"
        sec >= 60 -> "${sec / 60}分钟"
        else -> "${sec}秒"
    }

    private fun formatSleep(minutes: Long): String {
        val h = minutes / 60
        val m = minutes % 60
        return if (h > 0) "${h}h ${m}m" else "${m}m"
    }

    private fun formatInt(value: Int): String = String.format(Locale.US, "%,d", value)
}
