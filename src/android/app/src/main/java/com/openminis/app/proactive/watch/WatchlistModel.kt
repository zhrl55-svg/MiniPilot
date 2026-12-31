package com.openminis.app.proactive.watch

import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.regex.Pattern

/**
 * 「关注清单」的数据模型、调度规则与探测逻辑。
 *
 * 机制硬编码在 App 源码里（常驻检查，不依赖 minis-scheduled 定时任务），
 * 条目全部来自 `/var/minis/shared/proactive/watchlist.json`——加/删/改条目
 * 不需要重新编译装机。
 *
 * 每个条目除人读字段（title/watch/check/change_rule）外，带一个结构化
 * `probe` 对象告诉 App「怎么得到实际状态」：
 *
 * ```
 * "probe": { "kind": "file", "path": "/var/minis/shared/proactive/probe.txt",
 *            "mode": "contains", "pattern": "已恢复" }
 * ```
 *
 * 支持的类型：
 *  - kind=file  mode=sha256（默认）| contains | exists
 *  - kind=http  mode=sha256 | contains，timeoutSec 默认 8
 *
 * path 可以含 `{date}`（当天 YYYY-MM-DD）和文件名里的 `*`（取最新修改的匹配文件）。
 * 同一 kind/mode 产出同一套状态串，和 last_state 比较判断有没有变化。
 */
data class WatchProbe(
    val kind: String,
    val mode: String,
    val path: String? = null,
    val url: String? = null,
    val pattern: String? = null,
    val timeoutSec: Int = DEFAULT_TIMEOUT_SEC,
) {
    val supported: Boolean
        get() = when (kind) {
            KIND_FILE -> mode in FILE_MODES && !path.isNullOrBlank() &&
                (mode != MODE_CONTAINS || !pattern.isNullOrBlank())
            KIND_HTTP -> mode in HTTP_MODES && !url.isNullOrBlank() &&
                (mode != MODE_CONTAINS || !pattern.isNullOrBlank())
            else -> false
        }

    companion object {
        const val KIND_FILE = "file"
        const val KIND_HTTP = "http"
        const val MODE_SHA256 = "sha256"
        const val MODE_CONTAINS = "contains"
        const val MODE_EXISTS = "exists"
        const val DEFAULT_TIMEOUT_SEC = 8
        val FILE_MODES = setOf(MODE_SHA256, MODE_CONTAINS, MODE_EXISTS)
        val HTTP_MODES = setOf(MODE_SHA256, MODE_CONTAINS)
    }
}

data class WatchItem(
    val id: String,
    val title: String,
    val watch: String,
    val check: String,
    val frequency: String,
    val changeRule: String,
    val status: String,
    val lastState: String,
    val lastChecked: String,
    val probe: WatchProbe?,
) {
    val isActive: Boolean get() = status.trim().lowercase() == STATUS_ACTIVE

    /** 只有 active、有 id、且带受支持 probe 的条目才会被定时调度与检查。 */
    val isCheckable: Boolean get() = isActive && id.isNotBlank() && probe?.supported == true

    companion object {
        const val STATUS_ACTIVE = "active"
    }
}

data class WatchlistSnapshot(
    val items: List<WatchItem>,
    val notifySession: String?,
    val parseError: String? = null,
) {
    /** 投递目标：清单顶层 notify_session 可覆盖默认的「主动汇报」会话。 */
    val reportSessionId: String
        get() = notifySession?.takeIf { it.isNotBlank() } ?: WatchlistCodec.DEFAULT_REPORT_SESSION_ID
}

object WatchlistCodec {

    /** 默认落点：App 里的「主动汇报」会话（与 13:00/21:15 巡检同一会话）。 */
    const val DEFAULT_REPORT_SESSION_ID = "91fad55e-d156-4684-a841-e1c96ef7044d"

