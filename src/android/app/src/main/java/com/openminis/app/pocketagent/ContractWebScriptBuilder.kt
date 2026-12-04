package com.openminis.app.pocketagent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import pocketagent.core.tool.CapabilityExecutionContext

/**
 * Builds the BrowserRun (driver-context) script for a capability's webview
 * engine straight from contract data, porting the `rows` mode of
 * `pocket-agent/tools/station-triage/run_contract.py:build_script()`.
 *
 * Nothing here is specific to cn.12306: the start URL template, steps,
 * wait_for and extract selectors all come from the contract JSON, so a
 * contract edit changes the generated script. The script only performs page
 * actions and data extraction; authorization/audit decisions stay in the host.
 *
 * Deliberate differences from the Python runner:
 * - the extract payload keeps the contract field names (`row_selector`,
 *   `dynamic_columns`) instead of Python's `rows`/`dynamic`;
 * - selectors are emitted as single-quoted JS string literals;
 * - URLs and fill values are emitted as JSON strings.
 */
object ContractWebScriptBuilder {

    private const val DEFAULT_WAIT_TIMEOUT_MS = 20000L
    private val PLACEHOLDER = Regex("\\{\\{(\\w+)\\}\\}")

    fun build(contract: JsonObject, capability: JsonObject, context: CapabilityExecutionContext): String {
        val engine = selectWebviewEngine(contract, capability)
        val params = context.params
        val startUrl = fill(
            engine.stringValue("start_url_template")
                ?: engine.stringValue("start_url")
                ?: throw IllegalArgumentException("contract engine has no start_url_template/start_url"),
            params,
        )
        val extract = engine["extract"] as? JsonObject
            ?: throw IllegalArgumentException("contract engine has no extract")
        val extractMode = extract.stringValue("mode") ?: "rows"
        if (extractMode != "rows") {
            throw IllegalArgumentException("unsupported extract mode: $extractMode")
        }
        val rowSelector = extract.stringValue("row_selector")
            ?: throw IllegalArgumentException("extract.row_selector is required for rows mode")
        val columns = extract["columns"] as? JsonObject ?: JsonObject(emptyMap())
        for ((name, value) in columns) {
            val column = value as? JsonObject
                ?: throw IllegalArgumentException("extract column $name must be an object")
            if (column.stringValue("selector") == null && column.stringValue("source") == null) {
                throw IllegalArgumentException("extract column $name has no selector/source")
            }
        }
        val dynamicColumns = extract["dynamic_columns"] as? JsonObject

        val lines = mutableListOf<String>()
        lines += "const nav = await p.goto(${jsonQuote(startUrl)});"

        for (stepElement in engine["steps"] as? JsonArray ?: JsonArray(emptyList())) {
            val step = stepElement as? JsonObject
                ?: throw IllegalArgumentException("engine step must be an object")
            when (val op = step.stringValue("op")) {
                "click" -> {
                    val selector = stepSelector(step)
                    lines += "await p.evaluate(() => { const e = document.querySelector(${jsQuote(selector)}); " +
                        "if (e) e.click(); return !!e; });"
                }

                "fill" -> {
                    val selector = stepSelector(step)
                    val value = fill(step.stringValue("value") ?: "", params)
                    lines += "await p.evaluate((s, v) => { const e = document.querySelector(s); " +
                        "if (!e) return false; e.focus(); e.value = v; " +
                        "e.dispatchEvent(new Event('input', {bubbles: true})); " +
                        "e.dispatchEvent(new Event('change', {bubbles: true})); return true; }, " +
                        "${jsQuote(selector)}, ${jsonQuote(value)});"
                }

                null -> if (step["wait_for"] == null) {
                    throw IllegalArgumentException("engine step has neither op nor wait_for")
                }

                else -> throw IllegalArgumentException("unsupported step op: $op")
            }
            waitForSpec(step["wait_for"])?.let { (selector, timeoutMs) ->
                lines += "await p.waitFor(${jsQuote(selector)}, $timeoutMs);"
            }
        }

        val readyWait = waitForSpec(engine["wait_for"])
        lines += if (readyWait != null) {
            "const ready = await p.waitFor(${jsQuote(readyWait.first)}, ${readyWait.second});"
        } else {
            "const ready = true;"
        }

        val spec = buildJsonObject {
            put("row_selector", rowSelector)
            put("columns", executableColumns(columns))
            put("dynamic_columns", dynamicColumns ?: JsonNull)
            put("params", params)
            put("match", resultMatchAssertion(capability) ?: JsonNull)
        }
        val specJson = PocketContractCanonicalizer.canonicalJson(spec)

        lines += "const r2 = await p.evaluate((spec) => {" +
            "const rx = (p) => new RegExp(p);" +
            "const rows = Array.from(document.querySelectorAll(spec.row_selector));" +
            "const items = rows.map(r => {" +
            "  const o = {};" +
            "  for (const [name, c] of Object.entries(spec.columns)) {" +
            "    const el = r.matches(c.selector) ? r : r.querySelector(c.selector);" +
            "    if (!el) { o[name] = null; continue; }" +
            "    let v = c.attr ? el.getAttribute(c.attr) : el.innerText;" +
            "    const m = c.regex ? rx(c.regex).exec(v || '') : null;" +
            "    o[name] = m ? m[1] : (c.regex ? null : v);" +
            "  }" +
            "  if (spec.dynamic_columns) {" +
            "    const d = spec.dynamic_columns;" +
            "    const bag = {};" +
            "    const pr = rx(d.parse.regex);" +
            "    r.querySelectorAll(d.from_cells).forEach(td => {" +
            "      const m = pr.exec(td.getAttribute(d.parse.attr) || '');" +
            "      if (!m) return;" +
            "      const vals = m.slice(1);" +
            "      const key = vals[d.parse.fields.indexOf(d.parse.key_field)];" +
            "      const obj = {};" +
            "      d.parse.value_fields.forEach(f => { obj[f] = vals[d.parse.fields.indexOf(f)]; });" +
            "      bag[key] = obj;" +
            "    });" +
            "    o[d.into] = bag;" +
            "  }" +
            "  return o;" +
            "});" +
            "let matchCount = null;" +
            "if (spec.match) {" +
            "  const raw = spec.params[spec.match.param];" +
            "  const pv = String(raw === undefined || raw === null ? '' : raw);" +
            "  matchCount = items.filter(o => " +
            "String(o[spec.match.field] == null ? '' : o[spec.match.field]).includes(pv)).length;" +
            "}" +
            "return {items, matchCount};}, $specJson);"

        lines += "const items = r2.items;"
        lines += "const href = await p.evaluate(() => location.href);"
        lines += "const pageText = await p.evaluate(() => " +
            "(document.body ? document.body.innerText : '').slice(0, 300));"
        lines += "return {nav, ready, href, count: items.length, sample: items.slice(0, 3), " +
            "itemsAll: items, items: items.length, matchCount: r2.matchCount, text: pageText};"

        return lines.joinToString("\n")
    }

