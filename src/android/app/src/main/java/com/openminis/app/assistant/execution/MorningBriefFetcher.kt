package com.openminis.app.assistant.execution

import android.content.Context
import com.openminis.app.logging.AppLogger
import com.openminis.app.tools.NewsSearchTool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/**
 * 晨报快路径的现场抓取器：天气（复用 WeatherFastAnswer）、新闻（Google News RSS）、
 * 行情（新浪 hq.sinajs.cn）。每类失败返回 null，由调用方省略该类；整个抓取有总时间预算。
 */
internal object MorningBriefFetcher {

    private const val TAG = "MorningBriefFetcher"
    private const val SINA_BASE = "https://hq.sinajs.cn/list="
    private const val SINA_REFERER = "https://finance.sina.com.cn"
    private const val SINA_UA =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/124 Mobile Safari/537.36"
    private const val SINA_CODES =
        "s_sh000001,s_sz399001,s_sz399006,s_sh000300,gb_dji,gb_ixic,gb_inx"
    private const val RSS_BASE = "https://news.google.com/rss/search"
    private const val RSS_UA = "Minis/1.0 (Android; RSS reader)"
    private const val NEWS_LIMIT = 3
    private const val DAY_MS = 24 * 60 * 60 * 1000L
    private const val FUTURE_SKEW_MS = 5 * 60 * 1000L

    /** 三类抓取的总时间预算：到点返回已拿到的类别（或 null 降级）。 */
    internal const val FETCH_BUDGET_MS = 8_000L

    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.SECONDS)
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

    private suspend fun fetchMarket(): JSONObject? = suspendCancellableCoroutine { cont ->
        val request = Request.Builder()
            .url(SINA_BASE + SINA_CODES)
            .header("Referer", SINA_REFERER)
            .header("User-Agent", SINA_UA)
            .get()
            .build()
        val call = client.newCall(request)
        cont.invokeOnCancellation { runCatching { call.cancel() } }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                AppLogger.warning(TAG, "sina market failed: ${e.javaClass.simpleName}")
                if (cont.isActive) cont.resumeWith(Result.success(null))
            }

            override fun onResponse(call: Call, response: Response) {
                val result = runCatching {
                    response.use { r ->
                        if (!r.isSuccessful) {
                            AppLogger.warning(TAG, "sina market HTTP ${r.code}")
                            null
                        } else {
                            val raw = r.body?.bytes()?.toString(Charset.forName("GBK")).orEmpty()
                            parseSinaMarket(raw).takeIf { it.length() > 0 }
                        }
                    }
                }.getOrNull()
                if (cont.isActive) cont.resumeWith(Result.success(result))
            }
        })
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

    private suspend fun fetchRss(query: String, now: Long): List<NewsSearchTool.NewsItem>? =
        suspendCancellableCoroutine { cont ->
            val encoded = URLEncoder.encode("$query when:1d", StandardCharsets.UTF_8.name())
            val url = "$RSS_BASE?q=$encoded&hl=zh-CN&gl=CN&ceid=CN:zh-Hans"
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", RSS_UA)
                .header("Accept", "application/rss+xml, application/xml, text/xml")
                .get()
                .build()
            val call = client.newCall(request)
            cont.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    AppLogger.warning(TAG, "rss $query failed: ${e.javaClass.simpleName}")
                    if (cont.isActive) cont.resumeWith(Result.success(null))
                }

                override fun onResponse(call: Call, response: Response) {
                    val items = runCatching {
                        response.use { r ->
                            if (!r.isSuccessful) {
                                AppLogger.warning(TAG, "rss $query HTTP ${r.code}")
                                null
                            } else {
                                val xml = r.body?.bytes()?.toString(Charsets.UTF_8).orEmpty()
                                NewsSearchTool.parseRss(xml)
                                    .filter { it.publishedAt in (now - DAY_MS)..(now + FUTURE_SKEW_MS) }
                                    .sortedByDescending { it.publishedAt }
                                    .take(NEWS_LIMIT)
                            }
                        }
                    }.getOrNull()
                    if (cont.isActive) cont.resumeWith(Result.success(items))
                }
            })
        }

    private suspend fun fetchNews(now: Long): JSONObject? = coroutineScope {
        val domestic = async(Dispatchers.IO) { fetchRss("国内新闻", now) }
        val intl = async(Dispatchers.IO) { fetchRss("国际新闻", now) }
        val finance = async(Dispatchers.IO) { fetchRss("财经新闻", now) }
        newsBlock(domestic.await(), intl.await(), finance.await())
    }

    suspend fun fetch(context: Context, now: Long): JSONObject? {
        val app = context.applicationContext ?: context
        return fetch(
            now = now,
            weather = { WeatherFastAnswer.weatherDataForBrief(app, now) },
            news = { fetchNews(now) },
            market = { fetchMarket() },
        )
    }

    internal suspend fun fetch(
        now: Long,
        weather: suspend () -> JSONObject?,
        news: suspend () -> JSONObject?,
        market: suspend () -> JSONObject?,
        budgetMs: Long = FETCH_BUDGET_MS,
    ): JSONObject? = withTimeoutOrNull(budgetMs) {
        coroutineScope {
            val w = async(Dispatchers.IO) { safeOrNull { weather() } }
            val n = async(Dispatchers.IO) { safeOrNull { news() } }
            val m = async(Dispatchers.IO) { safeOrNull { market() } }
            val weatherJson = w.await()
            val newsJson = n.await()
            val marketJson = m.await()
            if (weatherJson == null && newsJson == null && marketJson == null) {
                null
            } else {
                val zone = ZoneId.systemDefault()
                val date = Instant.ofEpochMilli(now).atZone(zone).toLocalDate().toString()
                JSONObject().apply {
                    put("generated_at", Instant.ofEpochMilli(now).toString())
                    put("date", date)
                    weatherJson?.let { put("weather", it) }
                    newsJson?.let { put("news", it) }
                    marketJson?.let { put("market", it) }
                }
            }
        }
    }

    private inline fun <T> safeOrNull(block: () -> T): T? =
        try {
            block()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
}