    fun parse(json: String): WatchlistSnapshot {
        val root = try {
            JSONObject(json)
        } catch (t: Throwable) {
            return WatchlistSnapshot(emptyList(), null, "invalid json: ${t.message}")
        }
        val items = mutableListOf<WatchItem>()
        val arr = root.optJSONArray("items")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val probeObj = o.optJSONObject("probe")
                val probe = probeObj?.let { parseProbe(it) }
                items += WatchItem(
                    id = str(o, "id"),
                    title = str(o, "title"),
                    watch = str(o, "watch"),
                    check = str(o, "check"),
                    frequency = str(o, "frequency"),
                    changeRule = str(o, "change_rule"),
                    status = str(o, "status"),
                    lastState = str(o, "last_state"),
                    lastChecked = str(o, "last_checked"),
                    probe = probe,
                )
            }
        }
        val notify = str(root, "notify_session").ifBlank { str(root, "report_session").ifBlank { null } }
        return WatchlistSnapshot(items, notify, null)
    }

    private fun parseProbe(o: JSONObject): WatchProbe = WatchProbe(
        kind = str(o, "kind").trim().lowercase(),
        mode = str(o, "mode").trim().lowercase().ifBlank { WatchProbe.MODE_SHA256 },
        path = str(o, "path").ifBlank { null },
        url = str(o, "url").ifBlank { null },
        pattern = str(o, "pattern").ifBlank { null },
        timeoutSec = if (o.has("timeoutSec") && !o.isNull("timeoutSec")) o.optInt("timeoutSec", WatchProbe.DEFAULT_TIMEOUT_SEC) else WatchProbe.DEFAULT_TIMEOUT_SEC,
    )

    /**
     * 把某条目的 last_state（非空才写）与 last_checked 写回原始 JSON 文本，
     * 其余字段原样保留；找不到条目返回 null。
     */
    fun updateItem(
        json: String,
        id: String,
        lastState: String?,
        lastChecked: String?,
        nowIso: String,
    ): String? {
        val root = try {
            JSONObject(json)
        } catch (t: Throwable) {
            return null
        }
        val arr = root.optJSONArray("items") ?: return null
        var found: JSONObject? = null
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (str(o, "id") == id) {
                found = o
                break
            }
        }
        val target = found ?: return null
        if (lastState != null) target.put("last_state", lastState)
        if (lastChecked != null) target.put("last_checked", lastChecked)
        root.put("updated", nowIso)
        return root.toString(2)
    }

    internal fun str(o: JSONObject, key: String): String =
        if (!o.has(key) || o.isNull(key)) "" else o.optString(key, "")
}

/** 频率分档、到期判定、状态比较——全是纯函数。 */
object WatchSchedule {

    const val HOURLY_MS = 3_600_000L
    const val DAILY_MS = 86_400_000L
    const val WEEKLY_MS = 604_800_000L

    /** hourly / daily / weekly；未知频率按 daily 兜底。 */
    fun intervalMs(frequency: String): Long = when (frequency.trim().lowercase()) {
        "hourly" -> HOURLY_MS
        "daily" -> DAILY_MS
        "weekly" -> WEEKLY_MS
        else -> DAILY_MS
    }

    fun parseCheckedAt(raw: String?): Long? = raw?.trim()?.takeIf { it.isNotEmpty() }?.let { s ->
        runCatching { OffsetDateTime.parse(s).toInstant().toEpochMilli() }.getOrNull()
            ?: runCatching { Instant.parse(s).toEpochMilli() }.getOrNull()
    }

    fun formatCheckedAt(nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(
            Instant.ofEpochMilli(nowMs).atZone(zone).toOffsetDateTime().withNano(0),
        )

    /**
     * 条目下次应检查的时间。没有 last_checked（新加的条目）视为立即到期。
     */
    fun dueAtMs(item: WatchItem, now: Long): Long {
        val checked = parseCheckedAt(item.lastChecked) ?: return now
        return checked + intervalMs(item.frequency)
    }

    fun isDue(item: WatchItem, now: Long): Boolean = dueAtMs(item, now) <= now

    /** 所有可检查 active 条目的最早到期时间；没有可检查条目返回 null。 */
    fun nextDueMs(items: List<WatchItem>, now: Long): Long? =
        items.asSequence().filter { it.isCheckable }.map { dueAtMs(it, now) }.minOrNull()

    enum class Transition { BASELINE, UNCHANGED, CHANGED }

    fun normalizeState(raw: String?): String =
        raw.orEmpty().trim().lowercase().replace(WHITESPACE, " ")

    /**
     * 上次状态为空 → 首次基线（只记录不打扰）；规范化后相等 → 无变化；
     * 否则 → 有变化。
     */
    fun classify(previous: String?, actual: String): Transition {
        val p = normalizeState(previous)
        if (p.isEmpty()) return Transition.BASELINE
        return if (p == normalizeState(actual)) Transition.UNCHANGED else Transition.CHANGED
    }

    private val WHITESPACE = Regex("\\s+")
}

/**
 * 探测求值：把 probe + 本机文件/网络变成一个可比较的状态串。
 * 纯 Java（除 org.json 解析外不依赖 Android），方便 JVM 单测。
 */
object WatchProbeEvaluator {

    private const val MAX_TEXT_BYTES = 2 * 1024 * 1024
    private const val MAX_HTTP_BYTES = 1_048_576
    private const val MAX_STATE_DETAIL = 80
    const val STATE_MISSING = "missing"
    const val STATE_PRESENT = "present"
    const val STATE_NO_MATCH = "no-match"
    const val STATE_MATCH = "match"

    /** 把 `/var/minis/...` 全局挂载路径映射回宿主 filesDir 下的真实目录。 */
    fun resolveHostPath(filesDir: File, linuxPath: String): File? {
        if (linuxPath.split('/').any { it == ".." }) return null
        val globals = listOf("shared", "memory", "skills", "harness", "mcp-servers")
        for (sub in globals) {
            val prefix = "/var/minis/$sub"
            if (linuxPath == prefix || linuxPath.startsWith("$prefix/")) {
                val rel = linuxPath.removePrefix(prefix).removePrefix("/")
                val base = File(filesDir, "minis-global/$sub")
                return if (rel.isEmpty()) base else File(base, rel)
            }
        }
        return null
    }

