package com.openminis.app.proactive

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate

/**
 * 晨间总结的本机状态：开关、上次成功日期/时间截点、当天尝试次数、
 * 专用会话 id 与最近 7 天的提醒事项。
 *
 * 只持久化模型产出的 [DigestItem]；短信原文与通知正文从不写入这里。
 */
object MorningDigestStore {

    const val PREFS = "morning_digest_prefs"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_LAST_DATE = "last_digest_date"
    private const val KEY_LAST_CUTOFF = "last_cutoff_ms"
    private const val KEY_ATTEMPTS_DATE = "attempts_date"
    private const val KEY_ATTEMPTS_COUNT = "attempts_count"
    private const val KEY_SESSION_ID = "session_id"
    private const val ITEMS_PREFIX = "items_"
    private const val KEEP_DAYS = 7

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean =
        runCatching { prefs(context).getBoolean(KEY_ENABLED, true) }.getOrDefault(true)

    fun setEnabled(context: Context, enabled: Boolean) {
        runCatching { prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply() }
    }

    fun lastDigestDate(context: Context): String? =
        runCatching { prefs(context).getString(KEY_LAST_DATE, null) }.getOrNull()

    fun lastCutoffMs(context: Context): Long =
        runCatching { prefs(context).getLong(KEY_LAST_CUTOFF, 0L) }.getOrDefault(0L)

    fun attemptsToday(context: Context, dateKey: String): Int = runCatching {
        val p = prefs(context)
        if (p.getString(KEY_ATTEMPTS_DATE, null) == dateKey) p.getInt(KEY_ATTEMPTS_COUNT, 0) else 0
    }.getOrDefault(0)

    fun recordAttempt(context: Context, dateKey: String): Int {
        val next = attemptsToday(context, dateKey) + 1
        runCatching {
            prefs(context).edit()
                .putString(KEY_ATTEMPTS_DATE, dateKey)
                .putInt(KEY_ATTEMPTS_COUNT, next)
                .apply()
        }
        return next
    }

    fun markDone(context: Context, dateKey: String, cutoffMs: Long) {
        runCatching {
            prefs(context).edit()
                .putString(KEY_LAST_DATE, dateKey)
                .putLong(KEY_LAST_CUTOFF, cutoffMs)
                .putString(KEY_ATTEMPTS_DATE, dateKey)
                .putInt(KEY_ATTEMPTS_COUNT, 0)
                .apply()
        }
    }

    fun sessionId(context: Context): String? =
        runCatching { prefs(context).getString(KEY_SESSION_ID, null) }.getOrNull()

    fun saveSessionId(context: Context, sessionId: String) {
        runCatching { prefs(context).edit().putString(KEY_SESSION_ID, sessionId).apply() }
    }

    fun loadItems(context: Context, dateKey: String): List<DigestItem> =
        runCatching { decodeItems(prefs(context).getString(ITEMS_PREFIX + dateKey, "").orEmpty()) }
            .getOrDefault(emptyList())

    fun saveItems(context: Context, dateKey: String, items: List<DigestItem>) {
        runCatching {
            val p = prefs(context)
            val existing = p.all.keys
                .filter { it.startsWith(ITEMS_PREFIX) }
                .mapTo(hashSetOf()) { it.removePrefix(ITEMS_PREFIX) }
            val keep = pruneDates(existing + dateKey, dateKey)
            val editor = p.edit()
            existing.filter { it !in keep }.forEach { editor.remove(ITEMS_PREFIX + it) }
            editor.putString(ITEMS_PREFIX + dateKey, encodeItems(items))
            editor.apply()
        }
    }

    internal fun encodeItems(items: List<DigestItem>): String {
        val arr = JSONArray()
        items.forEach { item ->
            arr.put(
                JSONObject()
                    .put("title", item.title)
                    .put("detail", item.detail)
                    .put("source", item.source)
                    .put("timeHint", item.timeHint),
            )
        }
        return arr.toString()
    }

    internal fun decodeItems(raw: String): List<DigestItem> {
        if (raw.isBlank()) return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<DigestItem>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val title = obj.optString("title").trim()
            if (title.isBlank()) continue
            out += DigestItem(
                title = title,
                detail = obj.optString("detail"),
                source = obj.optString("source"),
                timeHint = obj.optString("timeHint"),
            )
        }
        return out
    }

    internal fun pruneDates(dates: Set<String>, today: String, keepDays: Int = KEEP_DAYS): Set<String> {
        val todayDate = runCatching { LocalDate.parse(today) }.getOrNull() ?: return emptySet()
        val earliest = todayDate.minusDays((keepDays - 1).coerceAtLeast(0).toLong())
        return dates.filterTo(hashSetOf()) { raw ->
            val date = runCatching { LocalDate.parse(raw) }.getOrNull() ?: return@filterTo false
            !date.isBefore(earliest) && !date.isAfter(todayDate)
        }
    }
}
