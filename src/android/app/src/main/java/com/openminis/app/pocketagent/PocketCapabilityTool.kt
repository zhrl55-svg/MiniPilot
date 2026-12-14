package com.openminis.app.pocketagent

import android.content.Context
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.tools.ToolExecutionResult

/**
 * [P1-1/P1-2 pocket_capability] Tool entry point for the governed capability
 * runtime. The model sees one tool with an optional `contract_id`:
 *  - omitted together with the historical `from`/`to` slots: legacy 12306
 *    dispatch, unchanged behaviour;
 *  - present: an exact contract id from [PocketCapabilitySelector.ADVERTISED],
 *    with an optional `capability` and a `params` object for that capability.
 *
 * This object is deliberately thin: it owns the schema the model sees and
 * forwards execution to [PocketAgentRuntime.execute], which walks the
 * fail-closed pipeline (parameter parse → contract → execution-surface
 * precheck → Authorizer → proxy gate → engine → DECISION audit → TRACE audit →
 * assertion audit → format). There is no second data path here and no direct
 * HTTP implementation: when the executor is unavailable the runtime refuses
 * instead of falling back. An unregistered, unsigned or unknown contract is
 * likewise refused, never answered by 12306.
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

    private const val CONTRACT_ID_DESCRIPTION =
        "Contract id for a non-12306 capability. Use one of the ids listed in the description " +
            "below. Omit it only for 12306 queries that use the top-level from/to slots."
    private const val CAPABILITY_DESCRIPTION =
        "Capability name inside the contract. Optional when the contract declares exactly " +
            "one read/query capability; use the exact name listed in the description."
    private const val PARAMS_DESCRIPTION =
        "JSON object of capability parameters (a JSON string is also accepted). " +
            "Use only the parameters listed for the chosen capability. " +
            "12306 uses top-level from/to/date slots instead and must not set this field."
    private const val MAX_RESULTS_DESCRIPTION =
        "Maximum rows to return (default ${PocketCapabilitySelector.DEFAULT_MAX_RESULTS}, " +
            "max ${PocketCapabilitySelector.MAX_RESULTS}). Applies to every capability."

    /**
     * The advertised table is [PocketCapabilitySelector.ADVERTISED]; building
     * this description from it keeps the model-facing capability list from
     * drifting away from the selector's own advertisement.
     */
    private val DESCRIPTION: String = buildString {
        append("Pocket capabilities: read/query run directly; fill/trade capabilities are writes ")
        append("and stop for the user's confirmation before touching the target app. ")
        append("Omit contract_id for 12306 train queries; ")
        append("otherwise set contract_id (and capability when the contract has more than one ")
        append("capability) plus params. ")
        // 示例值只能是形状。以前写的是真实实体（product_query="百事可乐 330ml"），
        // 模型会把示例当答案抄，于是"参数全对"其实是自己造出来的命中率 ——
        // 换成另一个商品就露馅。
        append("Parameter values must be taken from the user's own words: ")
        append("the shapes below show format only, never reuse a sample as the request. ")
        append("Available capabilities, by area:\n")
        // 分组不是为了好看。20 条时模型能扫完；200 条时它会在相似条目之间
        // 蒙一个。先按领域收窄，比把描述写得更长有效。
        val areas = listOf("交通", "购物", "内容", "数据") +
            PocketCapabilitySelector.ADVERTISED.map { it.area }.distinct()
                .filter { it !in setOf("交通", "购物", "内容", "数据") }
        areas.forEach { area ->
            val items = PocketCapabilitySelector.ADVERTISED.filter { it.area == area }
            if (items.isEmpty()) return@forEach
            append(area).append(":\n")
            items.forEach { advertised ->
                append("- ").append(advertised.contractId).append('/')
                    .append(advertised.capability)
                    .append(": ").append(advertised.summary).append(". Params: ")
                    // 表里每条都以 "params=" 开头，模板再加一次就成了 "Params: params="。
                    .append(advertised.params.removePrefix("params=")).append(".\n")
            }
        }
        append("\nUnregistered or unverified contracts are refused; never fall back to 12306. ")
        append("Do not re-query a capability's page with browser_use to verify its answer. ")
        append("12306 legacy slots: from/to are station or city names ")
        append("(北京南 is a station, 北京 is a city — that is the distinction, not a value to copy); ")
        append("date defaults to today (Asia/Shanghai); each result includes ")
        append("departure/arrival times and duration, and time_range filters by departure time.")
    }

    fun definition(): AgentToolDefinition = AgentToolDefinition(
        name = NAME,
        description = DESCRIPTION,
        parameters = mapOf(
            "tool_title" to AgentToolParam(
                "string",
                "A concise 5-10 word summary of what this tool call does, shown to the user. " +
                    "Use the same language as the user.",
            ),
            "contract_id" to AgentToolParam("string", CONTRACT_ID_DESCRIPTION),
            "capability" to AgentToolParam("string", CAPABILITY_DESCRIPTION),
            "params" to AgentToolParam("object", PARAMS_DESCRIPTION),
            "from" to AgentToolParam("string", "Departure station or city, e.g. \"北京南\" or \"北京\". 12306 only."),
            "to" to AgentToolParam("string", "Arrival station or city, e.g. \"上海虹桥\" or \"上海\". 12306 only."),
            "date" to AgentToolParam(
                "string",
                "Travel date in YYYY-MM-DD. Defaults to today (Asia/Shanghai). 12306 only.",
            ),
            "max_results" to AgentToolParam("integer", MAX_RESULTS_DESCRIPTION),
            "only_available" to AgentToolParam(
                "boolean",
                "When true, keep only 12306 trains that still have at least one seat class on sale.",
            ),
            "time_range" to AgentToolParam(
                "string",
                "12306 departure-time window like \"12:00-18:00\". Only trains whose start_time " +
                    "falls inside the inclusive window are returned, ordered by departure time.",
            ),
        ),
        required = listOf("tool_title"),
        propertyOrdering = listOf(
            "tool_title", "contract_id", "capability", "params",
            "from", "to", "date", "max_results", "only_available", "time_range",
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