    /** 展开 `{date}` 为本地日期 YYYY-MM-DD。 */
    fun expandPlaceholders(path: String, now: Long, zone: ZoneId): String =
        path.replace("{date}", Instant.ofEpochMilli(now).atZone(zone).toLocalDate().toString())

    /**
     * 求一个条目当前状态。file 探测的「文件不存在」是确定状态 `missing`；
     * http 网络失败抛异常，由调用方按错误处理（不更新 last_state）。
     *
     * @param httpGet 可注入，测试用；生产走 [fetchHttp]。
     */
    fun evaluate(
        probe: WatchProbe,
        filesDir: File,
        now: Long,
        zone: ZoneId,
        httpGet: (String, Int) -> ByteArray = ::fetchHttp,
    ): String = when (probe.kind) {
        WatchProbe.KIND_FILE -> {
            val raw = expandPlaceholders(probe.path.orEmpty(), now, zone)
            val host = resolveHostPath(filesDir, raw)
            val file = host?.let { pickFile(it) }
            if (file == null || !file.isFile) {
                STATE_MISSING
            } else {
                when (probe.mode) {
                    WatchProbe.MODE_EXISTS -> STATE_PRESENT
                    WatchProbe.MODE_SHA256 -> "sha256:" + sha256Prefix(file.readBytes())
                    WatchProbe.MODE_CONTAINS -> {
                        // API 31 has no InputStream.readNBytes — read in a bounded loop.
                        val bytes = file.inputStream().use { readBounded(it, MAX_TEXT_BYTES) }
                        stateForText(bytes, probe.pattern.orEmpty())
                    }
                    else -> throw IllegalArgumentException("unsupported file probe mode: ${probe.mode}")
                }
            }
        }
        WatchProbe.KIND_HTTP -> {
            val timeout = probe.timeoutSec.coerceIn(1, 30)
            val bytes = httpGet(probe.url.orEmpty(), timeout)
            when (probe.mode) {
                WatchProbe.MODE_SHA256 -> "sha256:" + sha256Prefix(bytes)
                WatchProbe.MODE_CONTAINS -> stateForText(bytes, probe.pattern.orEmpty())
                else -> throw IllegalArgumentException("unsupported http probe mode: ${probe.mode}")
            }
        }
        else -> throw IllegalArgumentException("unsupported probe kind: ${probe.kind}")
    }

    /**
     * 含 `*` 的路径在父目录里挑最新修改的匹配文件；否则原样返回。
     */
    fun pickFile(file: File): File? {
        val name = file.name
        if (!name.contains('*')) return if (file.exists()) file else null
        val dir = file.parentFile ?: return null
        val regex = globToRegex(name)
        val candidates = dir.listFiles()?.filter { it.isFile && regex.matches(it.name) } ?: return null
        return candidates.maxWithOrNull(compareBy<File> { it.lastModified() }.thenBy { it.name })
    }

    private fun globToRegex(glob: String): Regex {
        val sb = StringBuilder("^")
        for (c in glob) {
            when (c) {
                '*' -> sb.append(".*")
                '.', '(', ')', '+', '|', '^', '$', '@', '%', '\\', '[', ']', '{', '}', '?' -> sb.append('\\').append(c)
                else -> sb.append(c)
            }
        }
        sb.append("$")
        return Regex(sb.toString())
    }

    /** 文本探测：命中 → `match` / `match:<第一捕获组>`；未命中 → `no-match`。 */
    fun stateForText(bytes: ByteArray, pattern: String): String {
        val text = String(bytes, Charsets.UTF_8)
        val m = Pattern.compile(pattern, Pattern.MULTILINE).matcher(text)
        if (!m.find()) return STATE_NO_MATCH
        val detail = if (m.groupCount() >= 1) m.group(1)?.trim().orEmpty() else ""
        return if (detail.isEmpty()) STATE_MATCH else "$STATE_MATCH:${detail.take(MAX_STATE_DETAIL)}"
    }

    fun sha256Prefix(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }.take(12)
    }

    /**
     * 生产用 HTTP GET：走 App 自己的网络路由（Settings > Network 的 default
     * 分类，未配置时等价于原来的 HttpURLConnection），仅 2xx 算成功，最多读 1 MiB。
     */
    fun fetchHttp(url: String, timeoutSec: Int): ByteArray {
        val ms = timeoutSec * 1000
        com.openminis.app.network.NetworkUrlRequest.open(
            tag = com.openminis.app.network.NetworkHttp.DEFAULT_TAG,
            url = url,
            method = "GET",
            headers = mapOf("User-Agent" to "MiniPilot-Watch/1.0"),
            connectTimeoutMs = ms,
            readTimeoutMs = ms,
        ).use { resp ->
            if (resp.code !in 200..299) throw java.io.IOException("HTTP ${resp.code}")
            return resp.body().use { readBounded(it, MAX_HTTP_BYTES) }
        }
    }

    /** Read at most [max] bytes from [input] without relying on API-33 readNBytes. */
    fun readBounded(input: java.io.InputStream, max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (total < max) {
            val n = input.read(buf, 0, minOf(buf.size, max - total))
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }
}
