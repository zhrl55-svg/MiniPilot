package com.openminis.app.tools

import android.content.Context
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.offload.HealthManager
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * [PLAN-health-connect v2 Step 4] On-demand heart rate / blood oxygen /
 * weight lookup via Health Connect.
 *
 * Deliberately NOT part of the standing device-context block that steps and
 * sleep go into (see ContextAssembler/HealthContextCache) -- the plan's
 * section 7 is explicit that most turns never need these three, so they are
 * a tool the model calls when it decides it's relevant (the user mentions
 * feeling short of breath, asks "what's my heart rate", etc.), not a line
 * that rides along on every request.
 *
 * Read-only. Writing is a separate, explicitly-confirmed tool (HealthWriteTool,
 * Step 5) -- this tool never writes anything, by construction (it has no
 * write code path at all, not just a guard that happens to be off).
 */
object HealthQueryTool {

    const val NAME = "health_query"

    const val UNAVAILABLE_MESSAGE_PREFIX = "Health Connect "

    fun definition(): AgentToolDefinition = AgentToolDefinition(
        name = NAME,
        description = "Look up the user's most recent heart rate, blood oxygen (SpO2), or body weight from Health Connect. " +
            "Use this when the conversation gives a concrete reason to check — e.g. the user mentions feeling out of breath, " +
            "dizzy, or asks directly \"what's my heart rate\" / \"what's my weight\" — not on every turn. " +
            "This tool only reads data; it can give lifestyle suggestions (e.g. \"your heart rate looks a bit high, consider sitting down to rest\") " +
            "but must NEVER present the result as a medical diagnosis (e.g. never say \"you may have arrhythmia\" or \"you may have hypoxemia\"). " +
            "Requires the user to have granted the matching Health Connect read permission; if not granted, the result explains that plainly " +
            "instead of failing silently.",
        parameters = mapOf(
            "tool_title" to AgentToolParam("string", "A concise 5-10 word summary of what this tool call does, shown to the user. Use the same language as the user."),
            "metric" to AgentToolParam(
                "string",
                "Which metric to look up.",
                enumValues = listOf("heart_rate", "blood_oxygen", "weight"),
            ),
        ),
        required = listOf("tool_title", "metric"),
        propertyOrdering = listOf("tool_title", "metric"),
    )

    /** Suspend — the caller runs it on an IO dispatcher (Health Connect IPC + disk). */
    suspend fun execute(context: Context, argsJson: String): ToolExecutionResult {
        val args = runCatching { JSONObject(argsJson) }.getOrNull()
            ?: return ToolExecutionResult("参数不是合法 JSON", false)
        val metric = args.optString("metric", "").trim()

        if (!HealthManager.isAvailable(context)) {
            return ToolExecutionResult(UNAVAILABLE_MESSAGE_PREFIX + HealthManager.status(context), false)
        }

        return when (metric) {
            "heart_rate" -> {
                val reading = HealthManager.readLatestHeartRate(context)
                    ?: return noData("心率", "android.permission.health.READ_HEART_RATE")
                ToolExecutionResult(
                    "最近一次心率：${reading.beatsPerMinute} bpm，记录于 ${formatTime(reading.time)}。",
                    true,
                )
            }
            "blood_oxygen" -> {
                val reading = HealthManager.readLatestBloodOxygen(context)
                    ?: return noData("血氧", "android.permission.health.READ_OXYGEN_SATURATION")
                ToolExecutionResult(
                    "最近一次血氧饱和度：${formatPercent(reading.percent)}%，记录于 ${formatTime(reading.time)}。",
                    true,
                )
            }
            "weight" -> {
                val reading = HealthManager.readLatestWeight(context)
                    ?: return noData("体重", "android.permission.health.READ_WEIGHT")
                ToolExecutionResult(
                    "最近一次体重：${formatWeight(reading.kilograms)} kg，记录于 ${formatTime(reading.time)}。",
                    true,
                )
            }
            else -> ToolExecutionResult(
                "未知的 metric：$metric（支持 heart_rate / blood_oxygen / weight）",
                false,
            )
        }
    }

    private fun noData(label: String, permission: String): ToolExecutionResult = ToolExecutionResult(
        "没有找到${label}数据。可能是还没有记录，也可能是还未在 Health Connect " +
            "里授权读取权限（$permission）。请在 Health Connect 应用里检查授权。",
        false,
    )

    private fun formatTime(instant: Instant, zone: ZoneId = ZoneId.systemDefault()): String =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(zone).format(instant)

    /** One decimal place, e.g. `98.5` -- matches how Health Connect's own UI shows SpO2. */
    private fun formatPercent(value: Double): String = "%.1f".format(value)

    /** One decimal place, e.g. `70.2` kg. */
    private fun formatWeight(kilograms: Double): String = "%.1f".format(kilograms)
}
