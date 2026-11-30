package com.openminis.app.tools

import com.openminis.app.logging.AppLogger
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.io.IOException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/**
 * [T-voice-translate] 语音翻译模式的目标语言与翻译端点。
 *
 * 目标语言是固定枚举，避免「随便说个语言名导致不可控」：口令里说的
 * 「翻成日语」必须先解析成枚举值，端点只拿到标准的 BCP-47 短码。
 * 端点本身免 key、不烧 token；失败由调用方给出明确回退，不能静默吞掉。
 */
object TranslateLanguage {

    /** BCP-47 短码 + 中英文别名。 */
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

    private val AUTO_ALIASES = setOf(
        "自动", "自动翻译", "双向", "双向翻译", "中英互译", "互译",
        "auto", "automatic", "bidirectional",
    )

    /**
     * [T-voice-translate-natural] 设置目标语言的口令。
     *
     * [T-voice-translate-ab] A/B 区分规则（可解释，不靠特例）：
     *
     *  - **A. 设置语言**：句中有显式设置动词（翻成/切换成/切成/改成/设为/
     *    换成/我要听/用X说/switch to…）；或者用了「翻译成/译成」但**不**
     *    指向具体待译内容；或者用了「翻译成/译成」+ 内容指代词、但同时带
     *    要求助手改用某种语言的框（你能说 / 我说你能…）。
     *  - **B. 想翻内容**：用了「翻译成/译成」+ 内容指代词（这句话/这段话/
     *    这一句…），且没有要求助手改用某种语言的框。
     *  - 「请说日语 / 我想说日语」：没有设置动词、也没有「我要听」，按内容
     *    处理（两句话结论一致）。
     *
     * 问「意思/区别/会不会/是什么」的句子，无论 A/B 都按内容处理。
     */
    fun parseTarget(text: String): String? {
        val n = normalize(text)
        if (n.isEmpty()) return null
        if (n in AUTO_ALIASES) return AUTO
        // Questions ABOUT translation are content, not a setting command.
        if (QUESTION_CUES.any { n.contains(it) }) return null
        val lang = languageIn(n) ?: return null
        val contentRef = CONTENT_REFERENCES.any { n.contains(it) }
        val speechFrame = SPEECH_FRAMES.any { n.contains(it) }

        // A: explicit setting verbs always switch (even with a content ref).
        if (SET_VERBS.any { n.contains(it, ignoreCase = true) }) return lang.code
        // "用日语说" style: 用 + 说 around the language.
        if (n.contains("用") && n.contains("说")) return lang.code

        // Translate verbs are only a language command when they do NOT point
        // at a concrete piece of text — unless the user frames the request as
        // "say it in <language>" ("你能说…吗" / "我说你能…").
        val translateVerb = TRANSLATE_VERBS.any { n.contains(it, ignoreCase = true) }
        if (!translateVerb) return null
        if (contentRef && !speechFrame) return null
        // A bare "…吗" without a request frame reads as a question
        // ("翻译成日语吗"). The polite request "你能说…吗" has 能说 → kept.
        val asks = n.endsWith("吗") || n.endsWith("么") || n.endsWith("嘛")
        if (asks && !speechFrame && REQUEST_FRAMES.none { n.contains(it) }) return null
        return lang.code
    }

    private val QUESTION_CUES = listOf(
        "意思", "含义", "区别", "差别", "差异", "是什么", "为什么", "怎么",
        "如何", "会不会", "会被", "能不能翻", "可不可以翻", "哪一", "对比",
    )

    /** "…吗" alone is a question unless one of these frames makes it a request. */
    private val REQUEST_FRAMES = listOf("能说", "帮我", "请", "麻烦", "我要", "我想", "可以")

    /** Content the user wants TRANSLATED, not a language setting. */
    private val CONTENT_REFERENCES = listOf(
        "这句话", "这段话", "这句", "这段", "这一句", "这一段", "这个句子",
        "上面这句", "上面那段", "下面这段", "下面这句", "以下这段", "以下这句",
        "这几句", "这几段", "这段文字", "这句文字",
    )

    /** Asking the ASSISTANT to speak in a language — a settings frame. */
    private val SPEECH_FRAMES = listOf(
        "你能说", "你能不能说", "能不能说", "你能用", "你能改成", "我说你能",
        "你要说", "你应该说", "请你用", "请你改成",
    )

