package com.openminis.app.tools

import android.content.Context
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.Mass
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.offload.HealthManager
import com.openminis.app.offload.health.HealthMetric
import com.openminis.app.offload.health.HealthWriteApproval
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

/**
 * [PLAN-health-connect v2 Step 5] Writes a user-stated health data point
 * into Health Connect, weight only this round (the plan's section 6.3 is
 * explicit the registry is NOT a general write-anything tool).
 *
 * Section 6.1's trigger contract in full: the model calls this ONLY after
 * recognizing an explicit write intent in the user's own words ("record my
 * weight as 70kg"), with the value taken directly from what they said --
 * never a value the model inferred or guessed. [execute] cannot enforce
 * that the model obeyed (there is no way to check "did this number come from
 * the user" after the fact), so the tool description is this prompt's
 * actual enforcement surface; what THIS code enforces is section 6.2's
 * confirmation gate below it: every write still goes through
 * [HealthWriteApproval], which blocks on a once/always/deny card unless an
 * "always" grant for [HealthMetric.WEIGHT] was already recorded. There is no
 * path through this object that writes without going through that check.
 */
object HealthWriteTool {

    const val NAME = "health_write"

    private const val MIN_WEIGHT_KG = 1.0
    private const val MAX_WEIGHT_KG = 500.0

    fun definition(): AgentToolDefinition = AgentToolDefinition(
        name = NAME,
        description = "Record a new health data point into Health Connect. ONLY call this when the user EXPLICITLY asked you to record/log/save it in this conversation " +
            "(e.g. 记录一下体重70公斤, \"log my weight as 70kg\", \"save today's weight: 154 lbs\"). " +
            "NEVER call this for a number you inferred, estimated, or read elsewhere -- the metric and value must come directly from the user's own words. " +
            "Before the FIRST write in this conversation the user sees a confirmation card and can choose to approve just this once or approve this kind of write going forward; " +
            "a denial or timeout means nothing was written -- report that to the user plainly, do not retry. " +
            "Currently supports only weight (kilograms); convert from other units yourself (e.g. lbs ÷ 2.20462) and say the original unit back to the user in your reply.",
        parameters = mapOf(
            "tool_title" to AgentToolParam("string", "A concise 5-10 word summary of what this tool call does, shown to the user (e.g. 'Log weight 70kg'). Use the same language as the user."),
            "metric" to AgentToolParam(
                "string",
                "Which metric to write. Only 'weight' is supported this round.",
                enumValues = listOf("weight"),
            ),
            "value_kg" to AgentToolParam(
                "number",
                "The value in kilograms, exactly as stated by the user (convert yourself if they used another unit, e.g. lbs or jin).",
            ),
        ),
        required = listOf("tool_title", "metric", "value_kg"),
        propertyOrdering = listOf("tool_title", "metric", "value_kg"),
    )

    /**
     * Suspend -- blocks on the confirmation card (Dispatchers.Default inside
     * [HealthWriteApproval]/[com.openminis.app.agent.userask.UserAskCenter]),
     * so the caller must NOT wrap this in Dispatchers.IO the way read-only
     * tools are (that would just add an extra thread hop around the same
     * suspend wait, same as how Guard.requestApproval is called directly in
     * ChatViewModel).
     */
    suspend fun execute(
        context: Context,
        argsJson: String,
        sessionId: String,
        toolCallId: String,
    ): ToolExecutionResult {
        val args = runCatching { JSONObject(argsJson) }.getOrNull()
            ?: return ToolExecutionResult("参数不是合法 JSON", false)
        val metricName = args.optString("metric", "").trim()
        if (metricName != "weight") {
            return ToolExecutionResult(
                "目前只支持写入体重（weight），收到：$metricName",
                false,
            )
        }
        val valueKg = args.optDouble("value_kg", Double.NaN)
        if (valueKg.isNaN() || valueKg < MIN_WEIGHT_KG || valueKg > MAX_WEIGHT_KG) {
            return ToolExecutionResult(
                "体重数值不合法（应在 $MIN_WEIGHT_KG–$MAX_WEIGHT_KG kg 之间）：${args.opt("value_kg")}",
                false,
            )
        }

        if (!HealthManager.isAvailable(context)) {
            return ToolExecutionResult("Health Connect " + HealthManager.status(context), false)
        }

        val summary = "体重 ${formatKg(valueKg)} kg"
        val decision = HealthWriteApproval.checkAndMaybeConfirm(
            context = context,
            metric = HealthMetric.WEIGHT,
            summary = summary,
            sessionId = sessionId,
            toolCallId = toolCallId,
        )
        if (!decision.approved) {
            val message = when (decision.choice) {
                HealthWriteApproval.Choice.TIMED_OUT ->
                    "用户没有在规定时间内确认，$summary 未写入。"
                else -> "用户拒绝了这次写入，$summary 未写入。"
            }
            return ToolExecutionResult(message, false)
        }

        val client = HealthManager.client(context)
            ?: return ToolExecutionResult("Health Connect 不可用，写入失败。", false)
        return try {
            val now = Instant.now()
            val record = WeightRecord(
                weight = Mass.kilograms(valueKg),
                time = now,
                zoneOffset = ZoneId.systemDefault().rules.getOffset(now),
                // Verified against connect-client 1.1.0-alpha12 (the newest
                // release whose AAR metadata still allows this module's AGP
                // 8.7.3): Metadata.manualEntry() exists and maps to
                // RECORDING_METHOD_MANUAL_ENTRY, required for manually
                // entered records.
                metadata = Metadata.manualEntry(),
            )
            client.insertRecords(listOf(record))
            ToolExecutionResult(
                "已将 $summary 写入 Health Connect。",
                true,
                spokenSummary = "已记录$summary。",
            )
        } catch (t: Throwable) {
            ToolExecutionResult("写入失败：${t.message}", false)
        }
    }

    private fun formatKg(value: Double): String = String.format(Locale.US, "%.1f", value)
}