    /** Capability-declared engine names first, contract order as the fallback. */
    private fun selectWebviewEngine(contract: JsonObject, capability: JsonObject): JsonObject {
        val engines = contract["engines"] as? JsonObject
            ?: throw IllegalArgumentException("contract has no engines")
        val declared = (capability["engines"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            .orEmpty()
        val candidates = declared.ifEmpty { engines.keys.toList() }
        for (name in candidates) {
            val engine = engines[name] as? JsonObject ?: continue
            if (engine.isWebview()) return engine
        }
        throw IllegalArgumentException("contract declares no webview engine for this capability")
    }

    private fun JsonObject.isWebview(): Boolean {
        val type = stringValue("type")
        return type == null || type == "webview"
    }

    private fun JsonObject.stringValue(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun stepSelector(step: JsonObject): String {
        val target = step["target"] as? JsonObject
            ?: throw IllegalArgumentException("engine step target is required")
        return target.stringValue("selector")?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("engine step target.selector is required")
    }

    /** Substitutes `{{param}}` from the execution context; unknown names fail loudly. */
    private fun fill(template: String, params: JsonObject): String =
        PLACEHOLDER.replace(template) { match ->
            val name = match.groupValues[1]
            val value = params[name] as? JsonPrimitive
                ?: throw IllegalArgumentException("missing param: $name")
            value.content
        }

    /** Normalizes wait_for: a bare selector string gets the default timeout. */
    private fun waitForSpec(element: JsonElement?): Pair<String, Long>? {
        if (element == null || element is JsonNull) return null
        return when (element) {
            is JsonPrimitive -> {
                val selector = element.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: throw IllegalArgumentException("wait_for lacks selector")
                selector to DEFAULT_WAIT_TIMEOUT_MS
            }

            is JsonObject -> {
                val selector = element.stringValue("selector")?.takeIf { it.isNotBlank() }
                    ?: throw IllegalArgumentException("wait_for lacks selector")
                val timeoutMs = element.stringValue("timeout_ms")?.toLongOrNull()
                    ?: DEFAULT_WAIT_TIMEOUT_MS
                selector to timeoutMs
            }

            else -> throw IllegalArgumentException("wait_for must be a selector string or object")
        }
    }

    /** Drops `_`-prefixed bookkeeping keys so they never reach the page script. */
    private fun executableColumns(columns: JsonObject): JsonObject = JsonObject(
        columns.mapValues { (name, value) ->
            val column = value as? JsonObject
                ?: throw IllegalArgumentException("extract column $name must be an object")
            JsonObject(column.filterKeys { !it.startsWith("_") })
        }
    )

    /** Locates the capability's result_matches_param assertion, if declared. */
    private fun resultMatchAssertion(capability: JsonObject): JsonObject? {
        val assertions = capability["assertions"] as? JsonArray ?: return null
        val assertion = assertions
            .filterIsInstance<JsonObject>()
            .firstOrNull { it.stringValue("kind") == "result_matches_param" }
            ?: return null
        val path = assertion.stringValue("path")
            ?: throw IllegalArgumentException("result_matches_param assertion lacks path")
        val param = assertion.stringValue("param")
            ?: throw IllegalArgumentException("result_matches_param assertion lacks param")
        return buildJsonObject {
            put("field", path.replace("\$[0].", ""))
            put("param", param)
        }
    }

    private fun jsonQuote(value: String): String = JsonPrimitive(value).toString()

    /** Single-quoted JS string literal (selectors may contain double quotes). */
    private fun jsQuote(value: String): String = buildString {
        append('\'')
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '\'' -> append("\\'")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch < ' ') {
                    append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                } else {
                    append(ch)
                }
            }
        }
        append('\'')
    }
}