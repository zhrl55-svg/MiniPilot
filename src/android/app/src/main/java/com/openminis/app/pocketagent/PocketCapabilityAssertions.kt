package com.openminis.app.pocketagent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/**
 * [pocket_capability 通用化] Assertion evaluation for every capability.
 *
 * [ContractResultAssertions] (pocket-agent android-adapter) knows the four
 * kinds the 12306 contract declares and fails closed on anything else. Four of
 * the five deliverable contracts also declare `result_non_empty` (and the
 * library supports `field_equals` / `result_matches_param`), so evaluating
 * them through the adapter alone would refuse a perfectly good capability.
 *
 * This wrapper keeps the adapter as the single implementation of the kinds it
 * knows — the 12306 failure wording stays byte-identical — and adds the three
 * remaining library kinds locally. Unknown kinds still fail closed: "not
 * supported" is never "passed".
 */
internal object PocketCapabilityAssertions {

    private val ADAPTER_KINDS = setOf(
        "result_count",
        "field_present",
        "field_matches",
        "request_contains_param",
    )

    private val LOCAL_KINDS = setOf(
        "result_non_empty",
        "field_equals",
        "result_matches_param",
    )

    /**
     * @param matchCount rows matching the capability's `result_matches_param`
     *   assertion, as reported by the engine. Null means the engine did not
     *   report it, which fails that assertion closed.
     */
    fun evaluate(
        assertions: JsonElement?,
        items: JsonArray,
        params: JsonObject,
        matchCount: Int? = null,
    ): List<ContractAssertionFailure> {
        val declared = assertions as? JsonArray ?: return emptyList()
        val adapter = mutableListOf<JsonElement>()
        val local = mutableListOf<JsonObject>()
        val unknown = mutableListOf<ContractAssertionFailure>()
        for (element in declared) {
            val assertion = element as? JsonObject
            if (assertion == null) {
                unknown += ContractAssertionFailure("invalid", "断言不是 JSON 对象")
                continue
            }
            val kind = assertion.string("kind").orEmpty()
            when {
                kind in ADAPTER_KINDS -> adapter += assertion
                kind in LOCAL_KINDS -> local += assertion
                else -> unknown += ContractAssertionFailure(kind, "不支持的断言类型 $kind")
            }
        }

        val failures = mutableListOf<ContractAssertionFailure>()
        failures += ContractResultAssertions.evaluate(JsonArray(adapter), items, params)
        local.forEach { assertion ->
            evaluateLocal(assertion, items, matchCount)?.let { failures += it }
        }
        failures += unknown
        return failures
    }

    private fun evaluateLocal(
        assertion: JsonObject,
        items: JsonArray,
        matchCount: Int?,
    ): ContractAssertionFailure? {
        val kind = assertion.string("kind").orEmpty()
        return when (kind) {
            "result_non_empty" ->
                if (items.isNotEmpty()) null
                else ContractAssertionFailure(kind, "行数 0，断言要求结果非空")

            "field_equals" -> {
                val path = assertion.string("path").orEmpty()
                val expected = assertion.string("value")
                val actual = (fieldValue(items, path) as? JsonPrimitive)?.contentOrNull
                if (expected != null && actual == expected) {
                    null
                } else {
                    ContractAssertionFailure(kind, "$path 实际 \"${actual.orEmpty()}\"，应为 \"${expected.orEmpty()}\"")
                }
            }

            "result_matches_param" -> {
                val param = assertion.string("param").orEmpty()
                val min = assertion.int("min_matches") ?: 1
                when {
                    matchCount == null -> ContractAssertionFailure(
                        kind,
                        "执行结果未提供 $param 的匹配行数，无法校验",
                    )
                    matchCount >= min -> null
                    else -> ContractAssertionFailure(
                        kind,
                        "包含 $param 的行数 $matchCount 少于 $min",
                    )
                }
            }

            else -> ContractAssertionFailure(kind, "不支持的断言类型 $kind")
        }
    }

    /** Minimal `$[0].a.b` JSONPath: the first row, then object fields. */
    private fun fieldValue(items: JsonArray, path: String): JsonElement? {
        var current: JsonElement = items.firstOrNull() ?: return null
        var rest = path.trim()
        if (rest.startsWith("\$")) {
            rest = rest.removePrefix("\$")
            if (rest.startsWith("[0]")) rest = rest.removePrefix("[0]")
            rest = rest.removePrefix(".")
        }
        for (part in rest.split('.').filter { it.isNotBlank() }) {
            current = (current as? JsonObject)?.get(part) ?: return null
        }
        return current
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull
}
