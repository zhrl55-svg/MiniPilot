package com.openminis.app.assistant.execution

import org.json.JSONArray
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.LocalDateTime
import java.util.Locale

/**
 * 把 07:30 预抓的晨报 JSON 拼成播报文本（纯函数，可单测）。
 * 现有云端晨报只有日期、天气、新闻、行情；这里再附加今天的提醒事项。
 * 文件缺失或字段类型不符时静默降级，不抛异常。
 */
internal object MorningBriefComposer {

    fun compose(
        briefJson: String?,
        reminderLines: List<String>,
        now: LocalDateTime,
    ): String = buildString {
        append("早上好，今天是")
            .append(now.monthValue).append("月").append(now.dayOfMonth).append("日 ")
            .append(weekdayZh(now.dayOfWeek)).append("。")

        val obj = briefJson
            ?.takeIf { it.isNotBlank() }
            ?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (obj == null) {
            append("\n今天的晨报资料暂时没取到，稍后再试一次。")
            appendReminders(reminderLines)
            return@buildString
        }

        extractWeather(obj.opt("weather"))?.let { append("\n天气：").append(sanitizeInline(it)).append("。") }

        // 提醒事项紧跟日期/天气：播报稿有 800 字上限，放末尾会被新闻/行情挤掉。
        appendReminders(reminderLines)

        val news = obj.optJSONObject("news")
        if (news != null) {
            val domestic = ArrayList<String>()
            val international = ArrayList<String>()
            val finance = ArrayList<String>()
            news.keys().forEach { rawKey ->
                val key = rawKey.lowercase()
                val titles = titles(news.opt(rawKey))
                when {
                    key.contains("国内") || key.contains("domestic") -> domestic += titles
                    key.contains("国际") || key.contains("intl") ||
                        key.contains("international") || key.contains("world") -> international += titles
                    key.contains("财经") || key.contains("finance") || key.contains("economy") -> finance += titles
                }
            }
            appendNews("国内新闻", domestic)
            appendNews("国际新闻", international)
            appendNews("财经新闻", finance)
        }

        val market = obj.optJSONObject("market")
        if (market != null) {
            marketSummary(market.opt("a_share"))?.let { append("\nA股：").append(sanitizeInline(it)).append("。") }
            marketSummary(market.opt("us"))?.let { append("\n美股：").append(sanitizeInline(it)).append("。") }
        }
    }

    const val VOLUME_PERCENT: Int = 86
    const val MUSIC_KIND: String = "genre"
    const val MUSIC_QUERY: String = "轻音乐"

    fun shouldStartMusic(isPlaying: Boolean): Boolean = musicRequest(isPlaying) != null

    /** 晨报音乐策略：未在播放音乐时才播放「轻音乐」流派歌单，正在播放时不打断。 */
    fun musicRequest(isPlaying: Boolean): Pair<String, String>? =
        if (isPlaying) null else MUSIC_KIND to MUSIC_QUERY

    /** 把动态文本里的句末标点与换行折成类内停顿符，保证 TTS 只在类末切句。 */
    internal fun sanitizeInline(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (i in raw.indices) {
            val ch = raw[i]
            if (ch == '。' || ch == '！' || ch == '？' || ch == '!' || ch == '?' || ch == '\n' || ch == '\r') {
                sb.append('，')
            } else if (ch == '.' && !(i > 0 && i + 1 < raw.length && raw[i - 1].isDigit() && raw[i + 1].isDigit())) {
                // 非数字间的小数点（如 U.S. / 句末点）直接删除
            } else {
                sb.append(ch)
            }
        }
        return sb.toString().replace(Regex("，{2,}"), "，").trim('，', ' ', '　')
    }

    private fun StringBuilder.appendNews(label: String, items: List<String>) {
        if (items.isEmpty()) return
        append('\n').append(label).append("：").append(items.joinToString("；")).append("。")
    }

    /** TTS 按句号/换行切句（每句一次合成），类内不能出现句号/换行，否则 minimax 播报停顿过长。 */
    private fun StringBuilder.appendReminders(reminderLines: List<String>) {
        val lines = reminderLines
            .map { sanitizeInline(it.trim()).trimEnd('；', ';') }
            .filter { it.isNotBlank() }
        if (lines.isEmpty()) return
        append("\n今日提醒事项：").append(lines.joinToString("；")).append("。")
    }

    private fun weekdayZh(day: DayOfWeek): String = when (day) {
        DayOfWeek.MONDAY -> "星期一"
        DayOfWeek.TUESDAY -> "星期二"
        DayOfWeek.WEDNESDAY -> "星期三"
        DayOfWeek.THURSDAY -> "星期四"
        DayOfWeek.FRIDAY -> "星期五"
        DayOfWeek.SATURDAY -> "星期六"
        DayOfWeek.SUNDAY -> "星期日"
    }

