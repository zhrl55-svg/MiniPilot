package com.openminis.app.proactive.patrol

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 「主动巡检」的配置模型。配置在 `/var/minis/shared/proactive/patrol.json`
 * （宿主 `filesDir/minis-global/shared/proactive/patrol.json`），每次巡检前
 * 重新读取——改节奏、目标会话、开关、规则文件都不用重编译。
 *
 * 规则文本本身不放在这里：默认读 `/var/minis/shared/proactive/prompt.md`
 * （手机侧现有巡检规则原文，可直接改），可用 `rules_file` 指向别的文件。
 */
data class PatrolConfig(
    val enabled: Boolean = true,
    val times: List<String> = DEFAULT_TIMES,
    val notifySession: String = DEFAULT_REPORT_SESSION_ID,
    val rulesFile: String = DEFAULT_RULES_FILE,
    val maxBodyLines: Int = DEFAULT_MAX_LINES,
    val excludedTopics: List<String> = DEFAULT_EXCLUDED,
    val readonlyProbes: List<PatrolReadonlyProbe> = emptyList(),
    /** 判断用的模型条目 id（"<providerInstanceId>/<modelId>"），按顺序先试；空 = 走内置候选顺序。 */
    val judgeModels: List<String> = emptyList(),
) {
    companion object {
        const val DEFAULT_REPORT_SESSION_ID = "91fad55e-d156-4684-a841-e1c96ef7044d"
        const val DEFAULT_RULES_FILE = "/var/minis/shared/proactive/prompt.md"
        const val DEFAULT_MAX_LINES = 6
        val DEFAULT_TIMES = listOf("09:00", "21:00")
        val DEFAULT_EXCLUDED = listOf(
            "M4 火车票监控", "商汤小浣熊", "MiniMax Agent 签到", "壁挂炉水压",
            "微信真人早安", "微信真人晚安", "A股", "self-improve", "magpie",
        )
    }
}

/** 只读、可自动执行的小检查：巡检前由 App 自己跑完，结果并入 digest 供判断。 */
data class PatrolReadonlyProbe(
    val id: String,
    val title: String,
    val probe: com.openminis.app.proactive.watch.WatchProbe,
)

object PatrolConfigCodec {

    fun parse(json: String): PatrolConfig {
        val root = try {
            JSONObject(json)
        } catch (t: Throwable) {
            return PatrolConfig()
        }
        val times = parseTimes(root.optJSONArray("times")) ?: PatrolConfig.DEFAULT_TIMES
        val excluded = root.optJSONArray("excluded_topics")?.let { arr ->
            buildList { for (i in 0 until arr.length()) arr.optString(i, "").takeIf { it.isNotBlank() }?.let { add(it) } }
        }
        val probes = mutableListOf<PatrolReadonlyProbe>()
        root.optJSONArray("readonly_probes")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val p = parseProbe(o.optJSONObject("probe")) ?: continue
                probes += PatrolReadonlyProbe(
                    id = o.optString("id", "").ifBlank { "probe-$i" },
                    title = o.optString("title", "").ifBlank { o.optString("id", "probe-$i") },
                    probe = p,
                )
            }
        }
        val judgeModels = root.optJSONArray("judge_models")?.let { arr ->
            buildList { for (i in 0 until arr.length()) arr.optString(i, "").trim().takeIf { it.isNotEmpty() }?.let { add(it) } }
        } ?: emptyList()
        return PatrolConfig(
            enabled = if (root.has("enabled")) root.optBoolean("enabled", true) else true,
            times = times,
            notifySession = root.optString("notify_session", "").ifBlank { PatrolConfig.DEFAULT_REPORT_SESSION_ID },
            rulesFile = root.optString("rules_file", "").ifBlank { PatrolConfig.DEFAULT_RULES_FILE },
            maxBodyLines = root.optInt("max_body_lines", PatrolConfig.DEFAULT_MAX_LINES).coerceIn(1, 12),
            excludedTopics = excluded ?: PatrolConfig.DEFAULT_EXCLUDED,
            readonlyProbes = probes,
            judgeModels = judgeModels,
        )
    }

    private fun parseTimes(arr: JSONArray?): List<String>? {
        if (arr == null) return null
        val out = buildList {
            for (i in 0 until arr.length()) {
                val raw = arr.optString(i, "").trim()
                if (PatrolSchedule.parseTimeOfDay(raw) != null) add(raw)
            }
        }.distinct().sortedBy { PatrolSchedule.parseTimeOfDay(it)!! }
        return out.ifEmpty { null }
    }

    private fun parseProbe(o: JSONObject?): com.openminis.app.proactive.watch.WatchProbe? {
        if (o == null) return null
        val probe = com.openminis.app.proactive.watch.WatchProbe(
            kind = o.optString("kind", "").trim().lowercase(),
            mode = o.optString("mode", "").trim().lowercase().ifBlank { "sha256" },
            path = o.optString("path", "").ifBlank { null },
            url = o.optString("url", "").ifBlank { null },
            pattern = o.optString("pattern", "").ifBlank { null },
            timeoutSec = o.optInt("timeoutSec", 8),
        )
        return probe.takeIf { it.supported }
    }
}

