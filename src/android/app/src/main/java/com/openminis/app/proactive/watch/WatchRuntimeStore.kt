package com.openminis.app.proactive.watch

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * 「关注检查」的运行时状态快照，给顶部状态行 / 详情弹窗读取，并持久化到
 * SharedPreferences 以便进程重启后仍能显示上次检查结果。
 */
data class WatchRuntime(
    val lastRunAtMs: Long = 0L,
    val lastSource: String = "",
    val lastChecked: Int = 0,
    val lastChanged: Int = 0,
    val lastErrors: Int = 0,
    val lastSkipped: Int = 0,
    val activeItems: Int = 0,
    val nextDueAtMs: Long = 0L,
    val lastSummary: String = "",
)

object WatchRuntimeStore {

    private const val PREFS = "proactive_watch_runtime"
    private const val K_LAST_RUN = "last_run_at"
    private const val K_SOURCE = "last_source"
    private const val K_CHECKED = "last_checked"
    private const val K_CHANGED = "last_changed"
    private const val K_ERRORS = "last_errors"
    private const val K_SKIPPED = "last_skipped"
    private const val K_ACTIVE = "active_items"
    private const val K_NEXT_DUE = "next_due_at"
    private const val K_SUMMARY = "last_summary"

    private val _state = MutableStateFlow(WatchRuntime())
    val state: StateFlow<WatchRuntime> = _state

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 进程内第一次读状态时调用：从磁盘恢复。 */
    fun refresh(context: Context) {
        val p = prefs(context)
        _state.value = WatchRuntime(
            lastRunAtMs = p.getLong(K_LAST_RUN, 0L),
            lastSource = p.getString(K_SOURCE, "").orEmpty(),
            lastChecked = p.getInt(K_CHECKED, 0),
            lastChanged = p.getInt(K_CHANGED, 0),
            lastErrors = p.getInt(K_ERRORS, 0),
            lastSkipped = p.getInt(K_SKIPPED, 0),
            activeItems = p.getInt(K_ACTIVE, 0),
            nextDueAtMs = p.getLong(K_NEXT_DUE, 0L),
            lastSummary = p.getString(K_SUMMARY, "").orEmpty(),
        )
    }

    fun record(
        context: Context,
        nowMs: Long,
        source: String,
        checked: Int,
        changed: Int,
        errors: Int,
        skipped: Int,
        activeItems: Int,
        nextDueAtMs: Long,
        summary: String,
    ) {
        val value = WatchRuntime(
            lastRunAtMs = nowMs,
            lastSource = source,
            lastChecked = checked,
            lastChanged = changed,
            lastErrors = errors,
            lastSkipped = skipped,
            activeItems = activeItems,
            nextDueAtMs = nextDueAtMs,
            lastSummary = summary,
        )
        _state.value = value
        runCatching {
            prefs(context).edit()
                .putLong(K_LAST_RUN, value.lastRunAtMs)
                .putString(K_SOURCE, value.lastSource)
                .putInt(K_CHECKED, value.lastChecked)
                .putInt(K_CHANGED, value.lastChanged)
                .putInt(K_ERRORS, value.lastErrors)
                .putInt(K_SKIPPED, value.lastSkipped)
                .putInt(K_ACTIVE, value.activeItems)
                .putLong(K_NEXT_DUE, value.nextDueAtMs)
                .putString(K_SUMMARY, value.lastSummary)
                .apply()
        }
    }

    /** 仅更新下次到期时间（例如清单变化后重排闹钟），不动上次结果。 */
    fun updateSchedule(context: Context, activeItems: Int, nextDueAtMs: Long) {
        val cur = _state.value
        if (cur.activeItems == activeItems && cur.nextDueAtMs == nextDueAtMs && cur.lastRunAtMs != 0L) return
        val next = cur.copy(activeItems = activeItems, nextDueAtMs = nextDueAtMs)
        _state.value = next
        runCatching {
            prefs(context).edit()
                .putInt(K_ACTIVE, activeItems)
                .putLong(K_NEXT_DUE, nextDueAtMs)
                .apply()
        }
    }
}