    /** Android 的 `optString` 对 JSON `null` 会返回字面量 `"null"`，这里统一按空串处理。 */
    private fun JSONObject.str(key: String): String =
        if (has(key) && !isNull(key)) optString(key).trim() else ""

    private fun extractWeather(value: Any?): String? = when (value) {
        is String -> value.trim().takeIf { it.isNotBlank() }
        is JSONObject -> {
            val data = value.opt("data")
            when (data) {
                is String -> data.trim().takeIf { it.isNotBlank() }
                is JSONObject -> weatherFromData(data) ?: firstText(data)
                else -> firstText(value)
            }
        }
        else -> null
    }

    /** 真实预抓数据：weather.data = {city,temp,humidity,quality,type,high,low,wind}。 */
    private fun weatherFromData(data: JSONObject): String? {
        val city = data.str("city").trim()
        val type = data.str("type").trim()
        val temp = data.str("temp").trim()
        if (city.isBlank() && type.isBlank() && temp.isBlank()) return null
        val sb = StringBuilder()
        if (city.isNotBlank()) sb.append(city).append("：")
        if (type.isNotBlank()) sb.append(type).append("，")
        if (temp.isNotBlank()) sb.append(temp).append("°C")
        val high = data.str("high").trim()
        val low = data.str("low").trim()
        if (high.isNotBlank() || low.isNotBlank()) {
            val range = listOf(high, low).filter { it.isNotBlank() }.joinToString(" / ")
            sb.append("（").append(range).append("）")
        }
        data.str("wind").trim().takeIf { it.isNotBlank() }?.let { sb.append("，").append(it) }
        data.str("quality").trim().takeIf { it.isNotBlank() }?.let { sb.append("，空气").append(it) }
        return sb.toString().trim().takeIf { it.isNotBlank() }
    }

    private fun firstText(obj: JSONObject): String? {
        for (key in listOf("summary", "text", "description", "today", "weather")) {
            val v = obj.str(key)
            if (v.isNotBlank()) return sanitizeInline(v)
        }
        return null
    }

    private fun titles(value: Any?): List<String> {
        val arr = value as? JSONArray ?: return emptyList()
        val out = ArrayList<String>()
        for (i in 0 until arr.length()) {
            if (out.size >= 3) break
            val title = when (val e = arr.opt(i)) {
                is JSONObject -> e.str("title").trim().ifBlank { e.str("name").trim() }
                is String -> e.trim()
                else -> ""
            }
            if (title.isNotBlank()) out += sanitizeInline(title)
        }
        return out
    }

    private fun marketSummary(value: Any?): String? = when (value) {
        is String -> sanitizeInline(value.trim()).takeIf { it.isNotBlank() }
        is JSONArray -> {
            val parts = ArrayList<String>()
            for (i in 0 until value.length()) {
                if (parts.size >= 3) break
                val s = when (val e = value.opt(i)) {
                    is String -> sanitizeInline(e.trim())
                    is JSONObject -> sanitizeInline(
                        e.str("title").trim()
                            .ifBlank { e.str("name").trim() }
                            .ifBlank { e.str("summary").trim() },
                    )
                    else -> ""
                }
                if (s.isNotBlank()) parts += s
            }
            parts.takeIf { it.isNotEmpty() }?.joinToString("；")
        }
        is JSONObject -> {
            val parts = ArrayList<String>()
            val keys = value.keys()
            while (keys.hasNext() && parts.size < 4) {
                val key = keys.next()
                val v = value.opt(key)
                if (v == null || v == JSONObject.NULL) continue
                val entry = when (v) {
                    is JSONObject -> marketEntry(v)
                    is String -> "$key：${sanitizeInline(v.trim())}"
                    else -> v.toString().trim()
                } ?: continue
                if (entry.isNotBlank()) parts += entry
            }
            parts.takeIf { it.isNotEmpty() }?.joinToString("；")
        }
        else -> null
    }

    /** 真实预抓数据：market.a_share/us = {code: {name,price,chg,pct[,time]}}。 */
    private fun marketEntry(obj: JSONObject): String? {
        val name = sanitizeInline(obj.str("name"))
        if (name.isBlank()) return null
        val priceRaw = obj.str("price")
        val price = priceRaw.toDoubleOrNull()
            ?.let { String.format(Locale.US, "%.2f", it) } ?: priceRaw
        val pctRaw = obj.str("pct").ifBlank { obj.str("chg") }
        val pct = pctRaw.toDoubleOrNull()?.let {
            val sign = if (it >= 0) "+" else ""
            "$sign${String.format(Locale.US, "%.2f", it)}%"
        } ?: pctRaw
        return buildString {
            append(name)
            if (price.isNotBlank()) append(' ').append(price)
            if (pct.isNotBlank()) append("（").append(pct).append("）")
        }
    }
}
