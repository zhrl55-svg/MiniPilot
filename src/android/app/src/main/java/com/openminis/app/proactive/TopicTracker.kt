package com.openminis.app.proactive

import android.content.Context
import com.openminis.app.MinisApp
import com.openminis.app.logging.AppLogger
import com.openminis.app.tools.NewsSearchTool
import com.openminis.app.tools.WebSearchSettings
import com.openminis.app.tools.WebSearchTool
import org.json.JSONArray
import org.json.JSONObject

/**
 * 话题跟踪：从最近与主人的聊天里提取讨论过的话题，定期查一次后续进展，
 * 把结果作为「话题」动态写进本地存储，供动态卡跨天展示。
 *
 * 设计取舍：
 *  - 话题来自本机聊天记录（会话标题 / 最后一条消息），不额外让模型猜；
 *  - 后续内容只来自真实搜索结果（优先免 Key 的新闻 RSS，其次已配置的 Brave
 *    Web Search），搜不到就不生成，不编造；
 *  - 每个话题至少间隔 [TopicFollowUpEngine.REFRESH_INTERVAL_MS] 才重查一次，
 *    一次最多查 [TopicFollowUpEngine.MAX_TOPICS_PER_RUN] 个，避免打开动态卡时
 *    发起大量网络请求；
 *  - 结果持久化在本机 SharedPreferences，跨天/跨进程保留，直到被「少看此类」
 *    或隐藏；不写入任何聊天会话，也不调用模型额度。
 */
data class TopicSessionInput(
    val id: String,
    val title: String?,
    val lastMessage: String?,
    val updatedAt: Long,
)

data class TrackedTopic(
    val id: String,
    val query: String,
    val label: String,
    val sourceSessionId: String?,
    val createdAt: Long,
    val lastCheckedAt: Long = 0L,
)

data class TopicFollowUpInput(
    val id: String,
    val topicId: String,
    val topicLabel: String,
    val title: String,
    val detail: String?,
    val url: String?,
    val publishedAtMs: Long,
    val fetchedAtMs: Long,
    val sourceSessionId: String? = null,
)

data class TopicSearchResult(
    val title: String,
    val detail: String?,
    val url: String?,
    val publishedAtMs: Long,
)

internal object TopicExtractor {

    private const val MAX_TOPICS = 10
    private const val LOOKBACK_MS = 30L * 86_400_000L
    private val GENERIC = setOf(
        "新对话", "新的对话", "new chat", "untitled", "未命名", "你好", "hi", "hello",
        "在吗", "测试", "test", "继续", "谢谢",
    )
    private val WHITESPACE = Regex("\\s+")
    private val PREFIX = Regex("^(请|帮我|帮忙|麻烦|给我|我想|关于|如何|怎么|为什么|能不能|可以|读取|查看|汇总|列出|提取|检查|修复|排查|分析|运行|执行|整理|生成|新建|修改|更新|删除|安装|配置|部署|单字)\\s*")
    private val PUNCT = Regex("^[\\p{Punct}，。！？、；：\\s]+$")
    private val CJK = Regex("[\\u4e00-\\u9fff]")

    /** 合并已有话题和最近会话里提取的新话题；已有话题优先保留。 */
    fun extract(
        sessions: List<TopicSessionInput>,
        now: Long,
        existing: List<TrackedTopic> = emptyList(),
    ): List<TrackedTopic> {
        val out = LinkedHashMap<String, TrackedTopic>()
        existing.sortedByDescending { it.createdAt }.forEach { topic ->
            if (out.size < MAX_TOPICS) out[topic.query.lowercase()] = topic
        }
        sessions
            .filter { it.updatedAt >= now - LOOKBACK_MS }
            .sortedByDescending { it.updatedAt }
            .forEach { session ->
                if (out.size >= MAX_TOPICS) return@forEach
                val raw = session.title?.trim().orEmpty().ifBlank {
                    session.lastMessage?.lineSequence()?.firstOrNull()?.trim().orEmpty()
                }
                val label = cleanLabel(raw) ?: return@forEach
                val query = searchQuery(label)
                if (query.length < 2) return@forEach
                val key = query.lowercase()
                if (out.containsKey(key)) return@forEach
                out[key] = TrackedTopic(
                    id = "topic:" + Integer.toHexString(key.hashCode()),
                    query = query,
                    label = label.take(24),
                    sourceSessionId = session.id,
                    // 话题从那次讨论开始算，之后的新会话才算「后续」。
                    createdAt = session.updatedAt.takeIf { it > 0L } ?: now,
                )
            }
        // 已有话题始终保留在前面，新话题只在空位里补入，避免旧关注被挤掉。
        return out.values.toList().take(MAX_TOPICS)
    }

