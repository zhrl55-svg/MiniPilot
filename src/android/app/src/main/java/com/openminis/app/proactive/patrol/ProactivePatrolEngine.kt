package com.openminis.app.proactive.patrol

import android.content.Context
import com.openminis.app.MinisApp
import com.openminis.app.logging.AppLogger
import com.openminis.app.service.SessionUnreadStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean

/** patrol.json 的读取（每次巡检前重读，改配置不用重编译）。 */
object PatrolConfigStore {
    const val RELATIVE_PATH = "minis-global/shared/proactive/patrol.json"

    fun file(context: Context): File = File(context.applicationContext.filesDir, RELATIVE_PATH)

    fun load(context: Context): PatrolConfig {
        val f = file(context)
        if (!f.isFile) return PatrolConfig()
        return runCatching { PatrolConfigCodec.parse(f.readText(Charsets.UTF_8)) }
            .onFailure { AppLogger.warning("ProactivePatrol", "patrol.json unreadable: ${it.message}") }
            .getOrDefault(PatrolConfig())
    }
}

/**
 * 「主动巡检」执行器：
 *  1. 读 patrol.json（开关 / 节奏 / 目标会话 / 规则文件 / 排除主题 / 只读检查）；
 *  2. 只读采集四块输入（任务近况 / 记忆日志 / 项目目录 / 最近会话），并执行
 *     配置里的只读检查（App 自己查完再报）；
 *  3. 单轮无工具模型调用，按可改的规则文本判断「值不值得汇报」；
 *  4. 值得 → 本地通知 + 往「主动汇报」会话投一条 ≤max_lines 行的短消息；
 *     不值得 → 完全静默，只把「本次为什么没说」写进状态。
 *
 * 与 minis-scheduled 无关：不引用 ScheduledTaskManager / ScheduledAgentRunner /
 * HeadlessChatRunner；任务结果只从 ScheduledTaskStore 只读出来。
 */
object ProactivePatrolEngine {

    private const val TAG = "ProactivePatrol"

    private val running = AtomicBoolean(false)

    data class RunResult(
        val atMs: Long,
        val source: String,
        val busy: Boolean = false,
        val skipped: Boolean = false,
        val decision: String = "",
        val conclusion: String = "",
        val reason: String = "",
        val report: Boolean = false,
        val lines: Int = 0,
        val notified: Boolean = false,
        val messageDelivered: Boolean = false,
        val sessionId: String = "",
        val digestBytes: Int = 0,
        val rulesPath: String = "",
        val rulesSha: String = "",
        val rulesChars: Int = 0,
        val readonlyCount: Int = 0,
        val error: String = "",
        val nextDueAtMs: Long = 0L,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("atMs", atMs)
            .put("source", source)
            .put("busy", busy)
            .put("skipped", skipped)
            .put("decision", decision)
            .put("conclusion", conclusion)
            .put("reason", reason)
            .put("report", report)
            .put("lines", lines)
            .put("notified", notified)
            .put("messageDelivered", messageDelivered)
            .put("sessionId", sessionId)
            .put("digestBytes", digestBytes)
            .put("rulesPath", rulesPath)
            .put("rulesSha", rulesSha)
            .put("rulesChars", rulesChars)
            .put("readonlyCount", readonlyCount)
            .put("error", error)
            .put("nextDueAtMs", nextDueAtMs)
    }

    const val DECISION_REPORTED = "reported"
    const val DECISION_SILENT = "silent"
    const val DECISION_ERROR = "error"
    const val DECISION_DISABLED = "disabled"

    /** 只读采集 + 规则加载，不调模型；给 debug.digest 与引擎共用。 */
    suspend fun buildDigestAndRules(
        app: Context,
        now: Long,
        zone: ZoneId,
        config: PatrolConfig,
    ): Triple<String, PatrolRules.LoadedRules, List<PatrolReadonlyResult>> {
        val digest = PatrolInputGatherer.gather(app, now, zone, config)
        val rules = PatrolRules.load(app.filesDir, config.rulesFile)
        val readonly = PatrolInputGatherer.runReadonlyProbes(app.filesDir, config.readonlyProbes, now, zone)
        return Triple(PatrolInputGatherer.withReadonly(digest, readonly), rules, readonly)
    }

