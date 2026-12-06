package com.openminis.app.debug

import android.content.Context
import android.webkit.WebView
import com.openminis.app.MinisApp
import com.openminis.app.browser.BrowserAction
import com.openminis.app.browser.BrowserActionInput
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import pocketagent.engines.webview.BrowserRunOptions
import pocketagent.engines.webview.android.AndroidBrowserRun

/**
 * T-004 temporary probe: run `browser_run` against either an existing MiniPilot
 * browser tab (shared WebView) or a dedicated off-screen target WebView
 * (`isolated=true`), and measure host `browser_use` regressions & callbacks.
 */
internal object BrowserRunProbeMethods {
    /**
     * An unattached WebView reports a 0x0 viewport; viewport-driven pages then
     * render only their first row. Lay it out at the screen's measured size so
     * the probe sees the same layout an on-screen tab would.
     */
    private fun layoutOffscreenViewport(view: WebView) {
        val metrics = view.resources.displayMetrics
        val width = metrics.widthPixels.takeIf { it > 0 } ?: 1080
        val height = metrics.heightPixels.takeIf { it > 0 } ?: 1920
        view.settings.useWideViewPort = true
        view.settings.loadWithOverviewMode = true
        view.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(width, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(height, android.view.View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, width, height)
    }

    private fun resolveTab(context: Context, params: JSONObject): Pair<Int, com.openminis.app.browser.BrowserTabPool.Tab> {        val app = context.applicationContext as? MinisApp
            ?: throw RPCException(-32000, "MinisApp not initialized")
        val pool = app.sharedBrowserTabPool
        val tabs = pool.tabs.value
        if (tabs.isEmpty()) throw RPCException(-32000, "No tabs open")
        val tab = if (!params.has("tabId") || params.isNull("tabId")) {
            val sel = pool.selectedTabId.value
            tabs.firstOrNull { it.id == sel } ?: tabs.first()
        } else {
            val id = params.optInt("tabId", -1)
            tabs.firstOrNull { it.id == id }
                ?: throw RPCException(-32602, "Tab not found: $id")
        }
        return tab.id to tab
    }

    suspend fun hostNavigate(context: Context, params: JSONObject): JSONObject {
        if (!com.openminis.app.BuildConfig.DEV_TOOLS) {
            throw RPCException(-32601, "browser_run probe exists only in debug builds")
        }
        val url = params.optString("url", "").ifEmpty {
            throw RPCException(-32602, "Missing 'url' param")
        }
        val (tabId, tab) = resolveTab(context, params)
        val mgr = tab.manager
        val before = mgr.hostPageFinishedCount.get()
        val clientBefore = withContext(Dispatchers.Main) { mgr.webView.webViewClient?.javaClass?.name }
        val res = mgr.execute(BrowserActionInput(action = BrowserAction.NAVIGATE, url = url))
        val after = mgr.hostPageFinishedCount.get()
        val clientAfter = withContext(Dispatchers.Main) { mgr.webView.webViewClient?.javaClass?.name }
        return JSONObject().apply {
            put("tabId", tabId)
            put("success", res.success)
            put("text", res.text)
            put("url", mgr.currentURL.value)
            put("title", mgr.pageTitle.value)
            put("hostPageFinishedBefore", before)
            put("hostPageFinishedAfter", after)
            put("hostClientBefore", clientBefore)
            put("hostClientAfter", clientAfter)
        }
    }

    suspend fun findElements(context: Context, params: JSONObject): JSONObject {
        if (!com.openminis.app.BuildConfig.DEV_TOOLS) {
            throw RPCException(-32601, "browser_run probe exists only in debug builds")
        }
        val selector = params.optString("selector", "").ifEmpty {
            throw RPCException(-32602, "Missing 'selector' param")
        }
        val (tabId, tab) = resolveTab(context, params)
        val res = tab.manager.execute(BrowserActionInput(action = BrowserAction.FIND_ELEMENTS, selector = selector))
        return JSONObject().apply {
            put("tabId", tabId)
            put("success", res.success)
            put("text", res.text)
        }
    }

    suspend fun run(context: Context, params: JSONObject): JSONObject = withContext(Dispatchers.Main) {
        if (!com.openminis.app.BuildConfig.DEV_TOOLS) {
            throw RPCException(-32601, "browser_run probe exists only in debug builds")
        }
        if (!BrowserProbeGate.tryEnter()) return@withContext BrowserProbeGate.busyResult()
        try {
        val script = params.optString("script", "").ifEmpty {
            throw RPCException(-32602, "Missing 'script' param")
        }
        val isolated = params.optBoolean("isolated", false)
        val delegateEnabled = params.optBoolean("delegateEnabled", false)
        val timeoutMs = params.optLong("timeoutMs", 60_000L)
        val navTimeoutMs = params.optLong("navigationTimeoutMs", 15_000L)
        val opTimeoutMs = params.optLong("opTimeoutMs", 30_000L)
        val options = BrowserRunOptions(
            timeoutMs = timeoutMs,
            navigationTimeoutMs = navTimeoutMs,
            opTimeoutMs = opTimeoutMs,
        )

        val (tabId, tab) = resolveTab(context, params)
        val hostWebView = tab.manager.webView
        val hostClient = hostWebView.webViewClient
        val hostClientClass = hostClient?.javaClass?.name
        val hostParentBefore = hostWebView.parent?.javaClass?.name
        val hostHasFocusBefore = hostWebView.hasFocus()
        val before = tab.manager.hostPageFinishedCount.get()

        val driver = WebView(context.applicationContext)
        val dedicatedTarget = if (isolated) WebView(context.applicationContext).also { layoutOffscreenViewport(it) } else null
        val targetWebView = dedicatedTarget ?: hostWebView
        var browserRun: AndroidBrowserRun? = null
        val resultJsonString: String
        var clientDuringRunClass: String? = null
        var hostClientNeverReplaced = true
        var driverAttachedDuringRun = false
        var driverHasFocusDuringRun = false
        var targetAttachedDuringRun = false
        var targetHasFocusDuringRun = false
        var authCalls = 0
        var authHandled = 0
        try {
            val deferred = CompletableDeferred<String>()
            val delegate = if (delegateEnabled) object : pocketagent.engines.webview.android.TargetWebViewDelegate {
                override fun onReceivedHttpAuthRequest(
                    view: WebView?,
                    handler: android.webkit.HttpAuthHandler,
                    host: String?,
                    realm: String?,
                ) {
                    authCalls++
                    val handled = com.openminis.app.network.WebViewNetworkProxy.answerAuth(
                        handler, host, realm, view?.url
                    )
                    if (handled) authHandled++
                    if (!handled) handler.cancel()
                }
            } else null
            browserRun = AndroidBrowserRun(driver, targetWebView, options, targetDelegate = delegate)
            clientDuringRunClass = hostWebView.webViewClient?.javaClass?.name
            hostClientNeverReplaced = (hostWebView.webViewClient === hostClient)
            driverAttachedDuringRun = driver.isAttachedToWindow
            driverHasFocusDuringRun = driver.hasFocus()
            targetAttachedDuringRun = targetWebView.isAttachedToWindow
            targetHasFocusDuringRun = targetWebView.hasFocus()
            browserRun.start(script, options) { result ->
                deferred.complete(result.toJson().toString())
            }
            resultJsonString = deferred.await()
        } finally {
            runCatching { browserRun?.close() }
            runCatching { driver.loadUrl("about:blank") }
            runCatching { driver.destroy() }
            if (dedicatedTarget != null) {
                runCatching { dedicatedTarget.loadUrl("about:blank") }
                runCatching { dedicatedTarget.destroy() }
            } else if (hostWebView.webViewClient !== hostClient) {
                hostWebView.webViewClient = hostClient
            }
        }

        val resultJson = JSONObject(resultJsonString)
        val after = tab.manager.hostPageFinishedCount.get()
        val restoredClient = hostWebView.webViewClient
        JSONObject().apply {
            put("tabId", tabId)
            put("isolated", isolated)
            put("delegateEnabled", delegateEnabled)
            put("authCalls", authCalls)
            put("authHandled", authHandled)
            put("ok", resultJson.optBoolean("ok", false))
            put("status", resultJson.optString("status", "unknown"))
            put("value", resultJson.opt("value"))
            put("err", resultJson.opt("err"))
            put("logs", resultJson.opt("logs"))
            put("navigations", resultJson.opt("navigations"))
            put("engine_used", resultJson.optString("engine_used", "webview"))
            put("ms", resultJson.optLong("ms", 0))
            put("hostClientBefore", hostClientClass)
            put("hostClientDuringRun", clientDuringRunClass)
            put("hostClientAfter", restoredClient?.javaClass?.name)
            put("hostClientRestored", restoredClient === hostClient)
            put("hostClientNeverReplaced", hostClientNeverReplaced && (restoredClient === hostClient))
            put("hostPageFinishedBefore", before)
            put("hostPageFinishedAfter", after)
            put("hostParentBefore", hostParentBefore)
            put("hostHasFocusBefore", hostHasFocusBefore)
            put("driverParent", driver.parent?.javaClass?.name)
            put("driverAttachedDuringRun", driverAttachedDuringRun)
            put("driverHasFocusDuringRun", driverHasFocusDuringRun)
            put("targetAttachedDuringRun", targetAttachedDuringRun)
            put("targetHasFocusDuringRun", targetHasFocusDuringRun)
        }
        } finally {
            BrowserProbeGate.exit()
        }
    }
}