    internal fun cleanLabel(raw: String): String? {
        val line = raw.lineSequence().firstOrNull()?.replace(WHITESPACE, " ")?.trim().orEmpty()
        if (line.length < 2) return null
        if (line.lowercase() in GENERIC) return null
        if (PUNCT.matches(line)) return null
        // 超过 16 字且带中文的多半是「帮我做某事」的任务标题，不是可跟踪的话题。
        val hasLatin = line.any { it in 'a'..'z' || it in 'A'..'Z' }
        if (line.length > 16 && CJK.containsMatchIn(line) && !hasLatin) return null
        return line.take(24)
    }

    internal fun searchQuery(label: String): String =
        label.replace(PREFIX, "").replace(WHITESPACE, " ").trim().take(24)
}

internal object TopicFollowUpEngine {

    const val REFRESH_INTERVAL_MS = 12L * 3_600_000L
    const val MAX_TOPICS_PER_RUN = 4
    const val MAX_FOLLOWUPS = 120
    private const val MAX_RESULTS_PER_TOPIC = 2

    data class Outcome(
        val topics: List<TrackedTopic>,
        val followUps: List<TopicFollowUpInput>,
        val added: Int,
        val checked: Int,
    )

    suspend fun refresh(
        topics: List<TrackedTopic>,
        existing: List<TopicFollowUpInput>,
        now: Long,
        force: Boolean = false,
        maxTopics: Int = MAX_TOPICS_PER_RUN,
        search: suspend (String) -> List<TopicSearchResult>,
    ): Outcome {
        val due = topics
            .filter { force || it.lastCheckedAt <= 0L || now - it.lastCheckedAt >= REFRESH_INTERVAL_MS }
            .sortedBy { it.lastCheckedAt }
            .take(maxTopics)
        if (due.isEmpty()) return Outcome(topics, existing, 0, 0)

        val updated = topics.toMutableList()
        val merged = existing.toMutableList()
        var added = 0
        for (topic in due) {
            val results = runCatching { search(topic.query) }.getOrDefault(emptyList())
            results.filter { it.title.isNotBlank() }.take(MAX_RESULTS_PER_TOPIC).forEach { r ->
                val url = r.url?.trim()?.takeIf { it.isNotBlank() }
                val id = followUpId(topic.id, url ?: r.title)
                val duplicate = merged.any { it.id == id || (url != null && it.url == url) }
                if (!duplicate) {
                    merged += TopicFollowUpInput(
                        id = id,
                        topicId = topic.id,
                        topicLabel = topic.label,
                        title = r.title.trim().take(120),
                        detail = r.detail?.replace('\n', ' ')?.trim()?.takeIf { it.isNotBlank() }?.take(160),
                        url = url,
                        publishedAtMs = r.publishedAtMs.takeIf { it > 0L } ?: now,
                        fetchedAtMs = now,
                        sourceSessionId = topic.sourceSessionId,
                    )
                    added++
                }
            }
            val idx = updated.indexOfFirst { it.id == topic.id }
            if (idx >= 0) updated[idx] = updated[idx].copy(lastCheckedAt = now)
        }
        val capped = merged.sortedByDescending { it.publishedAtMs }.take(MAX_FOLLOWUPS)
        return Outcome(updated, capped, added, due.size)
    }

    internal fun followUpId(topicId: String, key: String): String =
        "$topicId:" + Integer.toHexString(key.lowercase().hashCode())
}

/**
 * 本机后续动态：之后又有会话聊到同一个话题时，生成一条「继续讨论」动态。
 * 不依赖网络，搜索不可用时也能体现 agent 在跟踪讨论过的话题。
 */
internal object TopicLocalFollowUpBuilder {

