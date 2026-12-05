package com.openminis.app.pocketagent

import android.content.Context
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.tools.ToolExecutionResult

/**
 * [P1-1/P1-2 pocket_capability] Tool entry point for the governed 12306
 * seat-availability query.
 *
 * This object is deliberately thin: it owns the schema the model sees and
 * forwards execution to [PocketAgentRuntime.execute], which walks the
 * fail-closed pipeline (parameter parse → contract → execution-surface
 * precheck → Authorizer → proxy gate → station table → DECISION audit →
 * station-pair BrowserRun → TRACE audit → format). There is no second data
 * path here and no HTTP implementation: when the executor is unavailable the
 * runtime refuses instead of falling back.
 *
 * [LEGACY_ALIAS] is a dispatch-only alias. The on-device router, slot
 * extractor and speech labels still match the historical `train_12306`
 * capability id, so the dispatcher keeps accepting that name and routes it
 * here; the tool table advertises only [NAME].
 */
object PocketCapabilityTool {

    const val NAME = "pocket_capability"

    /** Historical name kept for dispatch only; never advertised to the model. */
    const val LEGACY_ALIAS = "train_12306"

    fun definition(): AgentToolDefinition = AgentToolDefinition(
        name = NAME,
        description = "Query China Railway 12306 seat availability for one journey and date. " +
            "Stations must be Chinese station or city names (e.g. 北京南, 上海虹桥). " +
            "Returns remaining seats per class. Read-only: it does not book or hold tickets. " +
            "This is the authoritative answer for the whole journey list; do not re-query the " +
            "ticket page with browser_use to verify it. The contract exposes no departure/arrival " +
            "times — if the user asks for a time window, say the data does not carry times instead " +
            "of browsing.",
        parameters = mapOf(
            "tool_title" to AgentToolParam("string", "A concise 5-10 word summary of what this tool call does, shown to the user. Use the same language as the user."),
            "from" to AgentToolParam("string", "Departure station or city, e.g. \"北京南\" or \"北京\"."),
            "to" to AgentToolParam("string", "Arrival station or city, e.g. \"上海虹桥\" or \"上海\"."),
            "date" to AgentToolParam("string", "Travel date in YYYY-MM-DD. Defaults to today (Asia/Shanghai)."),
            "max_results" to AgentToolParam("integer", "Maximum trains to list (default 8, max 20)."),
            "only_available" to AgentToolParam("boolean", "When true, keep only trains that still have at least one seat class on sale."),
            "time_range" to AgentToolParam(
                "string",
                "Departure-time window like \"12:00-18:00\". NOTE: the current contract has no " +
                    "departure-time column, so this is echoed back as unsupported rather than filtering.",
            ),
        ),
        required = listOf("tool_title", "from", "to"),
        propertyOrdering = listOf(
            "tool_title", "from", "to", "date", "max_results", "only_available", "time_range",
        ),
    )

    /**
     * Runs one query through the governed runtime. [sessionId] is the chat
     * session id recorded in the audit trail; it may be null for callers that
     * have no session.
     *
     * No parameter validation happens here on purpose: the runtime owns the
     * ordered gate pipeline, and a second check in front of it could only
     * produce a wording the error table does not define.
     */
    suspend fun execute(
        context: Context,
        argsJson: String,
        sessionId: String?,
    ): ToolExecutionResult = PocketAgentRuntime.execute(context, argsJson, sessionId)
}
