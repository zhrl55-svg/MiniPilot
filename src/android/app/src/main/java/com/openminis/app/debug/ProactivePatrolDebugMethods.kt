package com.openminis.app.debug

import android.content.Context
import com.openminis.app.BuildConfig
import com.openminis.app.proactive.patrol.PatrolConfigStore
import com.openminis.app.proactive.patrol.PatrolRuntimeStore
import com.openminis.app.proactive.patrol.PatrolScheduler
import com.openminis.app.proactive.patrol.ProactivePatrolEngine
import org.json.JSONArray
import org.json.JSONObject
import java.time.ZoneId

/**
 * [proactive-patrol] DEV_TOOLS-only RPCs for the built-in proactive patrol:
 *
 *  - `debug.proactivePatrol.status` — runtime snapshot (last decision, why,
 *    rules source/sha, digest size, next due) + config + rules.
 *  - `debug.proactivePatrol.digest` — build the four-block digest now (read-only
 *    gather + configured readonly probes, no model call).
 *  - `debug.proactivePatrol.run` — run one patrol cycle now (`force=true`
 *    ignores `enabled=false`).
 */
internal object ProactivePatrolDebugMethods {

    val names: Set<String> = setOf(
        "debug.proactivePatrol.status",
        "debug.proactivePatrol.digest",
        "debug.proactivePatrol.run",
    )

    private fun p(name: String, type: String, required: Boolean, description: String, default: Any? = null) =
        DebugMethodRegistry.ParamSpec(name, type, required, default, description)

    private fun spec(name: String, description: String, params: List<DebugMethodRegistry.ParamSpec>, returns: String, example: JSONObject) =
        DebugMethodRegistry.MethodSpec(name, description, params, returns, example)

    val specs: List<DebugMethodRegistry.MethodSpec> by lazy {
        listOf(
            spec(
                "debug.proactivePatrol.status",
                "DEV_TOOLS-only: built-in proactive patrol status — runtime snapshot (last decision/conclusion/reason, rules sha, digest bytes, next due), parsed patrol.json config and rules source.",
                emptyList(),
                "{runtime:{...}, config:{...}, rules:{path,sha,chars,fromFile}, configPath, nowMs}",
                JSONObject(),
            ),
            spec(
                "debug.proactivePatrol.digest",
                "DEV_TOOLS-only: build the patrol digest now without calling the model (tasks / memory / projects / sessions / readonly probes / excluded).",
                emptyList(),
                "{digest, bytes, readonly:[...], rules:{path,sha,chars,fromFile}}",
                JSONObject(),
            ),
            spec(
                "debug.proactivePatrol.run",
                "DEV_TOOLS-only: run one patrol cycle now (gather → judge model call → notify/deliver only when the rules say it is worth reporting).",
                listOf(
                    p("force", "bool", false, "Run even when patrol.json enabled=false.", false),
                    p("source", "string", false, "Log label for this run (default 'debug')."),
                ),
                "{atMs,source,decision,conclusion,reason,report,lines,notified,messageDelivered,sessionId,digestBytes,rulesPath,rulesSha,rulesChars,readonlyCount,error,nextDueAtMs}",
                JSONObject().put("force", true),
            ),
        )
    }

    private fun requireDevTools(method: String) {
        if (!BuildConfig.DEV_TOOLS) {
            throw RPCException(-32601, "Method not found: $method. Call 'rpc.discover' to list available methods.")
        }
    }

    suspend fun dispatch(context: Context, method: String, params: JSONObject): Any {
        requireDevTools(method)
        val app = context.applicationContext
        return when (method) {
            "debug.proactivePatrol.status" -> status(app)
            "debug.proactivePatrol.digest" -> digest(app)
            "debug.proactivePatrol.run" -> run(app, params)
            else -> throw RPCException(-32601, "Method not found: $method")
        }
    }

