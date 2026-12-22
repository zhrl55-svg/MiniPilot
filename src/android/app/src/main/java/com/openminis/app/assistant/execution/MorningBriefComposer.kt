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
        beforePrefetch: Boolean = false,
    ): String = buildString {
        append("早上好！今天是")
            .append(now.monthValue).append("月").append(now.dayOfMonth).append("日 ")
            .append(weekdayZh(now.dayOfWeek)).append("。")

        val obj = briefJson
            ?.takeIf { it.isNotBlank() }
            ?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (obj == null) {
            append("\n今天的晨报资料还没准备好")
            if (beforePrefetch) append("（预抓任务 07:30 才开始运行）") else append("，稍后再试一次。")
            appendReminders(reminderLines)
            return@buildString
        }

        extractWeather(obj.opt("weather"))?.let { append("\n天气：").append(it).append("。") }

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
            marketSummary(market.opt("a_share"))?.let { append("\nA股：").append(it).append("。") }
            marketSummary(market.opt("us"))?.let { append("\n美股：").append(it).append("。") }
        }

        appendReminders(reminderLines)
    }

    fun shouldStartMusic(isPlaying: Boolean): Boolean = !isPlaying

    private fun StringBuilder.appendNews(label: String, items: List<String>) {
        if (items.isEmpty()) return
        append('\n').append(label).append("：").append(items.joinToString("；")).append("。")
    }

    private fun StringBuilder.appendReminders(reminderLines: List<String>) {
        val lines = reminderLines.map { it.trim() }.filter { it.isNotBlank() }
        if (lines.isEmpty()) return
        append("\n\n今日提醒事项：")
        lines.forEach { append("\n- ").append(it) }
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
        val city = data.optString("city").trim()
        val type = data.optString("type").trim()
        val temp = data.optString("temp").trim()
        if (city.isBlank() && type.isBlank() && temp.isBlank()) return null
        val sb = StringBuilder()
        if (city.isNotBlank()) sb.append(city).append("：")
        if (type.isNotBlank()) sb.append(type).append("，")
        if (temp.isNotBlank()) sb.append(temp).append("°C")
        val high = data.optString("high").trim()
        val low = data.optString("low").trim()
        if (high.isNotBlank() || low.isNotBlank()) {
            val range = listOf(high, low).filter { it.isNotBlank() }.joinToString(" / ")
            sb.append("（").append(range).append("）")
        }
        data.optString("wind").trim().takeIf { it.isNotBlank() }?.let { sb.append("，").append(it) }
        data.optString("quality").trim().takeIf { it.isNotBlank() }?.let { sb.append("，空气").append(it) }
        return sb.toString().trim().takeIf { it.isNotBlank() }
    }

    private fun firstText(obj: JSONObject): String? {
        for (key in listOf("summary", "text", "description", "today", "weather")) {
            val v = obj.optString(key).trim()
            if (v.isNotBlank()) return v
        }
        return null
    }

    private fun titles(value: Any?): List<String> {
        val arr = value as? JSONArray ?: return emptyList()
        val out = ArrayList<String>()
        for (i in 0 until arr.length()) {
            if (out.size >= 3) break
            val title = when (val e = arr.opt(i)) {
                is JSONObject -> e.optString("title").trim().ifBlank { e.optString("name").trim() }
                is String -> e.trim()
                else -> ""
            }
            if (title.isNotBlank()) out += title
        }
        return out
    }

    private fun marketSummary(value: Any?): String? = when (value) {
        is String -> value.trim().takeIf { it.isNotBlank() }
        is JSONArray -> {
            val parts = ArrayList<String>()
            for (i in 0 until value.length()) {
                if (parts.size >= 3) break
                val s = when (val e = value.opt(i)) {
                    is String -> e.trim()
                    is JSONObject -> e.optString("title").trim()
                        .ifBlank { e.optString("name").trim() }
                        .ifBlank { e.optString("summary").trim() }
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
                    is JSONObject -> marketEntry(v) ?: "$key：${v.toString().trim()}"
                    is String -> "$key：${v.trim()}"
                    else -> v.toString().trim()
                }
                if (entry.isNotBlank()) parts += entry
            }
            parts.takeIf { it.isNotEmpty() }?.joinToString("；")
        }
        else -> null
    }

    /** 真实预抓数据：market.a_share/us = {code: {name,price,chg,pct[,time]}}。 */
    private fun marketEntry(obj: JSONObject): String? {
        val name = obj.optString("name").trim()
        if (name.isBlank()) return null
        val priceRaw = obj.optString("price").trim()
        val price = priceRaw.toDoubleOrNull()
            ?.let { String.format(Locale.US, "%.2f", it) } ?: priceRaw
        val pctRaw = obj.optString("pct").trim().ifBlank { obj.optString("chg").trim() }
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