internal object MorningBriefCache {
    private const val TAG = "MorningBriefCache"

    fun dir(context: Context): File =
        File(context.filesDir, "minis-global/shared/morning-brief")

    /** 读当天缓存；文件缺失、为空或不是合法 JSON 一律返回 null（视同缺失，触发重新抓取）。 */
    fun read(dir: File, dateKey: String): String? {
        val file = File(dir, "$dateKey.json")
        if (!file.isFile) return null
        val text = runCatching { file.readText() }.getOrNull()?.takeIf { it.isNotBlank() } ?: return null
        return if (runCatching { JSONObject(text) }.isSuccess) text else null
    }

    /** 唯一临时文件 + 同目录 rename 覆盖（原子）；失败时不直接写正式文件。 */
    fun write(dir: File, dateKey: String, json: String) {
        runCatching {
            dir.mkdirs()
            val tmp = File.createTempFile("$dateKey.", ".tmp", dir)
            try {
                tmp.writeText(json)
                val target = File(dir, "$dateKey.json")
                if (!tmp.renameTo(target)) {
                    target.delete()
                    if (!tmp.renameTo(target)) {
                        AppLogger.warning(TAG, "cache write failed date=$dateKey")
                    }
                }
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        }
    }
}

internal data class MorningBriefLoadResult(val json: String?, val fetched: Boolean)

internal object MorningBriefLoader {
    private val mutex = Mutex()
    suspend fun loadOrFetch(
        dir: File,
        dateKey: String,
        fetch: suspend () -> JSONObject?,
    ): MorningBriefLoadResult = mutex.withLock {
        MorningBriefCache.read(dir, dateKey)?.let { return@withLock MorningBriefLoadResult(it, false) }
        val fresh = try {
            fetch()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        } ?: return@withLock MorningBriefLoadResult(null, false)
        val json = fresh.toString()
        MorningBriefCache.write(dir, dateKey, json)
        MorningBriefLoadResult(json, true)
    }
}