/** 规则文本的加载与摘要：改 prompt.md 即生效，不用重编译。 */
object PatrolRules {

    const val BUILTIN_FALLBACK =
        "只有满足以下任一条才允许开口汇报，否则必须静默：A 某任务最近一次结果带 FAIL 信号且此刻仍有意义；" +
            "B 进行中的项目出现新变化或明显停滞；C 有未决问题或需要用户拍板；D 今天出现用户会想知道的新情况。" +
            "不得编造数据；正文不超过 6 行；不得重复汇报已有专门任务播报的主题；宁可静默。" +
            "不值得汇报时只输出一行：巡检 HH:MM：无值得汇报的事项。"

    data class LoadedRules(
        val text: String,
        val sourcePath: String,
        val sha: String,
        val chars: Int,
        val fromFile: Boolean,
    )

    fun load(filesDir: File, rulesFile: String): LoadedRules {
        val host = com.openminis.app.proactive.watch.WatchProbeEvaluator.resolveHostPath(filesDir, rulesFile)
        val text = host?.takeIf { it.isFile }?.let { f ->
            runCatching { f.readText(Charsets.UTF_8) }.getOrNull()
        }?.trim()?.takeIf { it.isNotEmpty() }
        return if (text != null) {
            LoadedRules(text, rulesFile, sha12(text.toByteArray(Charsets.UTF_8)), text.length, true)
        } else {
            LoadedRules(BUILTIN_FALLBACK, rulesFile, sha12(BUILTIN_FALLBACK.toByteArray(Charsets.UTF_8)), BUILTIN_FALLBACK.length, false)
        }
    }

    private fun sha12(bytes: ByteArray): String {
        val d = MessageDigest.getInstance("SHA-256").digest(bytes)
        return d.joinToString("") { "%02x".format(it) }.take(12)
    }
}

/** 巡检节奏：每天在配置的时刻（默认 09:00 / 21:00）各跑一次。 */
object PatrolSchedule {

    private val HHMM = Regex("^(\\d{1,2}):(\\d{2})$")

    fun parseTimeOfDay(raw: String): LocalTime? {
        val m = HHMM.matchEntire(raw.trim()) ?: return null
        val h = m.groupValues[1].toIntOrNull() ?: return null
        val min = m.groupValues[2].toIntOrNull() ?: return null
        if (h !in 0..23 || min !in 0..59) return null
        return LocalTime.of(h, min)
    }

    /** 下一次应巡检的时刻（严格晚于 now）：今天还没到的最近时刻，否则明天的第一个。 */
    fun nextDueMs(times: List<String>, nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): Long {
        val parsed = times.mapNotNull { parseTimeOfDay(it) }.sorted()
        if (parsed.isEmpty()) return nowMs + 12 * 3600_000L
        val now = Instant.ofEpochMilli(nowMs).atZone(zone)
        val today = now.toLocalDate()
        for (t in parsed) {
            val candidate = today.atTime(t).atZone(zone).toInstant().toEpochMilli()
            if (candidate > nowMs) return candidate
        }
        val tomorrow = today.plusDays(1)
        return tomorrow.atTime(parsed.first()).atZone(zone).toInstant().toEpochMilli()
    }

    fun formatTime(ms: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        Instant.ofEpochMilli(ms).atZone(zone).format(DateTimeFormatter.ofPattern("HH:mm"))
}
