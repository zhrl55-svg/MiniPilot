package com.openminis.app.assistant.execution

import android.content.Context
import com.openminis.app.logging.AppLogger
import com.openminis.app.tools.NewsSearchTool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.Charset
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/**
 * 晨报快路径的现场抓取器：天气（复用 WeatherFastAnswer）、新闻（NewsSearchTool）、
 * 行情（新浪 hq.sinajs.cn）。每类失败返回 null，由调用方省略该类。
 */
internal object MorningBriefFetcher {

    private const val TAG = "MorningBriefFetcher"
    private const val SINA_BASE = "https://hq.sinajs.cn/list="
    private const val SINA_REFERER = "https://finance.sina.com.cn"
    private const val SINA_UA =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/124 Mobile Safari/537.36"
    private const val SINA_CODES =
        "s_sh000001,s_sz399001,s_sz399006,s_sh000300,gb_dji,gb_ixic,gb_inx"

    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    private val lineRegex = Regex("""var hq_str_(\w+)="([^"]*)"""")
    private val timeRegex = Regex("""\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}""")

    internal fun parseSinaMarket(raw: String): JSONObject {
        val aShare = JSONObject()
        val us = JSONObject()
        for (match in lineRegex.findAll(raw)) {
            val code = match.groupValues[1]
            val fields = match.groupValues[2].split(',')
            if (fields.size < 4 || fields[0].isBlank()) continue
            val name = fields[0].trim()
            val price = fields[1].trim()
            when {
                code.startsWith("s_") -> aShare.put(
                    code,
                    JSONObject()
                        .put("name", name)
                        .put("price", price)
                        .put("chg", fields[2].trim())
                        .put("pct", fields[3].trim()),
                )
                code.startsWith("gb_") -> {
                    val time = fields.firstOrNull { timeRegex.matches(it.trim()) }?.trim().orEmpty()
                    us.put(
                        code,
                        JSONObject()
                            .put("name", name)
                            .put("price", price)
                            .put("pct", fields[2].trim())
                            .put("time", time),
                    )
                }
            }
        }
        return JSONObject().apply {
            if (aShare.length() > 0) put("a_share", aShare)
            if (us.length() > 0) put("us", us)
        }
    }

    private fun fetchMarket(): JSONObject? {
        return runCatching {
            val request = Request.Builder()
                .url(SINA_BASE + SINA_CODES)
                .header("Referer", SINA_REFERER)
                .header("User-Agent", SINA_UA)
                .get()
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    AppLogger.warning(TAG, "sina market HTTP ${response.code}")
                    null
                } else {
                    val raw = response.body?.bytes()?.toString(Charset.forName("GBK")).orEmpty()
                    parseSinaMarket(raw).takeIf { it.length() > 0 }
                }
            }
        }.getOrElse {
            AppLogger.warning(TAG, "sina market failed: ${it.javaClass.simpleName}")
            null
        }
    }

    internal fun newsBlock(
        domestic: List<NewsSearchTool.NewsItem>?,
        intl: List<NewsSearchTool.NewsItem>?,
        finance: List<NewsSearchTool.NewsItem>?,
    ): JSONObject? {
        fun toArray(items: List<NewsSearchTool.NewsItem>?): JSONArray? {
            val valid = items.orEmpty().filter { it.title.isNotBlank() }
            if (valid.isEmpty()) return null
            return JSONArray().apply {
                valid.forEach { put(JSONObject().put("title", it.title.trim())) }
            }
        }
        val d = toArray(domestic)
        val i = toArray(intl)
        val f = toArray(finance)
        if (d == null && i == null && f == null) return null
        return JSONObject().apply {
            d?.let { put("domestic", it) }
            i?.let { put("intl", it) }
            f?.let { put("finance", it) }
        }
    }

    private fun fetchNews(now: Long): JSONObject? {
        fun search(query: String) = runCatching {
            NewsSearchTool.searchItems(query, range = "24h", limit = 3, now = now)
        }.getOrNull()
        return newsBlock(search("国内"), search("国际"), search("财经"))
    }

    suspend fun fetch(context: Context, now: Long): JSONObject? = coroutineScope {
        val app = context.applicationContext ?: context
        val weather = async(Dispatchers.IO) {
            runCatching { WeatherFastAnswer.weatherDataForBrief(app, now) }.getOrNull()
        }
        val news = async(Dispatchers.IO) { runCatching { fetchNews(now) }.getOrNull() }
        val market = async(Dispatchers.IO) { runCatching { fetchMarket() }.getOrNull() }
        val w = weather.await()
        val n = news.await()
        val m = market.await()
        if (w == null && n == null && m == null) return@coroutineScope null
        val zone = ZoneId.systemDefault()
        val date = Instant.ofEpochMilli(now).atZone(zone).toLocalDate().toString()
        JSONObject().apply {
            put("generated_at", Instant.ofEpochMilli(now).toString())
            put("date", date)
            w?.let { put("weather", it) }
            n?.let { put("news", it) }
            m?.let { put("market", it) }
        }
    }
}

internal object MorningBriefCache {
    fun dir(context: Context): File =
        File(context.filesDir, "minis-global/shared/morning-brief")

    /** 读当天缓存；文件缺失、为空或不是合法 JSON 一律返回 null（视同缺失，触发重新抓取）。 */
    fun read(dir: File, dateKey: String): String? {
        val file = File(dir, "$dateKey.json")
        if (!file.isFile) return null
        val text = runCatching { file.readText() }.getOrNull()?.takeIf { it.isNotBlank() } ?: return null
        return if (runCatching { JSONObject(text) }.isSuccess) text else null
    }

    /** 先写 .tmp 再 rename，避免半截 JSON 落成正式缓存。 */
    fun write(dir: File, dateKey: String, json: String) {
        runCatching {
            dir.mkdirs()
            val tmp = File(dir, "$dateKey.json.tmp")
            tmp.writeText(json)
            val target = File(dir, "$dateKey.json")
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                target.writeText(json)
                tmp.delete()
            }
        }
    }
}
