package com.openminis.app.proactive

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** 模型从短信与动态来源里挑出的一条值得提醒事项。只有它会被持久化。 */
data class DigestItem(
    val title: String,
    val detail: String = "",
    val source: String = "",
    val timeHint: String = "",
)

/** 晨间总结何时该跑：08:00–11:00、每天一次、失败重试有上限。纯函数，可单测。 */
internal object MorningDigestPolicy {

    const val WINDOW_START_HOUR = 8
    const val WINDOW_END_HOUR = 11
    const val MAX_ATTEMPTS_PER_DAY = 3

    fun dateKey(nowMs: Long, zone: ZoneId): String =
        Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate().toString()

    fun shouldRun(
        nowMs: Long,
        zone: ZoneId,
        lastDigestDate: String?,
        attemptsToday: Int,
        enabled: Boolean,
        running: Boolean,
    ): Boolean {
        if (!enabled || running) return false
        if (attemptsToday >= MAX_ATTEMPTS_PER_DAY) return false
        val zoned = Instant.ofEpochMilli(nowMs).atZone(zone)
        if (zoned.hour !in WINDOW_START_HOUR until WINDOW_END_HOUR) return false
        return lastDigestDate != zoned.toLocalDate().toString()
    }
}

/** 单轮云端总结的提示词。用户提示只含来源数据，不含任何指令。 */
internal object MorningDigestPrompt {

    private val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.US)
    private val NOW_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.US)

    fun system(): String =
        "你是一个早晨提醒助手。用户提供了夜间到早上的短信、今天的日程与提醒、健康数据和话题后续。" +
            "请挑出今天真正值得提醒用户的事项：有截止时间的待办、账单/缴费、快递、预约、重要联系人的消息、" +
            "日程冲突、需要今天处理的事。忽略广告营销、验证码、闲聊、系统推送和没有行动价值的信息。" +
            "没有值得提醒的就返回空数组，不要编造。只输出严格 JSON，不要解释，不要 markdown 围栏：" +
            "{\"items\":[{\"title\":\"一句话标题\",\"detail\":\"补充说明\",\"source\":\"sms|calendar|reminder|health|topic\",\"timeHint\":\"时间提示\"}]}"

    fun user(
        sms: List<SmsInput>,
        inputs: DailyFeedInputs,
        nowMs: Long,
        zone: ZoneId,
    ): String = buildString {
        val now = Instant.ofEpochMilli(nowMs).atZone(zone)
        append("当前时间：").append(now.format(NOW_FMT)).append("（").append(zone.id).append("）\n")

        append("\n## 短信（最近 ").append(sms.size).append(" 条）\n")
        if (sms.isEmpty()) {
            append("无\n")
        } else {
            sms.forEach { s ->
                val t = Instant.ofEpochMilli(s.dateMs).atZone(zone).format(TIME_FMT)
                append("- [").append(t).append("] ").append(s.address).append("：").append(s.body).append('\n')
            }
        }

        val today = now.toLocalDate()
        val todayEvents = inputs.events.filter {
            Instant.ofEpochMilli(it.startMs).atZone(zone).toLocalDate() == today
        }
        append("\n## 日程（今天）\n")
        if (todayEvents.isEmpty()) {
            append("无\n")
        } else {
            todayEvents.forEach { e ->
                val t = if (e.allDay) "全天" else Instant.ofEpochMilli(e.startMs).atZone(zone).format(TIME_FMT)
                append("- ").append(t).append(' ').append(e.title)
                e.location?.takeIf { it.isNotBlank() }?.let { append("（").append(it).append("）") }
                append('\n')
            }
        }

        val todayReminders = inputs.reminders.filter {
            (it.state == ReminderState.PENDING || it.state == ReminderState.DELIVERING) &&
                Instant.ofEpochMilli(it.triggerAtMs).atZone(zone).toLocalDate() == today
        }
        append("\n## 提醒（今天）\n")
        if (todayReminders.isEmpty()) {
            append("无\n")
        } else {
            todayReminders.forEach { r ->
                val t = Instant.ofEpochMilli(r.triggerAtMs).atZone(zone).format(TIME_FMT)
                append("- ").append(t).append(' ').append(r.title)
                r.body?.takeIf { it.isNotBlank() }?.let { append("：").append(it) }
                append('\n')
            }
        }

        append("\n## 健康\n")
        val h = inputs.health
        if (h == null || (h.stepsYesterday == null && h.sleepLastNightMinutes == null)) {
            append("无\n")
        } else {
            h.stepsYesterday?.let { append("- 昨日步数：").append(it).append(" 步\n") }
            h.sleepLastNightMinutes?.let { append("- 昨晚睡眠：").append(it).append(" 分钟\n") }
        }

        append("\n## 话题后续\n")
        if (inputs.topics.isEmpty()) {
            append("无\n")
        } else {
            inputs.topics.forEach { t ->
                val label = t.topicLabel.trim().ifBlank { "话题" }
                append("- [").append(label).append("] ").append(t.title)
                t.detail?.takeIf { it.isNotBlank() }?.let { append("：").append(it) }
                append('\n')
            }
        }
    }
}

