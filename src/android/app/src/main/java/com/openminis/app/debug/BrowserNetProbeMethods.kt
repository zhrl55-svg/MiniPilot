package com.openminis.app.debug

import android.content.Context
import android.webkit.WebView
import com.openminis.app.network.WebViewNetworkProxy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import pocketagent.engines.webview.BrowserNetOptions
import pocketagent.engines.webview.BrowserRunOptions
import pocketagent.engines.webview.android.AndroidBrowserRun

/**
 * T-006: expose browser_net through debug RPC only.
 *
 * Each call creates a dedicated driver/target WebView pair, so recording never
 * replaces or observes a host tab's WebViewClient. The recorder is memory-only
 * and the engine is closed in `finally`.
 */
internal object BrowserNetProbeMethods {
    private fun requireDevTools() {
        if (!com.openminis.app.BuildConfig.DEV_TOOLS) {
            throw RPCException(-32601, "browser_net probe exists only in debug builds")
        }
    }

    private suspend fun runNetScript(
        context: Context,
        params: JSONObject,
        defaultScript: String,
    ): JSONObject = withContext(Dispatchers.Main) {
        requireDevTools()
        if (!BrowserProbeGate.tryEnter()) return@withContext BrowserProbeGate.busyResult()
        try {
        var script = params.optString("script", defaultScript).ifEmpty { defaultScript }
        val fixtureUrl = params.optString("fixtureUrl", "")
        if (fixtureUrl.isNotEmpty() && !params.has("script")) {
            val escapedFixture = org.json.JSONObject.quote(fixtureUrl)
            script = "await p.goto($escapedFixture);\nawait p.evaluate(async () => { await window.done; return true; });\n" + script
        }
        val initialUrl = params.optString("url", "")
        if (initialUrl.isNotEmpty() && !params.has("script")) {
            val escapedUrl = org.json.JSONObject.quote(initialUrl)
            script = "await p.goto($escapedUrl);\n" + script
        }
        val timeoutMs = params.optLong("timeoutMs", 60_000L)
        val navTimeoutMs = params.optLong("navigationTimeoutMs", 15_000L)
        val opTimeoutMs = params.optLong("opTimeoutMs", 30_000L)
        val maxBodyBytes = params.optInt("bodyBytes", 4096)
        val delegateEnabled = params.optBoolean("delegateEnabled", true)
        val options = BrowserRunOptions(
            timeoutMs = timeoutMs,
            navigationTimeoutMs = navTimeoutMs,
            opTimeoutMs = opTimeoutMs,
        )
        val netOptions = BrowserNetOptions(maxBodyBytes = maxBodyBytes)

        val driver = WebView(context.applicationContext)
        val target = WebView(context.applicationContext)
        var engine: AndroidBrowserRun? = null
        var resultJsonString = "{}"
        var diagnose = ""
        try {
            val delegate = if (delegateEnabled) object : pocketagent.engines.webview.android.TargetWebViewDelegate {
                override fun onReceivedHttpAuthRequest(
                    view: WebView?,
                    handler: android.webkit.HttpAuthHandler,
                    host: String?,
                    realm: String?,
                ) {
                    if (!WebViewNetworkProxy.answerAuth(handler, host, realm, view?.url)) handler.cancel()
                }
            } else null
            engine = AndroidBrowserRun(
                driver,
                target,
                options,
                targetDelegate = delegate,
                enableNet = true,
                netOptions = netOptions,
            )
            // T-010 (D3): diagnose() reads /json/list over a LocalSocket with
            // blocking 8 s reads and up to 8 connect retries. Running it inside
            // this Dispatchers.Main block froze the UI long enough for the
            // system to fire an input-dispatch ANR. It touches no WebView API
            // (only the devtools abstract socket), so keep it off the main
            // thread; the run itself stays on Main as WebView requires.
            diagnose = withContext(Dispatchers.IO) {
                engine.net?.diagnose() ?: "no net recorder"
            }
            val deferred = CompletableDeferred<String>()
            engine.start(script, options) { result ->
                deferred.complete(result.toJson().toString())
            }
            resultJsonString = deferred.await()
        } finally {
            runCatching { engine?.close() }
            runCatching { driver.loadUrl("about:blank") }
            runCatching { driver.destroy() }
            runCatching { target.loadUrl("about:blank") }
            runCatching { target.destroy() }
        }

        val resultJson = JSONObject(resultJsonString)
        JSONObject().apply {
            put("ok", resultJson.optBoolean("ok", false))
            put("status", resultJson.optString("status", "unknown"))
            put("value", resultJson.opt("value"))
            put("err", resultJson.opt("err"))
            put("logs", resultJson.opt("logs"))
            put("navigations", resultJson.opt("navigations"))
            put("ms", resultJson.optLong("ms", 0))
            put("devtools", diagnose)
        }
        } finally {
            BrowserProbeGate.exit()
        }
    }

    suspend fun start(context: Context, params: JSONObject): JSONObject = runNetScript(
        context,
        params,
        "const s = await p.net('start'); return {recording: s.recording};",
    )

    suspend fun list(context: Context, params: JSONObject): JSONObject {
        requireDevTools()
        val filter = params.optString("filter", "")
        val limit = params.optInt("limit", 50)
        val bodyBytes = params.optInt("bodyBytes", 4096).coerceIn(0, 64 * 1024)
        // 'list' reads the recorder attached to the current run, so the caller
        // supplies a script when it needs a multi-step session (see T-002
        // acceptance scripts); this default covers the single-shot API.
        val args = JSONObject().put("limit", limit).put("body_bytes", bodyBytes)
        if (filter.isNotEmpty()) args.put("filter", filter)
        val script = "return await p.net('list', " + args.toString() + ");"
        return runNetScript(context, params, script)
    }

    suspend fun replay(context: Context, params: JSONObject): JSONObject {
        requireDevTools()
        val seq = params.optLong("seq", -1L)
        if (seq < 0) throw RPCException(-32602, "Missing 'seq' param")
        val script = "return await p.net('replay', {seq: $seq});"
        return runNetScript(context, params, script)
    }

    suspend fun stop(context: Context, params: JSONObject): JSONObject = runNetScript(
        context,
        params,
        "await p.net('stop'); return await p.net('list', {limit: 0, body_bytes: 0});",
    )
}
