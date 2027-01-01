package com.openminis.app.proactive.patrol

import android.content.Context
import com.openminis.app.MinisApp
import com.openminis.app.proactive.watch.WatchProbeEvaluator
import com.openminis.app.scheduled.ScheduledTaskStore
import kotlinx.coroutines.flow.first
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * 巡检输入（digest）：与手机侧 `/var/minis/shared/proactive/digest.py` 的四块
 * 对齐——任务近况（含失败信号）/ 记忆日志标题 / 项目目录变化 / 最近会话——
 * 外加 `[readonly]`（App 自己跑完的只读检查结果）与 `[excluded]`。
 *
 * 只读：不调用 ScheduledTaskManager / ScheduledAgentRunner，仅从
 * ScheduledTaskStore 读出已存的任务行（label / lastFiredAt / 最近结果）。
 */
data class PatrolTaskInput(
    val label: String,
    val firedAtMs: Long?,
    val preview: String,
    val lastRunOk: Boolean? = null,
)

data class PatrolSessionInput(
    val title: String,
    val updatedAtMs: Long,
    val lastMessage: String,
)

data class PatrolReadonlyResult(
    val id: String,
    val title: String,
    val state: String,
    val error: String? = null,
)

object PatrolDigestCodec {

    val FAIL_WORDS = listOf(
        "失败", "FAILED", "报错", "超时", "没发出去", "未完成", "NO-INBOUND",
        "错误", "exception", "error", "中断", "卡住", "blocked",
    )
    private val NEGATION = listOf("无", "没", "不", "已全部", "都已")

    /** 关键词命中且不在否定语境里才算失败信号（与 digest.py 的 _real_hit 一致）。 */
    fun realHit(text: String, word: String): Boolean {
        val low = text.lowercase(Locale.ROOT)
        val w = word.lowercase(Locale.ROOT)
        var start = 0
        while (true) {
            val i = low.indexOf(w, start)
            if (i < 0) return false
            val before = text.substring(maxOf(0, i - 6), i)
            if (NEGATION.none { before.contains(it) }) return true
            start = i + 1
        }
    }

    fun failHits(preview: String): List<String> = FAIL_WORDS.filter { realHit(preview, it) }

    fun clip(s: String, n: Int): String {
        val one = s.replace(Regex("\\s+"), " ").trim()
        return if (one.length > n) one.take(n) + "…" else one
    }

    private fun fmtTime(ms: Long, zone: ZoneId): String =
        Instant.ofEpochMilli(ms).atZone(zone).format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))

    fun taskLines(tasks: List<PatrolTaskInput>, nowMs: Long, zone: ZoneId): List<String> {
        if (tasks.isEmpty()) return listOf("  (无启用任务)")
        return tasks.map { t ->
            val fired = t.firedAtMs
            if (fired == null || fired <= 0) {
                "  - ${t.label} | 从未触发"
            } else {
                val ageH = (nowMs - fired) / 3_600_000.0
                val when_ = fmtTime(fired, zone)
                val hits = failHits(t.preview)
                val flags = buildList {
                    if (hits.isNotEmpty()) add("⚠FAIL信号:${hits.take(3).joinToString(",")}")
                    if (t.lastRunOk == false) add("⚠上次运行未成功")
                }
                val flag = if (flags.isEmpty()) "" else "  " + flags.joinToString(" ")
                if (ageH <= 36) {
                    "  - ${t.label} | $when_$flag | ${clip(t.preview, 110)}"
                } else {
                    "  - ${t.label} | $when_ (${"%.0f".format(Locale.ROOT, ageH / 24)} 天前)$flag"
                }
            }
        }
    }

    fun memoryLines(filesDir: File, nowMs: Long, zone: ZoneId): List<String> {
        val dir = File(filesDir, "minis-global/memory")
        return (0..1).map { off ->
            val day = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate().minusDays(off.toLong()).toString()
            val f = File(dir, "$day.md")
            if (!f.isFile) {
                "  $day: (无日志)"
            } else {
                val titles = runCatching {
                    f.readLines(Charsets.UTF_8).filter { it.startsWith("## ") }.map { it.removePrefix("## ").trim() }
                }.getOrDefault(emptyList())
                "  $day: " + (titles.take(12).joinToString("；").ifEmpty { "(无标题条目)" })
            }
        }
    }

    fun projectLines(filesDir: File, nowMs: Long): List<String> {
        val shared = File(filesDir, "minis-global/shared")
        if (!shared.isDirectory) return listOf("  (目录读取失败)")
        val items = (shared.listFiles() ?: emptyArray())
            .filter { it.isDirectory }
            .mapNotNull { d ->
                val m = runCatching { d.lastModified() }.getOrNull() ?: return@mapNotNull null
                val ageD = (nowMs - m) / 86_400_000.0
                if (ageD <= 3.0) Triple(m, d.name, ageD) else null
            }
            .sortedByDescending { it.first }
        if (items.isEmpty()) return listOf("  (近 3 天无变化)")
        return items.take(12).map { (_, name, age) -> "  - $name | ${"%.1f".format(Locale.ROOT, age)} 天前变化" }
    }

    fun sessionLines(sessions: List<PatrolSessionInput>, zone: ZoneId): List<String> {
        if (sessions.isEmpty()) return listOf("  (无会话)")
        return sessions.take(10).map { s ->
            "  - ${clip(s.title.ifBlank { "(无标题)" }, 40)} | 最后活跃 ${fmtTime(s.updatedAtMs, zone)} | ${clip(s.lastMessage, 60)}"
        }
    }

    fun readonlyLines(results: List<PatrolReadonlyResult>): List<String> = results.map { r ->
        if (r.error != null) "  - ${r.title} | 检查出错：${clip(r.error, 80)}"
        else "  - ${r.title} | 检查结果：${clip(r.state, 80)}"
    }

    fun build(
        nowMs: Long,
        zone: ZoneId,
        tasks: List<String>,
        memory: List<String>,
        projects: List<String>,
        sessions: List<String>,
        readonly: List<String>,
        excluded: List<String>,
    ): String {
        val now = Instant.ofEpochMilli(nowMs).atZone(zone)
        val dayOfWeek = now.dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, Locale.ENGLISH)
        val sb = StringBuilder()
        sb.append("[now] ").append(now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))).append(" (").append(dayOfWeek).append(")\n")
        sb.append("[tasks]\n"); tasks.forEach { sb.append(it).append('\n') }
        sb.append("[memory]\n"); memory.forEach { sb.append(it).append('\n') }
        sb.append("[projects]\n"); projects.forEach { sb.append(it).append('\n') }
        sb.append("[sessions]\n"); sessions.forEach { sb.append(it).append('\n') }
        if (readonly.isNotEmpty()) {
            sb.append("[readonly]\n"); readonly.forEach { sb.append(it).append('\n') }
        }
        sb.append("[excluded] 已有专门任务播报，禁止重复汇报：").append(excluded.joinToString("、")).append('\n')
        return sb.toString().trimEnd('\n')
    }
}