    fun build(
        topics: List<TrackedTopic>,
        sessions: List<TopicSessionInput>,
        now: Long,
        maxPerTopic: Int = 2,
    ): List<TopicFollowUpInput> {
        val out = ArrayList<TopicFollowUpInput>()
        for (topic in topics) {
            val needle = topic.query.lowercase()
            if (needle.length < 2) continue
            sessions
                .asSequence()
                .filter { it.id != topic.sourceSessionId }
                .filter { it.updatedAt > topic.createdAt && it.updatedAt <= now }
                .filter { s ->
                    val text = (s.title.orEmpty() + " " + s.lastMessage.orEmpty()).lowercase()
                    text.contains(needle)
                }
                .sortedByDescending { it.updatedAt }
                .take(maxPerTopic)
                .forEach { s ->
                    val sessionTitle = s.title?.trim()?.takeIf { it.isNotBlank() }
                        ?: s.lastMessage?.lineSequence()?.firstOrNull()?.trim()?.take(24)?.takeIf { it.isNotBlank() }
                        ?: "后续讨论"
                    out += TopicFollowUpInput(
                        id = "local:${topic.id}:${s.id}",
                        topicId = topic.id,
                        topicLabel = topic.label,
                        title = "继续讨论：$sessionTitle",
                        detail = "你在之后又聊到了「${topic.label}」",
                        url = null,
                        publishedAtMs = s.updatedAt,
                        fetchedAtMs = now,
                        sourceSessionId = s.id,
                    )
                }
        }
        return out
    }
}

object TopicTracker {

    private const val TAG = "TopicTracker"
    private const val PREFS = "topic_tracker"
    private const val KEY_TOPICS = "topics_json"
    private const val KEY_FOLLOWUPS = "followups_json"
    private const val KEY_NEWS_BACKOFF = "news_backoff_until"
    private const val NEWS_BACKOFF_MS = 6L * 3_600_000L

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun loadTopics(context: Context): List<TrackedTopic> =
        runCatching { decodeTopics(prefs(context).getString(KEY_TOPICS, null).orEmpty()) }
            .getOrDefault(emptyList())

    fun loadFollowUps(context: Context): List<TopicFollowUpInput> =
        runCatching { decodeFollowUps(prefs(context).getString(KEY_FOLLOWUPS, null).orEmpty()) }
            .getOrDefault(emptyList())

    private fun saveTopics(context: Context, topics: List<TrackedTopic>) {
        runCatching { prefs(context).edit().putString(KEY_TOPICS, encodeTopics(topics)).apply() }
    }

    private fun saveFollowUps(context: Context, followUps: List<TopicFollowUpInput>) {
        runCatching { prefs(context).edit().putString(KEY_FOLLOWUPS, encodeFollowUps(followUps)).apply() }
    }

    /**
     * 刷新到期的话题并持久化结果。返回是否有新增后续动态（调用方可据此刷新界面）。
     * 调用方应在 IO 线程执行。
     */
    suspend fun refreshIfDue(context: Context, now: Long = System.currentTimeMillis()): Boolean {
        val app = context.applicationContext
        val stored = loadTopics(app)
        val sessions = runCatching { readSessions(app) }.getOrDefault(emptyList())
        val topics = TopicExtractor.extract(sessions, now, stored)
        saveTopics(app, topics)
        val existing = loadFollowUps(app)
        val local = TopicLocalFollowUpBuilder.build(topics, sessions, now)
        val known = existing.map { it.id }.toMutableSet()
        val newLocal = local.filter { known.add(it.id) }
        val outcome = TopicFollowUpEngine.refresh(
            topics = topics,
            existing = existing + newLocal,
            now = now,
            search = { query -> searchTopic(app, query, now) },
        )
        saveTopics(app, outcome.topics)
        if (outcome.checked > 0 || newLocal.isNotEmpty()) saveFollowUps(app, outcome.followUps)
        if (outcome.checked > 0 || outcome.added > 0 || newLocal.isNotEmpty()) {
            AppLogger.info(
                TAG,
                "refresh checked=${outcome.checked} added=${outcome.added} local=${newLocal.size} topics=${outcome.topics.size}",
            )
        }
        return outcome.added > 0 || newLocal.isNotEmpty()
    }

    private suspend fun readSessions(app: Context): List<TopicSessionInput> {
        val repo = (app as? MinisApp)?.chatRepositoryOrNull ?: return emptyList()
        val sessions = repo.dao.listSessions()
        return sessions
            .filter { !it.isChild }
            .map { TopicSessionInput(it.id, it.title, it.lastMessage, it.updatedAt) }
    }

