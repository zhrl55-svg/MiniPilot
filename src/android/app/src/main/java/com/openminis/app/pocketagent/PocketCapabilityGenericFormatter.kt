package com.openminis.app.pocketagent

import com.openminis.app.tools.ToolExecutionResult
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * [pocket_capability 通用化] Result rendering for every capability that is not
 * `cn.12306/query_tickets`.
 *
 * The 12306 renderer (times / stations / seat classes / prices) stays a
 * special case dispatched by contract id in [PocketAgentRuntime]; this is the
 * default path and knows nothing about trains. It renders the contract's own
 * `capability.result.items` schema: declared columns first, in declaration
 * order, then any extra key the page produced.
 *
 * Same rules as the 12306 formatter: more than `maxResults` rows are truncated
 * with the remaining count, and a valid empty result is still `success=true`
 * with explicit wording.
 */
internal object PocketCapabilityGenericFormatter {

    private const val MAX_VALUE_CHARS = 200
    private val SHANGHAI: ZoneId = ZoneId.of("Asia/Shanghai")
    private val QUERY_TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    fun format(
        contract: JsonObject,
        capability: JsonObject,
        items: JsonArray,
        maxResults: Int,
    ): ToolExecutionResult {
        val contractId = contract.string("contract_id").orEmpty()
        val capabilityName = capability.string("name").orEmpty()
        val title = contract.string("title")?.takeIf { it.isNotBlank() } ?: contractId
        val capabilityTitle = capability.string("title")?.takeIf { it.isNotBlank() } ?: capabilityName
        val limit = maxResults.coerceIn(1, PocketCapabilitySelector.MAX_RESULTS)
        val columns = columnOrder(capability, items)

        val output = buildString {
            append(title).append("（").append(contractId).append('/').append(capabilityName).append("）\n")
            append("能力：").append(capabilityTitle)
                .append("；查询时间：").append(queryTime())
                .append("；本次返回 ").append(items.size).append(" 条；")
            if (items.size > limit) {
                append("已截断：仅展开前 ").append(limit).append(" 条，共 ")
                    .append(items.size).append(" 条\n")
            } else {
                append("未截断（上限 ").append(limit).append("）\n")
            }

            if (items.isEmpty()) {
                append("没有查到符合条件的数据。可以换个条件再查。\n")
            } else {
                append('\n')
                items.take(limit).forEachIndexed { index, element ->
                    val row = element as? JsonObject
                    append(index + 1).append(". ")
                    if (row == null) {
                        append(text(element))
                    } else {
                        val rendered = columns.mapNotNull { name ->
                            val value = row[name]
                            if (value == null || value is JsonNull) return@mapNotNull null
                            val text = text(value)
                            if (text.isBlank()) null else "$name：$text"
                        }
                        append(if (rendered.isEmpty()) "（无字段）" else rendered.joinToString("；"))
                    }
                    append('\n')
                }
            }

            append("\n数据快照：见上查询时间；站点内容可能随时变化。")
        }

        val spoken = if (items.isEmpty()) "没有查到符合条件的数据。" else "查到 ${items.size} 条结果。"
        return ToolExecutionResult(output, success = true, spokenSummary = spoken)
    }

    /** Contract-declared columns first, then anything else the rows carry. */
    private fun columnOrder(capability: JsonObject, items: JsonArray): List<String> {
        val declared = ((capability["result"] as? JsonObject)?.get("items") as? JsonObject)
            ?.keys
            ?.toList()
            .orEmpty()
        val seen = LinkedHashSet<String>(declared)
        items.forEach { element ->
            (element as? JsonObject)?.keys?.forEach { seen += it }
        }
        return seen.toList()
    }

    private fun text(element: JsonElement): String {
        val raw = when (element) {
            is JsonPrimitive -> element.contentOrNull.orEmpty()
            is JsonNull -> ""
            else -> element.toString()
        }.replace(Regex("\\s+"), " ").trim()
        return if (raw.length <= MAX_VALUE_CHARS) raw else raw.take(MAX_VALUE_CHARS) + "…"
    }

    private fun queryTime(): String = LocalDateTime.now(SHANGHAI).format(QUERY_TIME_FORMAT)

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull
}
