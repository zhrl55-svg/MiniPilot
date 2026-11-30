package com.openminis.app.tools

import com.openminis.app.logging.AppLogger
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * [T-voice-translate] 语音翻译模式的目标语言与翻译端点。
 *
 * 目标语言是固定枚举，避免「随便说个语言名导致不可控」：口令里说的
 * 「翻成日语」必须先解析成枚举值，端点只拿到标准的 BCP-47 短码。
 * 端点本身免 key、不烧 token；失败由调用方给出明确回退，不能静默吞掉。
 */
object TranslateLanguage {

    /** BCP-47 短码 + 中英文别名，口令解析整句精确匹配。 */
    data class Lang(val code: String, val aliases: List<String>)

    val SUPPORTED = listOf(
        Lang("en", listOf("英语", "英文", "english")),
        Lang("zh-CN", listOf("中文", "汉语", "普通话", "chinese", "mandarin")),
        Lang("ja", listOf("日语", "日文", "japanese")),
        Lang("ko", listOf("韩语", "韩文", "korean")),
        Lang("fr", listOf("法语", "法文", "french")),
        Lang("de", listOf("德语", "德文", "german")),
        Lang("es", listOf("西班牙语", "西语", "spanish")),
        Lang("ru", listOf("俄语", "俄文", "russian")),
    )

    /** [T-voice-translate-dir] 自动双向：中文→英文、英文→中文。 */
    const val AUTO = "auto"

    const val DEFAULT = AUTO

    /** 「翻成英语」→ en；「翻成 chinese」也能识别。不是语言口令返回 null。 */
    fun parseTarget(text: String): String? {
        val n = text.trim().trimEnd('。', '！', '!', '.', '，', ',', ' ', '吧', '啊', '呀', '哈').trim()
        // [T-voice-translate-dir] Back to automatic zh↔en.
        if (n in AUTO_ALIASES) return AUTO
        val prefix = when {
            n.startsWith("翻成") -> n.removePrefix("翻成")
            n.startsWith("翻译成") -> n.removePrefix("翻译成")
            n.startsWith("译成") -> n.removePrefix("译成")
            n.startsWith("translate to ", ignoreCase = true) ->
                n.substring("translate to ".length)
            else -> return null
        }.trim()
        if (prefix.isEmpty()) return null
        return SUPPORTED.firstOrNull { lang ->
            prefix.equals(lang.code, ignoreCase = true) ||
                lang.aliases.any { prefix.equals(it, ignoreCase = true) }
        }?.code
    }

    private val AUTO_ALIASES = setOf(
        "自动", "自动翻译", "双向", "双向翻译", "中英互译", "互译",
        "auto", "automatic", "bidirectional",
    )

    /**
     * [T-voice-translate-dir] AUTO 模式下按字形判断方向：出现汉字按中文
     * 处理（译成英文），否则出现拉丁字母按英文处理（译成中文）。只读
     * 文本、不发请求，所以方向判定不额外增加一轮延迟。
     */
    fun autoTargetFor(text: String): String {
        var cjk = 0
        var latin = 0
        for (c in text) {
            if (c in '一'..'鿿' || c in '㐀'..'䶿') cjk++
            else if (c in 'a'..'z' || c in 'A'..'Z') latin++
        }
        return when {
            cjk > 0 -> "en"
            latin > 0 -> "zh-CN"
            else -> "en"
        }
    }

    /** 源语言标签，用于会话气泡。 */
    fun sourceLabel(text: String): String = when (autoTargetFor(text)) {
        "en" -> "中文"
        else -> "英文"
    }

    fun display(code: String): String = when (code) {
        AUTO -> "自动（中↔英）"
        else -> SUPPORTED.firstOrNull { it.code.equals(code, ignoreCase = true) }
            ?.aliases?.firstOrNull() ?: code
    }

    /** Escape a plain string for the `parts_json` value slot. */
    internal fun partsValue(text: String): String =
        buildString {
            append('"')
            for (c in text) when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c.code < 0x20) append("\\u%04x".format(c.code)) else append(c)
            }
            append('"')
        }
}

/** 免 key 的 google translate gtx 端点；返回译文或抛异常，调用方负责回退。 */
object TranslateEndpoint {

    private const val TAG = "TranslateEndpoint"
    private const val BASE = "https://translate.googleapis.com/translate_a/single"

    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    /**
     * @return 译文。源语自动识别；`target` 必须来自 [TranslateLanguage.SUPPORTED]。
     */
    fun translate(text: String, target: String): String {
        if (text.isBlank()) return ""
        val url = BASE + "?client=gtx&sl=auto&tl=" +
            URLEncoder.encode(target, StandardCharsets.UTF_8.name()) +
            "&dt=t&q=" + URLEncoder.encode(text, StandardCharsets.UTF_8.name())
        val request = Request.Builder().url(url).header("User-Agent", "MiniPilot/1.0").build()
        val body = client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("HTTP ${response.code}")
            }
            response.body?.string().orEmpty()
        }
        // gtx: [[["译文","原文",...]],...,"源语"]
        val segments = JSONArray(body).optJSONArray(0)
            ?: throw IllegalStateException("响应无译文数组")
        val sb = StringBuilder()
        for (i in 0 until segments.length()) {
            val part = segments.optJSONArray(i)?.optString(0).orEmpty()
            sb.append(part)
        }
        val out = sb.toString()
        if (out.isBlank()) throw IllegalStateException("译文为空")
        AppLogger.info(TAG, "translate ok target=$target chars=${out.length}")
        return out
    }
}