    /** Unambiguous language-setting verbs. */
    private val SET_VERBS = listOf(
        "翻成", "翻到", "切成", "切到", "切换成", "切换为", "切换到", "换成",
        "换到", "改成", "改为", "设为", "设置成", "设置为", "我要听", "我想听",
        "我想用", "我要用", "switch to", "change to", "set to", "speak in",
        "say it in", "use english", "use japanese",
    )

    /** Plain "translate into X" — content-following unless no content ref. */
    private val TRANSLATE_VERBS = listOf("翻译成", "翻译为", "译成", "译为", "translate to")

    private fun normalize(raw: String): String =
        raw.trim().trimEnd(
            '。', '！', '!', '.', '，', ',', ' ', '\t', '\n', '～', '~', '…',
            '吧', '啊', '呀', '哈', '呢', '哦', '噢', '嘛',
        ).trim()

    /** Last language alias anywhere in the sentence (longest alias wins). */
    private fun languageIn(n: String): Lang? =
        SUPPORTED.mapNotNull { lang ->
            val hit = lang.aliases
                .mapNotNull { alias -> n.indexOf(alias, ignoreCase = true).takeIf { it >= 0 }?.let { alias.length } }
                .maxOrNull()
            hit?.let { lang to it }
        }.maxByOrNull { it.second }?.first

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

    /** English name used inside the LLM fallback prompt. */
    fun promptName(code: String): String = when (code) {
        "en" -> "English"
        "zh-CN" -> "Simplified Chinese"
        "ja" -> "Japanese"
        "ko" -> "Korean"
        "fr" -> "French"
        "de" -> "German"
        "es" -> "Spanish"
        "ru" -> "Russian"
        else -> "English"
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

/** 端点返回非 2xx 时的状态码；429/5xx 可重试。 */
class TranslateHttpException(val status: Int) : IOException("HTTP $status")

/**
 * 免 key 的 google translate gtx 端点。
 *
 * [T-voice-translate-retry] 实测突发流量会返回 429：一次就放弃会让用户连着
 * 听几次「暂时不可用」。这里做 2 次指数退避重试（400ms、1000ms），仍失败
 * 则抛给调用方走云端 LLM 兜底。
 */
object TranslateEndpoint {

    private const val TAG = "TranslateEndpoint"
    private const val BASE = "https://translate.googleapis.com/translate_a/single"

    /** Retry policy: total ~1.4s of backoff on top of request time. */
    internal val BACKOFF_MS = longArrayOf(400L, 1000L)

    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    /**
     * @return 译文。源语自动识别；`target` 必须来自 [TranslateLanguage.SUPPORTED]。
     * @throws Exception when every attempt failed, so the caller can fall back.
     */
    fun translate(text: String, target: String): String {
        if (text.isBlank()) return ""
        return translateWithRetry(text, target) { t, tl -> requestOnce(t, tl) }
    }

    /**
     * [T-voice-translate-retry] Testable retry core. [attempt] performs one
     * request; [sleeper] is injectable so unit tests never really sleep.
     */
    internal fun translateWithRetry(
        text: String,
        target: String,
        maxAttempts: Int = BACKOFF_MS.size + 1,
        sleeper: (Long) -> Unit = { Thread.sleep(it) },
        attempt: (String, String) -> String,
    ): String {
        var last: Throwable? = null
        for (i in 0 until maxAttempts) {
            try {
                return attempt(text, target)
            } catch (e: Throwable) {
                last = e
                val retryable = isRetryable(e)
                if (!retryable || i == maxAttempts - 1) break
                val delayMs = BACKOFF_MS[i.coerceAtMost(BACKOFF_MS.size - 1)]
                AppLogger.info(TAG, "translate retry ${i + 1}/$maxAttempts in ${delayMs}ms after ${e.message}")
                sleeper(delayMs)
            }
        }
        throw last ?: IllegalStateException("translate failed")
    }

    /** 429 / 5xx / network errors are worth another try; a 4xx is not. */
    internal fun isRetryable(e: Throwable): Boolean = when (e) {
        is TranslateHttpException -> e.status == 429 || e.status in 500..599
        is IOException -> true // socket timeout, DNS, connection reset
        else -> false
    }

    private fun requestOnce(text: String, target: String): String {
        val url = BASE + "?client=gtx&sl=auto&tl=" +
            URLEncoder.encode(target, StandardCharsets.UTF_8.name()) +
            "&dt=t&q=" + URLEncoder.encode(text, StandardCharsets.UTF_8.name())
        val request = Request.Builder().url(url).header("User-Agent", "MiniPilot/1.0").build()
        val body = client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw TranslateHttpException(response.code)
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