/** 从 App 本机读四块输入；只读，不做任何模型调用。 */
object PatrolInputGatherer {

    suspend fun gather(
        app: Context,
        nowMs: Long,
        zone: ZoneId,
        config: PatrolConfig,
    ): String {
        val filesDir = app.filesDir
        val tasks = runCatching {
            ScheduledTaskStore(app).all().filter { it.enabled }.map { t ->
                PatrolTaskInput(
                    label = t.label.ifBlank { t.id.take(8) },
                    firedAtMs = t.lastFiredAt,
                    preview = t.lastResultPreview.orEmpty(),
                    lastRunOk = t.runHistory.lastOrNull()?.ok,
                )
            }
        }.getOrElse { emptyList() }
        val sessions = runCatching {
            val minis = app as? MinisApp
            val repo = minis?.chatRepositoryOrNull
            repo?.observeSessions()?.first().orEmpty()
                .filter { it.parentSessionId == null }
                .sortedByDescending { it.updatedAt }
                .map { PatrolSessionInput(it.title.orEmpty(), it.updatedAt, it.lastMessage.orEmpty()) }
        }.getOrElse { emptyList() }
        return PatrolDigestCodec.build(
            nowMs = nowMs,
            zone = zone,
            tasks = PatrolDigestCodec.taskLines(tasks, nowMs, zone),
            memory = PatrolDigestCodec.memoryLines(filesDir, nowMs, zone),
            projects = PatrolDigestCodec.projectLines(filesDir, nowMs),
            sessions = PatrolDigestCodec.sessionLines(sessions, zone),
            readonly = emptyList(),
            excluded = config.excludedTopics,
        )
    }

    /** 执行配置里的只读检查（file/http 探针），返回结果行。失败如实标记，不编造。 */
    fun runReadonlyProbes(
        filesDir: File,
        probes: List<PatrolReadonlyProbe>,
        nowMs: Long,
        zone: ZoneId,
        evaluate: (com.openminis.app.proactive.watch.WatchProbe, File, Long, ZoneId) -> String =
            { p, dir, n, z -> WatchProbeEvaluator.evaluate(p, dir, n, z) },
    ): List<PatrolReadonlyResult> = probes.map { p ->
        try {
            PatrolReadonlyResult(p.id, p.title, evaluate(p.probe, filesDir, nowMs, zone))
        } catch (t: Throwable) {
            PatrolReadonlyResult(p.id, p.title, "", t.message ?: t.javaClass.simpleName)
        }
    }

    /** 把 [readonly] 段落插进 digest（在 [excluded] 之前）。 */
    fun withReadonly(digest: String, results: List<PatrolReadonlyResult>): String {
        if (results.isEmpty()) return digest
        val block = "[readonly]\n" + PatrolDigestCodec.readonlyLines(results).joinToString("\n")
        val marker = "\n[excluded]"
        val idx = digest.indexOf(marker)
        return if (idx < 0) "$digest\n$block" else digest.substring(0, idx) + "\n" + block + digest.substring(idx)
    }
}
