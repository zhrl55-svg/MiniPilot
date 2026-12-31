package com.openminis.app.debug

import android.content.Context
import com.openminis.app.BuildConfig
import com.openminis.app.proactive.watch.ProactiveWatchEngine
import com.openminis.app.proactive.watch.WatchRuntimeStore
import com.openminis.app.proactive.watch.WatchSchedule
import com.openminis.app.proactive.watch.WatchlistStore
import org.json.JSONArray
import org.json.JSONObject

/**
 * [proactive-watch] DEV_TOOLS-only RPCs for the built-in watchlist checker:
 *
 *  - `debug.proactiveWatch.status` — runtime snapshot + every watchlist item
 *    with its probe / last_state / last_checked / next due.
 *  - `debug.proactiveWatch.run` — run the due checks now (`force=true` ignores
 *    the frequency window) and return the per-item outcome.
 *
 * Re-checks [BuildConfig.DEV_TOOLS] so a release build can neither discover
 * nor dispatch them.
 */
internal object ProactiveWatchDebugMethods {

    val names: Set<String> = setOf(
        "debug.proactiveWatch.status",
        "debug.proactiveWatch.run",
    )

    private fun p(name: String, type: String, required: Boolean, description: String, default: Any? = null) =
        DebugMethodRegistry.ParamSpec(name, type, required, default, description)

    private fun spec(name: String, description: String, params: List<DebugMethodRegistry.ParamSpec>, returns: String, example: JSONObject) =
        DebugMethodRegistry.MethodSpec(name, description, params, returns, example)

    val specs: List<DebugMethodRegistry.MethodSpec> by lazy {
        listOf(
            spec(
                "debug.proactiveWatch.status",
                "DEV_TOOLS-only: built-in watchlist checker status — runtime snapshot, watchlist path/parse error, and each item's probe, last_state, last_checked and next due time.",
                emptyList(),
                "{runtime:{...}, watchlistPath, parseError, notifySession, items:[{id,title,frequency,status,checkable,probe,lastState,lastChecked,dueAtMs}]}",
                JSONObject(),
            ),
            spec(
                "debug.proactiveWatch.run",
                "DEV_TOOLS-only: run the watchlist checker now. Default only checks items that are due; force=true checks every checkable active item regardless of frequency. Returns per-item outcomes (baseline/unchanged/changed/error/unsupported).",
                listOf(
                    p("force", "bool", false, "Ignore the frequency window and check every checkable item.", false),
                    p("source", "string", false, "Log label for this run (default 'debug')."),
                ),
                "{atMs,source,busy,considered,checked,changed,errors,skipped,activeItems,nextDueAtMs,results:[{id,title,outcome,previousState,currentState,detail}]}",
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
            "debug.proactiveWatch.status" -> status(app)
            "debug.proactiveWatch.run" -> run(app, params)
            else -> throw RPCException(-32601, "Method not found: $method")
        }
    }

    private fun status(app: Context): JSONObject {
        WatchRuntimeStore.refresh(app)
        val rt = WatchRuntimeStore.state.value
        val snapshot = WatchlistStore.load(app)
        val now = System.currentTimeMillis()
        val items = JSONArray()
        for (item in snapshot.items) {
            val probe = item.probe
            items.put(
                JSONObject()
                    .put("id", item.id)
                    .put("title", item.title)
                    .put("frequency", item.frequency)
                    .put("status", item.status)
                    .put("checkable", item.isCheckable)
                    .put("probe", probe?.let {
                        JSONObject()
                            .put("kind", it.kind)
                            .put("mode", it.mode)
                            .put("path", it.path ?: "")
                            .put("url", it.url ?: "")
                            .put("pattern", it.pattern ?: "")
                            .put("supported", it.supported)
                    } ?: JSONObject.NULL)
                    .put("lastState", item.lastState)
                    .put("lastChecked", item.lastChecked)
                    .put("dueAtMs", if (item.isCheckable) WatchSchedule.dueAtMs(item, now) else JSONObject.NULL),
            )
        }
        return JSONObject()
            .put("runtime", JSONObject()
                .put("lastRunAtMs", rt.lastRunAtMs)
                .put("lastSource", rt.lastSource)
                .put("lastChecked", rt.lastChecked)
                .put("lastChanged", rt.lastChanged)
                .put("lastErrors", rt.lastErrors)
                .put("lastSkipped", rt.lastSkipped)
                .put("activeItems", rt.activeItems)
                .put("nextDueAtMs", rt.nextDueAtMs)
                .put("lastSummary", rt.lastSummary))
            .put("watchlistPath", WatchlistStore.file(app).absolutePath)
            .put("parseError", snapshot.parseError ?: JSONObject.NULL)
            .put("notifySession", snapshot.reportSessionId)
            .put("nowMs", now)
            .put("items", items)
    }

    private suspend fun run(app: Context, params: JSONObject): JSONObject {
        val force = params.optBoolean("force", false)
        val source = params.optString("source", "").ifBlank { "debug" }
        val result = ProactiveWatchEngine.runDue(app, source = source, force = force)
        // replan() inside the engine already re-armed the alarm; return status too.
        return result.toJson()
    }
}