    private suspend fun searchTopic(context: Context, query: String, now: Long): List<TopicSearchResult> {
        // 配了 Brave Key 时优先用网页搜索：对中文/长查询更稳，也更接近「后续内容」。
        val key = WebSearchSettings.apiKey(context)
        if (key.isNotBlank()) {
            val web = runCatching { WebSearchTool.searchWithKey(key, query) }
                .getOrNull()
                .orEmpty()
            if (web.isNotEmpty()) {
                return web.map {
                    TopicSearchResult(
                        title = it.title,
                        detail = it.description.ifBlank { null },
                        url = it.url,
                        publishedAtMs = System.currentTimeMillis(),
                    )
                }
            }
        }
        // 新闻源在部分网络（如国内直连 Google News）不可达：失败后 6 小时内不再重试，
        // 避免每次打开动态卡都为每个话题等一次超时。
        val backoffUntil = runCatching { prefs(context).getLong(KEY_NEWS_BACKOFF, 0L) }.getOrDefault(0L)
        if (now < backoffUntil) return emptyList()
        val news = runCatching { NewsSearchTool.searchItems(query, range = "7d", limit = 3, now = now) }
            .getOrNull()
        if (news == null) {
            runCatching {
                prefs(context).edit().putLong(KEY_NEWS_BACKOFF, now + NEWS_BACKOFF_MS).apply()
            }
            return emptyList()
        }
        return news.map {
            TopicSearchResult(
                title = it.title,
                detail = it.description.ifBlank { null },
                url = it.link,
                publishedAtMs = it.publishedAt,
            )
        }
    }

    internal fun encodeTopics(topics: List<TrackedTopic>): String {
        val arr = JSONArray()
        topics.forEach { t ->
            arr.put(
                JSONObject().apply {
                    put("id", t.id)
                    put("query", t.query)
                    put("label", t.label)
                    if (t.sourceSessionId != null) put("sourceSessionId", t.sourceSessionId)
                    put("createdAt", t.createdAt)
                    put("lastCheckedAt", t.lastCheckedAt)
                },
            )
        }
        return arr.toString()
    }

    internal fun decodeTopics(json: String): List<TrackedTopic> {
        if (json.isBlank()) return emptyList()
        val arr = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        val out = ArrayList<TrackedTopic>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id").takeIf { it.isNotBlank() } ?: continue
            val query = o.optString("query").takeIf { it.isNotBlank() } ?: continue
            out += TrackedTopic(
                id = id,
                query = query,
                label = o.optString("label").ifBlank { query },
                sourceSessionId = o.optString("sourceSessionId").takeIf { it.isNotBlank() },
                createdAt = o.optLong("createdAt"),
                lastCheckedAt = o.optLong("lastCheckedAt"),
            )
        }
        return out
    }

    internal fun encodeFollowUps(items: List<TopicFollowUpInput>): String {
        val arr = JSONArray()
        items.forEach { f ->
            arr.put(
                JSONObject().apply {
                    put("id", f.id)
                    put("topicId", f.topicId)
                    put("topicLabel", f.topicLabel)
                    put("title", f.title)
                    if (f.detail != null) put("detail", f.detail)
                    if (f.url != null) put("url", f.url)
                    put("publishedAtMs", f.publishedAtMs)
                    put("fetchedAtMs", f.fetchedAtMs)
                    if (f.sourceSessionId != null) put("sourceSessionId", f.sourceSessionId)
                },
            )
        }
        return arr.toString()
    }

    internal fun decodeFollowUps(json: String): List<TopicFollowUpInput> {
        if (json.isBlank()) return emptyList()
        val arr = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        val out = ArrayList<TopicFollowUpInput>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id").takeIf { it.isNotBlank() } ?: continue
            val title = o.optString("title").takeIf { it.isNotBlank() } ?: continue
            out += TopicFollowUpInput(
                id = id,
                topicId = o.optString("topicId"),
                topicLabel = o.optString("topicLabel").ifBlank { "话题" },
                title = title,
                detail = o.optString("detail").takeIf { it.isNotBlank() },
                url = o.optString("url").takeIf { it.isNotBlank() },
                publishedAtMs = o.optLong("publishedAtMs"),
                fetchedAtMs = o.optLong("fetchedAtMs"),
                sourceSessionId = o.optString("sourceSessionId").takeIf { it.isNotBlank() },
            )
        }
        return out
    }
}
