package com.openminis.app.assistant.execution

import android.content.Context
import com.openminis.app.logging.AppLogger
import com.openminis.app.network.NetworkHttp
import com.openminis.app.tools.NewsSearchTool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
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
import java.util.concurrent.atomic.AtomicInteger

/**
 * 晨报快路径的现场抓取器：天气（复用 WeatherFastAnswer）、新闻（Google News RSS +
 * 国内直连兜底）、行情（新浪 hq.sinajs.cn）。每类失败返回 null，由调用方省略该类；
 * 整个抓取有总时间预算。
 *
 * [2026-12-29] 新闻只剩天气和行情的现场：Google News RSS 三条查询同时
 * `SocketTimeoutException`，播报稿里国内/国际新闻整段消失，而残缺结果又被当成
 * 「当天缓存」锁住一整天。两处修在这里：
 *  1. 每个类别多备一个国内直连源（中新网 RSS），与主源并发发，先到非空者胜出；
 *  2. 抓取走 App 的网络路由层（`NetworkHttp`），和其余客户端一致。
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

    /** 国内直连的新闻兜底源（中新网 RSS）：Google 在国内直连不稳定，实测可用。 */
    private const val FALLBACK_RSS_BASE = "https://www.chinanews.com.cn/rss"

    /** 兜底源的来源名，写进 NewsItem.source。 */
    private const val FALLBACK_SOURCE = "中新网"

    /** 兜底源比主源晚起跑多久：主源正常时它还没开始，主源挂了它顶上。 */
    private const val FALLBACK_DELAY_MS = 250L

    /** 兜底源的时间窗放宽到 48 小时（更新节奏比主源慢）。 */
    private const val FALLBACK_WINDOW_MS = 2 * DAY_MS

    /** 网络策略 tag：新闻跟其它客户端一样走 Settings > Network 的路由。 */
    private const val NETWORK_TAG = "news"

    /** 三类抓取的总时间预算：到点返回已拿到的类别（或 null 降级）。 */
    internal const val FETCH_BUDGET_MS = 10_000L

    private val baseClient = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.SECONDS)
        .build()

    /** 兜底源走国内直连，实测单次 2.8–5.4 秒，超时比主源宽一截。 */
    private val fallbackBaseClient = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .callTimeout(6_500, TimeUnit.MILLISECONDS)
        .build()

    private val lineRegex = Regex("""var hq_str_(\w+)="([^"]*)"""")
    private val timeRegex = Regex("""\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}""")

    /** 一个新闻源：URL + 允许的时间窗。 */
    internal data class RssSource(val url: String, val windowMs: Long)

    /** 命中的源和它给的条目。 */
    internal data class RssHit(val source: RssSource, val items: List<NewsSearchTool.NewsItem>)

    /** 一类新闻：Google News 关键词 + 国内直连兜底源。 */
    internal data class NewsCategory(
        val key: String,
        val googleQuery: String,
        val fallbackUrl: String,
    )

    internal val NEWS_CATEGORIES = listOf(
        NewsCategory("domestic", "国内新闻", "$FALLBACK_RSS_BASE/scroll-news.xml"),
        NewsCategory("intl", "国际新闻", "$FALLBACK_RSS_BASE/world.xml"),
        NewsCategory("finance", "财经新闻", "$FALLBACK_RSS_BASE/finance.xml"),
    )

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
        val call = baseClient.newCall(request)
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

    private suspend fun fetchRss(
        source: RssSource,
        now: Long,
        client: OkHttpClient,
        sourceName: String,
        stripSourceSuffix: Boolean = true,
    ): List<NewsSearchTool.NewsItem>? = suspendCancellableCoroutine { cont ->
        val request = Request.Builder()
            .url(source.url)
            .header("User-Agent", RSS_UA)
            .header("Accept", "application/rss+xml, application/xml, text/xml")
            .get()
            .build()
        val call = client.newCall(request)
        cont.invokeOnCancellation { runCatching { call.cancel() } }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                // 已有胜者时这个源是被我们取消的，不算失败（否则日志全是假警报）。
                if (call.isCanceled()) return
                AppLogger.warning(TAG, "rss $sourceName failed: ${e.javaClass.simpleName}")
                if (cont.isActive) cont.resumeWith(Result.success(null))
            }

            override fun onResponse(call: Call, response: Response) {
                val items = runCatching {
                    response.use { r ->
                        if (!r.isSuccessful) {
                            AppLogger.warning(TAG, "rss $sourceName HTTP ${r.code}")
                            null
                        } else {
                            val xml = r.body?.bytes()?.toString(Charsets.UTF_8).orEmpty()
                            NewsSearchTool.parseRss(xml, stripSourceSuffix)
                                .filter { it.publishedAt in (now - source.windowMs)..(now + FUTURE_SKEW_MS) }
                                .map { if (sourceName == FALLBACK_SOURCE) it.copy(source = FALLBACK_SOURCE) else it }
                                .sortedByDescending { it.publishedAt }
                                .take(NEWS_LIMIT)
                        }
                    }
                }.getOrNull()
                if (cont.isActive) cont.resumeWith(Result.success(items))
            }
        })
    }

    /**
     * 并发发往多个源，先返回非空结果的那个胜出；全部失败或都为空时返回 null。
     *
     * 第 2 个及以后的源晚 [fallbackDelayMs] 起跑：主源正常时它还没开始（主源赢），
     * 主源超时/为空时它顶上，且不必等主源超时耗尽预算。
     */
    internal suspend fun firstNonEmpty(
        sources: List<RssSource>,
        fallbackDelayMs: Long,
        fetch: suspend (RssSource) -> List<NewsSearchTool.NewsItem>?,
    ): RssHit? = coroutineScope {
        if (sources.isEmpty()) return@coroutineScope null
        val winner = CompletableDeferred<RssHit?>()
        val remaining = AtomicInteger(sources.size)
        val jobs = sources.mapIndexed { index, source ->
            async(Dispatchers.IO) {
                try {
                    if (index > 0) delay(fallbackDelayMs)
                    val items = fetch(source)
                    if (!items.isNullOrEmpty()) winner.complete(RssHit(source, items))
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    // 单个源出错不影响其它源
                } finally {
                    if (remaining.decrementAndGet() == 0) winner.complete(null)
                }
            }
        }
        val result = winner.await()
        // 胜者已定，取消还在跑的慢源（不 await 它们，避免拖慢整次抓取）。
        jobs.forEach { runCatching { it.cancel() } }
        result
    }

    private fun googleUrl(query: String): String {
        val encoded = URLEncoder.encode("$query when:1d", StandardCharsets.UTF_8.name())
        return "$RSS_BASE?q=$encoded&hl=zh-CN&gl=CN&ceid=CN:zh-Hans"
    }

    private suspend fun fetchCategory(
        category: NewsCategory,
        now: Long,
        googleClient: OkHttpClient,
        fallbackClient: OkHttpClient,
    ): List<NewsSearchTool.NewsItem>? {
        val primary = RssSource(googleUrl(category.googleQuery), DAY_MS)
        val fallback = RssSource(category.fallbackUrl, FALLBACK_WINDOW_MS)
        val hit = firstNonEmpty(listOf(primary, fallback), FALLBACK_DELAY_MS) { source ->
            if (source.url == primary.url) {
                fetchRss(source, now, googleClient, category.googleQuery)
            } else {
                fetchRss(source, now, fallbackClient, FALLBACK_SOURCE, stripSourceSuffix = false)
            }
        } ?: return null
        val via = if (hit.source == primary) "google" else "fallback"
        AppLogger.info(TAG, "news ${category.key} via=$via count=${hit.items.size}")
        return hit.items
    }

    /**
     * 跨类别去重：同一件事常同时出现在滚动新闻和专频里（兜底源是滚动流，
     * 「特朗普再施压古巴」既在国内又在国际）。专频优先，滚动流靠后。
     *
     * 但去重不能把某个类别整段清空：2027-01-02 实测中新网兜底源的
     * scroll-news.xml（国内）与 world.xml（国际）头条完全相同（前 6 条一致），
     * 国内条目全被当成重复项后 news.domestic 整个键消失，晨报里「国内新闻」
     * 整段不播。所以某类去重后为空时保留它抓到的原始条目——宁可跨类重复
     * 一条标题，也不能让一整段新闻凭空消失。
     */
    internal fun dedupeAcrossCategories(
        domestic: List<NewsSearchTool.NewsItem>?,
        intl: List<NewsSearchTool.NewsItem>?,
        finance: List<NewsSearchTool.NewsItem>?,
    ): Triple<List<NewsSearchTool.NewsItem>?, List<NewsSearchTool.NewsItem>?, List<NewsSearchTool.NewsItem>?> {
        val seen = HashSet<String>()
        fun take(items: List<NewsSearchTool.NewsItem>?): List<NewsSearchTool.NewsItem>? {
            if (items == null) return null
            val valid = items.filter { it.title.isNotBlank() }
            if (valid.isEmpty()) return null
            val kept = valid.filter { seen.add(normalizeTitle(it.title)) }
            return kept.takeIf { it.isNotEmpty() } ?: valid
        }
        val i = take(intl)
        val f = take(finance)
        val d = take(domestic)
        return Triple(d, i, f)
    }

    /** 标题归一化：去掉空白后再比，中新网与 Google 的同一件事写法常常只差空格。 */
    private fun normalizeTitle(title: String): String = title.replace(Regex("\\s+"), "").trim()

    private suspend fun fetchNews(now: Long): JSONObject? = coroutineScope {
        // 两个源都走 App 的网络路由层（Settings > Network 的本地入口）：App 进程内的
        // 裸直连解析不了国内域名（2026-12-29 实测 chinanews 裸连 SocketException，
        // 经本地入口 200），入口侧由它自己的 DNS 出网。
        val googleClient = NetworkHttp.client(NETWORK_TAG, baseClient)
        val fallbackClient = NetworkHttp.client(NETWORK_TAG, fallbackBaseClient)
        val domestic = async(Dispatchers.IO) { fetchCategory(NEWS_CATEGORIES[0], now, googleClient, fallbackClient) }
        val intl = async(Dispatchers.IO) { fetchCategory(NEWS_CATEGORIES[1], now, googleClient, fallbackClient) }
        val finance = async(Dispatchers.IO) { fetchCategory(NEWS_CATEGORIES[2], now, googleClient, fallbackClient) }
        val (d, i, f) = dedupeAcrossCategories(domestic.await(), intl.await(), finance.await())
        newsBlock(d, i, f)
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

    /**
     * 当天缓存是否够完整：国内新闻和国际新闻都要在。
     *
     * [2026-12-29] 的现场就是这个洞：天气和行情抓到了，三条新闻全超时，这份残缺
     * 缓存被当成「今天已经有了」，于是之后每次说早安都播不出新闻。
     */
    fun isComplete(json: String?): Boolean {
        val obj = json
            ?.takeIf { it.isNotBlank() }
            ?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?: return false
        val news = obj.optJSONObject("news") ?: return false
        return hasItems(news, "domestic") && hasItems(news, "intl")
    }

    private fun hasItems(news: JSONObject, key: String): Boolean =
        news.optJSONArray(key)?.length()?.let { it > 0 } == true

    /**
     * 把新抓到的内容并进旧缓存：新值覆盖同名顶层键，旧缓存里这次没抓到的
     * 键（天气/行情/某类新闻）保留。
     */
    fun merge(oldJson: String?, newJson: String): String {
        val fresh = runCatching { JSONObject(newJson) }.getOrNull() ?: return newJson
        val old = oldJson?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return fresh.toString()
        val merged = JSONObject(old.toString())
        fresh.keys().forEach { key -> merged.put(key, fresh.get(key)) }
        return merged.toString()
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

    /** 同一天重抓的冷却：用户连着说几次「早上好」不该每次都重抓一遍。 */
    private const val RETRY_COOLDOWN_MS = 10 * 60 * 1000L
    private val lastRetryAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** 测试用：清掉重试冷却状态。 */
    internal fun resetRetryState() {
        lastRetryAt.clear()
    }

    suspend fun loadOrFetch(
        dir: File,
        dateKey: String,
        fetch: suspend () -> JSONObject?,
    ): MorningBriefLoadResult = mutex.withLock {
        val cached = MorningBriefCache.read(dir, dateKey)
        if (cached != null && MorningBriefCache.isComplete(cached)) {
            return@withLock MorningBriefLoadResult(cached, false)
        }
        // 缓存不完整：冷却期内直接复用旧内容，别每次开口都重抓。
        val nowMs = System.currentTimeMillis()
        if (cached != null && nowMs - (lastRetryAt[dateKey] ?: 0L) < RETRY_COOLDOWN_MS) {
            return@withLock MorningBriefLoadResult(cached, false)
        }
        lastRetryAt[dateKey] = nowMs
        val fresh = try {
            fetch()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
        if (fresh == null) {
            // 重抓失败：仍返回旧缓存（哪怕只有天气和行情），总比什么都不播好。
            return@withLock MorningBriefLoadResult(cached, false)
        }
        val merged = MorningBriefCache.merge(cached, fresh.toString())
        MorningBriefCache.write(dir, dateKey, merged)
        MorningBriefLoadResult(merged, true)
    }
}