    private fun runtimeJson(rt: com.openminis.app.proactive.patrol.PatrolRuntime): JSONObject = JSONObject()
        .put("lastRunAtMs", rt.lastRunAtMs)
        .put("lastSource", rt.lastSource)
        .put("lastDecision", rt.lastDecision)
        .put("lastConclusion", rt.lastConclusion)
        .put("lastReason", rt.lastReason)
        .put("lastReportText", rt.lastReportText)
        .put("lastReportLines", rt.lastReportLines)
        .put("lastReportAtMs", rt.lastReportAtMs)
        .put("lastDigestBytes", rt.lastDigestBytes)
        .put("lastRulesPath", rt.lastRulesPath)
        .put("lastRulesSha", rt.lastRulesSha)
        .put("lastRulesChars", rt.lastRulesChars)
        .put("lastRulesFromFile", rt.lastRulesFromFile)
        .put("lastReadonlyCount", rt.lastReadonlyCount)
        .put("lastError", rt.lastError)
        .put("nextDueAtMs", rt.nextDueAtMs)
        .put("enabled", rt.enabled)
        .put("runCount", rt.runCount)

    private fun status(app: Context): JSONObject {
        val rt = PatrolRuntimeStore.current(app)
        val config = PatrolConfigStore.load(app)
        val now = System.currentTimeMillis()
        val rules = com.openminis.app.proactive.patrol.PatrolRules.load(app.filesDir, config.rulesFile)
        val probes = JSONArray()
        for (pr in config.readonlyProbes) {
            probes.put(
                JSONObject()
                    .put("id", pr.id)
                    .put("title", pr.title)
                    .put("kind", pr.probe.kind)
                    .put("mode", pr.probe.mode)
                    .put("path", pr.probe.path ?: "")
                    .put("url", pr.probe.url ?: "")
                    .put("pattern", pr.probe.pattern ?: ""),
            )
        }
        val next = runCatching { PatrolScheduler.nextTriggerMs(config.times, rt.lastRunAtMs, now, ZoneId.systemDefault()) }
            .getOrDefault(rt.nextDueAtMs)
        return JSONObject()
            .put("runtime", runtimeJson(rt))
            .put(
                "config",
                JSONObject()
                    .put("enabled", config.enabled)
                    .put("times", JSONArray(config.times))
                    .put("notifySession", config.notifySession)
                    .put("rulesFile", config.rulesFile)
                    .put("maxBodyLines", config.maxBodyLines)
                    .put("excludedTopics", JSONArray(config.excludedTopics))
                    .put("judgeModels", JSONArray(config.judgeModels))
                    .put("readonlyProbes", probes),
            )
            .put(
                "rules",
                JSONObject()
                    .put("path", rules.sourcePath)
                    .put("sha", rules.sha)
                    .put("chars", rules.chars)
                    .put("fromFile", rules.fromFile),
            )
            .put("configPath", PatrolConfigStore.file(app).absolutePath)
            .put("nextDueAtMs", next)
            .put("nowMs", now)
    }

    private suspend fun digest(app: Context): JSONObject {
        val now = System.currentTimeMillis()
        val config = PatrolConfigStore.load(app)
        val (digest, rules, readonly) = ProactivePatrolEngine.buildDigestAndRules(app, now, ZoneId.systemDefault(), config)
        val ro = JSONArray()
        readonly.forEach {
            ro.put(JSONObject().put("id", it.id).put("title", it.title).put("state", it.state).put("error", it.error ?: JSONObject.NULL))
        }
        return JSONObject()
            .put("digest", digest)
            .put("bytes", digest.toByteArray(Charsets.UTF_8).size)
            .put("readonly", ro)
            .put(
                "rules",
                JSONObject().put("path", rules.sourcePath).put("sha", rules.sha).put("chars", rules.chars).put("fromFile", rules.fromFile),
            )
    }

    private suspend fun run(app: Context, params: JSONObject): JSONObject {
        val force = params.optBoolean("force", false)
        val source = params.optString("source", "").ifBlank { "debug" }
        return ProactivePatrolEngine.runDue(app, source = source, force = force).toJson()
    }
}
