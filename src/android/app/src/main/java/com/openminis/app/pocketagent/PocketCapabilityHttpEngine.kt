package com.openminis.app.pocketagent

import com.openminis.app.logging.AppLogger
import java.io.IOException
import java.nio.charset.Charset
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import pocketagent.engines.webview.RunStatus

/** One raw HTTP response body, already decoded to text. */
internal data class HttpFetchResult(val status: Int, val body: String)

/**
 * Test seam for the HTTP engine; production uses [OkHttpFetcher].
 */
internal fun interface HttpFetcher {
    suspend fun get(url: String, headers: Map<String, String>, timeoutMs: Long): HttpFetchResult
}

/** OkHttp-backed fetcher (Android has no `java.net.http`). */
internal class OkHttpFetcher : HttpFetcher {

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    override suspend fun get(
        url: String,
        headers: Map<String, String>,
        timeoutMs: Long,
    ): HttpFetchResult = withContext(Dispatchers.IO) {
        val builder = Request.Builder().url(url).get()
        headers.forEach { (name, value) -> builder.header(name, value) }
        client.newCall(builder.build()).execute().use { response ->
            val bytes = response.body?.bytes() ?: ByteArray(0)
            val hint = Regex("charset=([^;\\s]+)", RegexOption.IGNORE_CASE)
                .find(response.header("content-type").orEmpty())
                ?.groupValues
                ?.getOrNull(1)
            HttpFetchResult(response.code, decode(bytes, hint))
        }
    }

    /** Header charset first, then UTF-8, then GB18030 (same rule as the library). */
    private fun decode(bytes: ByteArray, hint: String?): String {
        if (!hint.isNullOrBlank()) {
            return runCatching { String(bytes, Charset.forName(hint)) }
                .getOrDefault(String(bytes, Charsets.UTF_8))
        }
        val utf8 = String(bytes, Charsets.UTF_8)
        if (!utf8.contains('\uFFFD')) return utf8
        val gb = runCatching { String(bytes, Charset.forName("GB18030")) }.getOrNull()
        return if (gb != null && !gb.contains('\uFFFD')) gb else utf8
    }
}

/**
 * [pocket_capability 通用化] Executor for contracts whose capability declares
 * an `http` engine (`cn.weather.forecast`, `cn.v2ex.hot`).
 *
 * This is NOT a fallback path: it runs only when the capability's declared
 * engine list resolves to an `http` engine. A capability that declares a
 * webview engine never comes here, and an engine marked `_do_not_use` /
 * `response_opaque` (12306's AES-encrypted query endpoint) is refused even if
 * a contract ever pointed at it.
 *
 * The result is shaped like a `BrowserRunResult.toJson()` envelope so the
 * runtime's single parse/assert/audit path is shared by both engines.
 */
internal object PocketCapabilityHttpEngine {

    private const val TAG = "PocketCapabilityHttpEngine"
    const val DEFAULT_TIMEOUT_MS = 15_000L
    private val PLACEHOLDER = Regex("\\{\\{(\\w+)\\}\\}")

    sealed interface Outcome {
        /** Envelope JSON, identical in shape to the webview engine's. */
        data class Completed(val resultJson: String) : Outcome
        data class Failed(val code: String, val reason: String) : Outcome
    }

    /** True when this engine may be executed at all. */
    fun isUsable(engine: JsonObject): Boolean {
        if (engine.string("type") != "http") return false
        if (engine.boolean("_do_not_use") == true) return false
        if (engine.boolean("response_opaque") == true) return false
        return true
    }