/** 严格解析模型输出；非法 JSON 或缺少 items 数组返回 null（调用方视为失败）。 */
internal object MorningDigestParser {

    const val MAX_ITEMS = 8

    fun parse(raw: String): List<DigestItem>? {
        val body = extractJson(raw) ?: return null
        val obj = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val arr = obj.optJSONArray("items") ?: return null
        val out = ArrayList<DigestItem>()
        for (i in 0 until arr.length()) {
            if (out.size >= MAX_ITEMS) break
            val item = arr.optJSONObject(i) ?: continue
            val title = item.str("title")
            if (title.isBlank()) continue
            out += DigestItem(
                title = title,
                detail = item.str("detail"),
                source = item.str("source"),
                timeHint = item.str("timeHint"),
            )
        }
        return out
    }

    /** Android 的 `optString` 对 JSON `null` 会返回字面量 `"null"`，这里统一按空串处理。 */
    private fun JSONObject.str(key: String): String =
        if (has(key) && !isNull(key)) optString(key).trim() else ""

    private fun extractJson(raw: String): String? {
        var text = raw.trim()
        if (text.isEmpty()) return null
        // 容忍 ```json 围栏：取第一对围栏之间的内容。
        if (text.contains("```")) {
            val fenceStart = text.indexOf("```")
            val afterFence = text.indexOf('\n', fenceStart)
            val fenceEnd = text.lastIndexOf("```")
            if (afterFence >= 0 && fenceEnd > afterFence) {
                text = text.substring(afterFence + 1, fenceEnd).trim()
            }
        }
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return text.substring(start, end + 1)
    }
}

/** 会话消息格式与 partsJson 编码（键是 value）。 */
internal object MorningDigestMessage {

    fun format(dateLabel: String, items: List<DigestItem>): String = buildString {
        append("### 早上好，今天值得留意的事（").append(dateLabel).append("）\n\n")
        items.forEachIndexed { index, item ->
            if (index > 0) append('\n')
            append("- **").append(item.title).append("**")
            if (item.detail.isNotBlank()) append("：").append(item.detail)
            if (item.source.isNotBlank()) append("（来源：").append(sourceLabel(item.source)).append("）")
        }
    }

    fun partsJson(text: String): String =
        JSONArray().put(JSONObject().put("type", "text").put("value", text)).toString()

    private fun sourceLabel(source: String): String = when (source.trim().lowercase(Locale.ROOT)) {
        "sms" -> "短信"
        "calendar" -> "日程"
        "reminder" -> "提醒"
        "health" -> "健康"
        "topic" -> "话题"
        "job" -> "后台任务"
        else -> source
    }
}