    suspend fun runDue(
        context: Context,
        now: Long = System.currentTimeMillis(),
        source: String = "manual",
        force: Boolean = false,
    ): RunResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        if (!running.compareAndSet(false, true)) {
            AppLogger.info(TAG, "run skipped: already running source=$source")
            return@withContext RunResult(atMs = now, source = source, busy = true)
        }
        try {
            runLocked(app, now, source, force)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            AppLogger.error(TAG, "run failed source=$source: ${t.javaClass.simpleName}: ${t.message}")
            recordError(app, now, source, t.message ?: t.javaClass.simpleName)
            RunResult(atMs = now, source = source, decision = DECISION_ERROR, error = t.message.orEmpty())
        } finally {
            running.set(false)
        }
    }

    private suspend fun runLocked(app: Context, now: Long, source: String, force: Boolean): RunResult {
        val zone = ZoneId.systemDefault()
        val config = PatrolConfigStore.load(app)
        val next = PatrolSchedule.nextDueMs(config.times, now, zone)
        if (!config.enabled && !force) {
            PatrolScheduler.replan(app, now)
            val prev = PatrolRuntimeStore.current(app)
            PatrolRuntimeStore.save(
                app,
                prev.copy(
                    lastRunAtMs = now, lastSource = source, lastDecision = DECISION_DISABLED,
                    lastConclusion = "已停用", lastReason = "patrol.json 里 enabled=false",
                    nextDueAtMs = 0L, enabled = false, lastError = "",
                ),
            )
            AppLogger.info(TAG, "run source=$source skipped: disabled in patrol.json")
            return RunResult(atMs = now, source = source, skipped = true, decision = DECISION_DISABLED, reason = "enabled=false")
        }

        val (digest, rules, readonly) = buildDigestAndRules(app, now, zone, config)
        AppLogger.info(
            TAG,
            "run start source=$source digestBytes=${digest.length} readonly=${readonly.size} " +
                "rules=${rules.sourcePath} sha=${rules.sha} chars=${rules.chars} fromFile=${rules.fromFile}",
        )
        readonly.forEach { r ->
            AppLogger.info(TAG, "readonly id=${r.id} state=\"${r.state.ifEmpty { "error" }}\" error=${r.error ?: "-"}")
        }

        val raw = try {
            PatrolJudge.ask(app, rules.text, digest, config.judgeModels)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "judge call failed: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
        if (raw == null) {
            val err = "模型调用失败（无可用候选或全部失败）"
            recordWithDigest(app, now, source, DECISION_ERROR, "", err, "", 0, digest.length, digest, rules, readonly.size, err, next, config)
            AppLogger.warning(TAG, "run done source=$source decision=error reason=$err")
            return RunResult(
                atMs = now, source = source, decision = DECISION_ERROR, reason = err, digestBytes = digest.length,
                rulesPath = rules.sourcePath, rulesSha = rules.sha, rulesChars = rules.chars,
                readonlyCount = readonly.size, error = err, nextDueAtMs = next,
            )
        }

        val decision = PatrolJudge.parseDecision(raw, config.maxBodyLines)
        val prev = PatrolRuntimeStore.current(app)
        // 同一件事状态没变：与上次已汇报正文完全相同就不重复打扰。
        if (decision.report && prev.lastReportText.isNotBlank() && prev.lastReportText == decision.text) {
            val silent = PatrolDecision(false, emptyList(), "与上次汇报内容相同，不重复打扰")
            recordWithDigest(
                app, now, source, DECISION_SILENT, silent.reason, silent.reason, prev.lastReportText, prev.lastReportLines,
                digest.length, digest, rules, readonly.size, "", next, config, keepReportAt = prev.lastReportAtMs,
            )
            AppLogger.info(TAG, "run done source=$source decision=silent reason=\"${silent.reason}\"")
            return RunResult(
                atMs = now, source = source, decision = DECISION_SILENT, conclusion = silent.reason, reason = silent.reason,
                digestBytes = digest.length, rulesPath = rules.sourcePath, rulesSha = rules.sha,
                rulesChars = rules.chars, readonlyCount = readonly.size, nextDueAtMs = next,
            )
        }

        if (!decision.report) {
            recordWithDigest(
                app, now, source, DECISION_SILENT, decision.reason, decision.reason, prev.lastReportText, prev.lastReportLines,
                digest.length, digest, rules, readonly.size, "", next, config, keepReportAt = prev.lastReportAtMs,
            )
            AppLogger.info(TAG, "run done source=$source decision=silent conclusion=\"${decision.reason}\"")
            return RunResult(
                atMs = now, source = source, decision = DECISION_SILENT, conclusion = decision.reason,
                reason = decision.reason, digestBytes = digest.length, rulesPath = rules.sourcePath,
                rulesSha = rules.sha, rulesChars = rules.chars, readonlyCount = readonly.size, nextDueAtMs = next,
            )
        }

        val sessionId = config.notifySession
        val messageDelivered = deliverMessage(app, sessionId, decision.text, now, zone, rules)
        val notified = PatrolNotifier.notifyReport(app, decision.conclusion, decision.text, sessionId)
        recordWithDigest(
            app, now, source, DECISION_REPORTED, decision.conclusion, decision.reason, decision.text,
            decision.lines.size, digest.length, digest, rules, readonly.size, "", next, config, keepReportAt = now,
        )
        AppLogger.info(
            TAG,
            "run done source=$source decision=reported lines=${decision.lines.size} notified=$notified " +
                "message=$messageDelivered session=${sessionId.take(8)} conclusion=\"${decision.conclusion.take(60)}\"",
        )
        return RunResult(
            atMs = now, source = source, decision = DECISION_REPORTED, conclusion = decision.conclusion,
            reason = decision.reason, report = true, lines = decision.lines.size, notified = notified,
            messageDelivered = messageDelivered, sessionId = sessionId, digestBytes = digest.length,
            rulesPath = rules.sourcePath, rulesSha = rules.sha, rulesChars = rules.chars,
            readonlyCount = readonly.size, nextDueAtMs = next,
        )
    }

    private fun recordError(app: Context, now: Long, source: String, message: String) {
        runCatching {
            val prev = PatrolRuntimeStore.current(app)
            PatrolRuntimeStore.save(
                app,
                prev.copy(
                    lastRunAtMs = now, lastSource = source, lastDecision = DECISION_ERROR,
                    lastReason = message, lastError = message, runCount = prev.runCount + 1,
                ),
            )
        }
    }

    private fun recordWithDigest(
        app: Context,
        now: Long,
        source: String,
        decision: String,
        conclusion: String,
        reason: String,
        reportText: String,
        reportLines: Int,
        digestBytes: Int,
        digest: String,
        rules: PatrolRules.LoadedRules,
        readonlyCount: Int,
        error: String,
        nextDueAtMs: Long,
        config: PatrolConfig,
        keepReportAt: Long? = null,
    ) {
        val prev = PatrolRuntimeStore.current(app)
        PatrolRuntimeStore.save(
            app,
            prev.copy(
                lastRunAtMs = now,
                lastSource = source,
                lastDecision = decision,
                lastConclusion = conclusion,
                lastReason = reason,
                lastReportText = reportText,
                lastReportLines = reportLines,
                lastReportAtMs = keepReportAt ?: prev.lastReportAtMs,
                lastDigestBytes = digestBytes,
                lastDigestText = digest,
                lastRulesPath = rules.sourcePath,
                lastRulesSha = rules.sha,
                lastRulesChars = rules.chars,
                lastRulesFromFile = rules.fromFile,
                lastReadonlyCount = readonlyCount,
                lastError = error,
                nextDueAtMs = nextDueAtMs,
                enabled = config.enabled,
                runCount = prev.runCount + 1,
            ),
        )
    }

    /** 往「主动汇报」会话追加一条短消息并标未读（与关注检查同一投递方式）。 */
    private suspend fun deliverMessage(
        app: Context,
        sessionId: String,
        body: String,
        now: Long,
        zone: ZoneId,
        rules: PatrolRules.LoadedRules,
    ): Boolean {
        val minis = app as? MinisApp ?: return false
        val repo = minis.chatRepositoryOrNull ?: return false
        val session = runCatching { repo.getSession(sessionId) }.getOrNull()
        if (session == null) {
            AppLogger.warning(TAG, "report session ${sessionId.take(8)} not found; message skipped")
            return false
        }
        val time = PatrolSchedule.formatTime(now, zone)
        val text = buildString {
            append(body.trim()).append('\n')
            append("（主动巡检 ").append(time).append(" · 规则 ").append(rules.sha).append("）")
        }
        val partsJson = JSONArray().put(JSONObject().put("type", "text").put("value", text)).toString()
        return try {
            repo.appendMessage(sessionId = sessionId, role = "assistant", partsJson = partsJson)
            SessionUnreadStore.markUnread(sessionId)
            true
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "append message failed: ${t.message}")
            false
        }
    }
}