    suspend fun run(
        engine: JsonObject,
        params: JsonObject,
        fetcher: HttpFetcher,
    ): Outcome {
        val template = engine.string("start_url_template") ?: engine.string("start_url")
            ?: return Outcome.Failed("E_CAPABILITY_SCRIPT", "http 引擎缺少 start_url_template")
        val url = fill(template, params)
            ?: return Outcome.Failed("E_CAPABILITY_PARAMS", "start_url_template 缺少参数")
        val extract = engine["extract"] as? JsonObject
            ?: return Outcome.Failed("E_CAPABILITY_SCRIPT", "http 引擎缺少 extract")
        if (extract.string("mode") != "json") {
            return Outcome.Failed("E_CAPABILITY_SCRIPT", "http 引擎仅支持 extract.mode=json")
        }
        val rowPointer = extract.string("row_pointer") ?: "/"
        val columns = extract["columns"] as? JsonObject
            ?: return Outcome.Failed("E_CAPABILITY_SCRIPT", "http 引擎缺少 extract.columns")

        val headers = (engine["headers"] as? JsonObject)
            ?.mapNotNull { (name, value) ->
                (value as? JsonPrimitive)?.contentOrNull?.let { name to it }
            }
            ?.toMap()
            .orEmpty()

        val response = try {
            fetcher.get(url, headers, DEFAULT_TIMEOUT_MS)
        } catch (error: IOException) {
            AppLogger.warning(TAG, "http fetch failed: ${error.javaClass.simpleName}: ${error.message}")
            return Outcome.Failed("E_TIMEOUT", error.message ?: "http 请求失败")
        } catch (error: Exception) {
            AppLogger.warning(TAG, "http fetch failed: ${error.javaClass.simpleName}: ${error.message}")
            return Outcome.Failed("E_UNEXPECTED", error.message ?: "http 请求失败")
        }

        if (response.status !in 200..299) {
            val code = if (response.status in setOf(401, 403, 429, 503)) "E_BLOCKED" else "E_UNEXPECTED"
            return Outcome.Failed(code, "HTTP ${response.status}")
        }

        val root = runCatching { Json.parseToJsonElement(response.body) }.getOrNull()
            ?: return Outcome.Failed("E_RESULT_PARSE", "响应不是 JSON")
        val rows = resolvePointer(root, rowPointer)
            ?: return Outcome.Failed("E_RESULT_PARSE", "row_pointer $rowPointer 无法解析")
        if (rows !is JsonArray) {
            return Outcome.Failed("E_RESULT_PARSE", "row_pointer $rowPointer 不是数组")
        }

        val items = buildJsonArray {
            rows.forEach { row ->
                add(
                    buildJsonObject {
                        for ((name, spec) in columns) {
                            val path = (spec as? JsonObject)?.string("path") ?: name
                            put(name, valueAt(row, path) ?: JsonNull)
                        }
                    },
                )
            }
        }

        val envelope = buildJsonObject {
            put("status", RunStatus.OK.wire)
            put(
                "value",
                buildJsonObject {
                    put("itemsAll", items)
                    put("items", items.size)
                    put("settled", true)
                    put("samples", buildJsonArray { add(JsonPrimitive(items.size)) })
                    put("rowsSeen", items.size)
                    put("matchCount", JsonNull)
                },
            )
        }
        return Outcome.Completed(envelope.toString())
    }

    /** `{{param}}` substitution; null when a placeholder has no value. */
    private fun fill(template: String, params: JsonObject): String? {
        var missing: String? = null
        val filled = PLACEHOLDER.replace(template) { match ->
            val name = match.groupValues[1]
            val value = (params[name] as? JsonPrimitive)?.contentOrNull
            if (value.isNullOrBlank()) {
                missing = name
                ""
            } else {
                value
            }
        }
        return if (missing == null) filled else null
    }

    /** RFC 6901 JSON pointer; "/" is the document root. */
    private fun resolvePointer(root: JsonElement, pointer: String): JsonElement? {
        val trimmed = pointer.trim()
        if (trimmed.isEmpty() || trimmed == "/") return root
        if (!trimmed.startsWith("/")) return null
        var current: JsonElement = root
        for (raw in trimmed.removePrefix("/").split("/")) {
            val token = raw.replace("~1", "/").replace("~0", "~")
            current = when (current) {
                is JsonObject -> current[token] ?: return null
                is JsonArray -> token.toIntOrNull()?.let { current.getOrNull(it) } ?: return null
                else -> return null
            }
        }
        return current
    }

    /** Dotted path over objects (`node.title`, `member.username`). */
    private fun valueAt(row: JsonElement, path: String): JsonElement? {
        var current: JsonElement = row
        for (part in path.split('.').filter { it.isNotBlank() }) {
            current = (current as? JsonObject)?.get(part) ?: return null
        }
        return current
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.boolean(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.let { primitive ->
            primitive.contentOrNull?.toBooleanStrictOrNull()
        }
}
