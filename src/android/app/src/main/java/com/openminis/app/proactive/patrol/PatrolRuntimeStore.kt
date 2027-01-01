package com.openminis.app.proactive.patrol

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * 「主动巡检」运行时状态：上次何时跑、结论是什么、为什么没说、规则来源、
 * 下次何时跑。持久化到 SharedPreferences，进程重启后顶部状态仍可见。
 */
data class PatrolRuntime(
    val lastRunAtMs: Long = 0L,
    val lastSource: String = "",
    val lastDecision: String = "",        // reported | silent | error | disabled | ""
    val lastConclusion: String = "",      // 首行结论，或静默时的那一行
    val lastReason: String = "",          // 本次为什么说 / 为什么没说
    val lastReportText: String = "",
    val lastReportLines: Int = 0,
    val lastReportAtMs: Long = 0L,
    val lastDigestBytes: Int = 0,
    val lastDigestText: String = "",
    val lastRulesPath: String = "",
    val lastRulesSha: String = "",
    val lastRulesChars: Int = 0,
    val lastRulesFromFile: Boolean = false,
    val lastReadonlyCount: Int = 0,
    val lastError: String = "",
    val nextDueAtMs: Long = 0L,
    val enabled: Boolean = true,
    val runCount: Int = 0,
)

object PatrolRuntimeStore {

    private const val PREFS = "proactive_patrol_runtime"
    private const val MAX_DIGEST_KEEP = 6000

    private val _state = MutableStateFlow(PatrolRuntime())
    val state: StateFlow<PatrolRuntime> = _state

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun refresh(context: Context) {
        val p = prefs(context)
        _state.value = PatrolRuntime(
            lastRunAtMs = p.getLong("last_run_at", 0L),
            lastSource = p.getString("last_source", "").orEmpty(),
            lastDecision = p.getString("last_decision", "").orEmpty(),
            lastConclusion = p.getString("last_conclusion", "").orEmpty(),
            lastReason = p.getString("last_reason", "").orEmpty(),
            lastReportText = p.getString("last_report_text", "").orEmpty(),
            lastReportLines = p.getInt("last_report_lines", 0),
            lastReportAtMs = p.getLong("last_report_at", 0L),
            lastDigestBytes = p.getInt("last_digest_bytes", 0),
            lastDigestText = p.getString("last_digest_text", "").orEmpty(),
            lastRulesPath = p.getString("last_rules_path", "").orEmpty(),
            lastRulesSha = p.getString("last_rules_sha", "").orEmpty(),
            lastRulesChars = p.getInt("last_rules_chars", 0),
            lastRulesFromFile = p.getBoolean("last_rules_from_file", false),
            lastReadonlyCount = p.getInt("last_readonly_count", 0),
            lastError = p.getString("last_error", "").orEmpty(),
            nextDueAtMs = p.getLong("next_due_at", 0L),
            enabled = p.getBoolean("enabled", true),
            runCount = p.getInt("run_count", 0),
        )
    }

    fun save(context: Context, value: PatrolRuntime) {
        _state.value = value
        runCatching {
            prefs(context).edit()
                .putLong("last_run_at", value.lastRunAtMs)
                .putString("last_source", value.lastSource)
                .putString("last_decision", value.lastDecision)
                .putString("last_conclusion", value.lastConclusion)
                .putString("last_reason", value.lastReason)
                .putString("last_report_text", value.lastReportText)
                .putInt("last_report_lines", value.lastReportLines)
                .putLong("last_report_at", value.lastReportAtMs)
                .putInt("last_digest_bytes", value.lastDigestBytes)
                .putString("last_digest_text", value.lastDigestText.take(MAX_DIGEST_KEEP))
                .putString("last_rules_path", value.lastRulesPath)
                .putString("last_rules_sha", value.lastRulesSha)
                .putInt("last_rules_chars", value.lastRulesChars)
                .putBoolean("last_rules_from_file", value.lastRulesFromFile)
                .putInt("last_readonly_count", value.lastReadonlyCount)
                .putString("last_error", value.lastError)
                .putLong("next_due_at", value.nextDueAtMs)
                .putBoolean("enabled", value.enabled)
                .putInt("run_count", value.runCount)
                .apply()
        }
    }

    fun current(context: Context): PatrolRuntime {
        refresh(context)
        return _state.value
    }

    fun updateSchedule(context: Context, enabled: Boolean, nextDueAtMs: Long) {
        val cur = _state.value
        if (cur.enabled == enabled && cur.nextDueAtMs == nextDueAtMs && cur.lastRunAtMs != 0L) return
        save(context, cur.copy(enabled = enabled, nextDueAtMs = nextDueAtMs))
    }
}
