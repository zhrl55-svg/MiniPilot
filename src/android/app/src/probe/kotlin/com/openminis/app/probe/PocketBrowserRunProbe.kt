package com.openminis.app.probe

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.webkit.HttpAuthHandler
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.openminis.app.MinisApp
import com.openminis.app.browser.BrowserAction
import com.openminis.app.browser.BrowserActionInput
import com.openminis.app.browser.BrowserTabPool
import com.openminis.app.browser.BrowserUseManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import pocketagent.engines.webview.BrowserRunOptions
import pocketagent.engines.webview.BrowserRunResult
import pocketagent.engines.webview.android.AndroidBrowserRun
import java.security.MessageDigest

/**
 * [T-004] Coexistence probe: run `browser_run` against a tab of MiniPilot's
 * REAL browser pool and report what it did to the host.
 *
 * Debug/perf-only (compiled from the `probe` source set; the debug RPC bridge
 * reaches it by reflection so release variants do not carry it). It is an
 * entry point, not a tool: nothing in the model's tool surface changes.
 *
 * What it measures, in the order the T-004 acceptance list asks for:
 *  1. regression — navigate / get_text / screenshot / list_tabs through the
 *     SAME BrowserTabPool.execute path browser_use uses, before and after;
 *  2. client restore — BrowserUseManager.hostPageFinishedCount before/after a
 *     host navigation on each side of the run;
 *  3. the run itself (the caller passes the script, e.g. the 12306 probe);
 *  4. driver WebView visibility — never attached to a window / parented;
 *  5. timeout mode — a run that blows its budget, then host operations again;
 *  6. logcat is checked outside this probe (adb), not here.
 */
internal object PocketBrowserRunProbe {

    private const val TAG = "PocketBrowserRunProbe"

    @JvmStatic
    fun run(context: Context, params: JSONObject): JSONObject {
        val mode = params.optString("mode", "run")
        require(mode == "run" || mode == "timeout") { "mode must be run | timeout" }
        val app = context.applicationContext as? MinisApp
            ?: return JSONObject().put("ok", false).put("error", "MinisApp not initialized")
        val pool = app.sharedBrowserTabPool
        val script = params.optString("script", "")
        require(script.isNotEmpty()) { "script is required" }
        val regressionUrl = params.optString("regressionUrl", "https://example.com/")
        // Off by default: the bare attach is what the acceptance measures.
        // Turned on for the second run, which isolates the ONE conflict (host
        // client callbacks lost during the run) and shows the minimal shim an
        // architecture-level fix would need.
        val forwardHostCallbacks = params.optBoolean("forwardHostCallbacks", false)
        val defaultTimeout = if (mode == "timeout") 1_500L else 120_000L
        val options = BrowserRunOptions(
            timeoutMs = params.optLong("timeoutMs", defaultTimeout),
            navigationTimeoutMs = params.optLong("navigationTimeoutMs", 45_000L),
            opTimeoutMs = params.optLong("opTimeoutMs", 90_000L),
        )
        val main = Handler(Looper.getMainLooper())

        return runBlocking {
            val report = JSONObject().put("mode", mode)
            val tab = resolveTab(pool, params) ?: pool.newTabFromUI()
                ?: return@runBlocking report.put("ok", false).put("error", "no tab available")
            val mgr = tab.manager
            val hostWebView = mgr.webView
            report.put("tabId", tab.id)

            // Preferred design from the corrected task: a DEDICATED driver +
            // target pair, so the existing browser's WebViewClient is never
            // installed over. Cookies are process-wide, so login state carries.
            if (params.optBoolean("dedicated", false)) {
                return@runBlocking runDedicated(
                    context, pool, tab, report, script, regressionUrl, options,
                )
            }

            // ---- 1a. regression baseline, through the browser_use path ----
            val countBeforePreNav = mgr.hostPageFinishedCount
            val before = measure(pool, tab, regressionUrl)
            val countAfterPreNav = mgr.hostPageFinishedCount
            report.put("baseline", before)

            // ---- attach the engine to the host tab ----
            val hostClient = withContext(Dispatchers.Main) { hostWebView.webViewClient }
            val settingsBefore = withContext(Dispatchers.Main) { snapshotSettings(hostWebView) }

            val resultDeferred = CompletableDeferred<BrowserRunResult?>()
            var runner: AndroidBrowserRun? = null
            var driverWebView: WebView? = null
            val visibility = JSONObject()
            val client = JSONObject()

            withContext(Dispatchers.Main) {
                val driver = WebView(context.applicationContext)
                driverWebView = driver
                // Must be constructed on the main thread: it installs its own
                // WebViewClient on the TARGET (host tab) immediately.
                val engine = AndroidBrowserRun(driver, hostWebView, options)
                runner = engine
                if (forwardHostCallbacks && hostClient != null) {
                    installForwardingClient(hostWebView, hostClient)
                }
                visibility.put("attachedToWindow", driver.isAttachedToWindow)
                visibility.put("hasParent", driver.parent != null)
                visibility.put("hasWindowFocus", driver.hasWindowFocus())
                visibility.put("visibility", driver.visibility)
                visibility.put("width", driver.width)
                visibility.put("height", driver.height)
                client.put("classBefore", hostClient?.javaClass?.name ?: "null")
                client.put(
                    "classDuringRun",
                    hostWebView.webViewClient?.javaClass?.name ?: "null",
                )
                client.put("displacedDuringRun", hostWebView.webViewClient !== hostClient)
                client.put("forwardedHostCallbacks", forwardHostCallbacks)
                if (forwardHostCallbacks) {
                    client.put(
                        "classDuringRun",
                        hostWebView.webViewClient?.javaClass?.name ?: "null",
                    )
                }

                engine.start(script, options) { result ->
                    // Callback executor is the main thread, so this restore is
                    // a plain assignment with no extra hop.
                    hostWebView.webViewClient = hostClient
                    restoreSettings(hostWebView, settingsBefore)
                    client.put(
                        "classAfterRestore",
                        hostWebView.webViewClient?.javaClass?.name ?: "null",
                    )
                    client.put("restoredToHostClient", hostWebView.webViewClient === hostClient)
                    resultDeferred.complete(result)
                }
            }

            report.put("driver", visibility)
            report.put("hostClient", client)

            val result = withTimeoutOrNull(options.timeoutMs + 20_000L) {
                resultDeferred.await()
            }
            // Flag 5: never leave the host tab pointing at the probe's client.
            withContext(Dispatchers.Main) {
                if (hostWebView.webViewClient !== hostClient) {
                    hostWebView.webViewClient = hostClient
                    restoreSettings(hostWebView, settingsBefore)
                    client.put("forcedRestoreAfterAwait", true)
                }
                runCatching { runner?.close() }
                runCatching { driverWebView?.destroy() }
            }
            report.put("run", resultJson(result))
            report.put("runCompleted", result != null)

            // Let the main thread finish pending client/state work.
            delay(400)

            // ---- 2 + 1b. host client still fires; regression after ----
            val countBeforePostNav = mgr.hostPageFinishedCount
            val after = measure(pool, tab, regressionUrl)
            val countAfterPostNav = mgr.hostPageFinishedCount

            report.put(
                "hostClientCounts",
                JSONObject().apply {
                    put("beforePreNavigate", countBeforePreNav)
                    put("afterPreNavigate", countAfterPreNav)
                    put("beforePostNavigate", countBeforePostNav)
                    put("afterPostNavigate", countAfterPostNav)
                    put("preNavigateDelta", countAfterPreNav - countBeforePreNav)
                    put("postNavigateDelta", countAfterPostNav - countBeforePostNav)
                },
            )
            report.put("after", after)
            report.put("regression", compare(before, after))
            report.put("settings", JSONObject().put("before", settingsBefore).put(
                "after", withContext(Dispatchers.Main) { snapshotSettings(hostWebView) },
            ))
            report.put("ok", result != null && result.ok)
            report
        }
    }

    /**
     * Isolated pair: the run gets its own driver AND target WebViews, and the
     * existing browser tab is only used for the browser_use regression
     * measurements. The existing tab's client is captured once and asserted
     * unchanged after the run ("client 从未被替换").
     */
    private suspend fun runDedicated(
        context: Context,
        pool: BrowserTabPool,
        tab: BrowserTabPool.Tab,
        report: JSONObject,
        script: String,
        regressionUrl: String,
        options: BrowserRunOptions,
    ): JSONObject {
        val mgr = tab.manager
        val userWebView = mgr.webView
        val userClient = withContext(Dispatchers.Main) { userWebView.webViewClient }
        val userSettingsBefore = withContext(Dispatchers.Main) { snapshotSettings(userWebView) }

        // ---- 1a. browser_use regression on the EXISTING tab, before the run ----
        val countBeforePreNav = mgr.hostPageFinishedCount
        val before = measure(pool, tab, regressionUrl)
        val countAfterPreNav = mgr.hostPageFinishedCount
        report.put("isolated", true)
        report.put("baseline", before)

        val appContext = context.applicationContext
        val driver = withContext(Dispatchers.Main) { WebView(appContext) }
        val target = withContext(Dispatchers.Main) {
            WebView(appContext).apply {
                // The app's browser pool is configured for desktop 12306; a
                // fresh WebView would default to the mobile UA. Match the
                // pool's current profile so the probe exercises the same site.
                val ua = pool.currentUserAgentProfile.value.userAgentString
                    ?: com.openminis.app.browser.UserAgentProfile.DESKTOP_CHROME.userAgentString
                settings.userAgentString = ua
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
            }
        }
        val targetUa = withContext(Dispatchers.Main) { target.settings.userAgentString }

        val resultDeferred = CompletableDeferred<BrowserRunResult?>()
        var engine: AndroidBrowserRun? = null
        val visibility = JSONObject()
        val client = JSONObject()

        withContext(Dispatchers.Main) {
            val run = AndroidBrowserRun(driver, target, options)
            engine = run
            // AndroidWebViewTarget installs its own client on the dedicated
            // target; wrap it so the WebViewNetworkProxy challenge (HTTP 407
            // from the local entry) is answered the same way every other
            // MiniPilot WebView answers it. This touches ONLY the dedicated
            // instance — the existing browser's client is never replaced.
            installDedicatedClient(target)
            for ((name, view) in listOf("driver" to driver, "target" to target)) {
                visibility.put(name, JSONObject().apply {
                    put("attachedToWindow", view.isAttachedToWindow)
                    put("hasParent", view.parent != null)
                    put("hasWindowFocus", view.hasWindowFocus())
                    put("visibility", view.visibility)
                    put("width", view.width)
                    put("height", view.height)
                })
            }
            client.put("userTabClientBefore", userClient?.javaClass?.name ?: "null")
            client.put(
                "userTabClientDuringRun",
                userWebView.webViewClient?.javaClass?.name ?: "null",
            )
            client.put("userTabClientIsSame", userWebView.webViewClient === userClient)
            client.put("dedicatedTargetClient", target.webViewClient?.javaClass?.name ?: "null")

            run.start(script, options) { result ->
                resultDeferred.complete(result)
            }
        }

        val result = withTimeoutOrNull(options.timeoutMs + 20_000L) { resultDeferred.await() }
        val countAfterRun = mgr.hostPageFinishedCount
        withContext(Dispatchers.Main) {
            runCatching { engine?.close() }
            runCatching { driver.destroy() }
            runCatching { target.destroy() }
        }
        delay(400)

        // ---- 1b + 2. existing tab: client identity untouched, callbacks still fire ----
        val countBeforePostNav = mgr.hostPageFinishedCount
        val after = measure(pool, tab, regressionUrl)
        val countAfterPostNav = mgr.hostPageFinishedCount

        report.put("driver", visibility)
        report.put("hostClient", client)
        report.put("userTabClientAfter", withContext(Dispatchers.Main) {
            userWebView.webViewClient?.javaClass?.name ?: "null"
        })
        report.put("userTabClientNeverReplaced", withContext(Dispatchers.Main) {
            userWebView.webViewClient === userClient
        })
        report.put(
            "hostClientCounts",
            JSONObject().apply {
                put("beforePreNavigate", countBeforePreNav)
                put("afterPreNavigate", countAfterPreNav)
                put("afterRun", countAfterRun)
                put("beforePostNavigate", countBeforePostNav)
                put("afterPostNavigate", countAfterPostNav)
                put("preNavigateDelta", countAfterPreNav - countBeforePreNav)
                put("postNavigateDelta", countAfterPostNav - countBeforePostNav)
                put("changedDuringRun", countAfterRun - countAfterPreNav)
            },
        )
        report.put("run", resultJson(result))
        report.put("runCompleted", result != null)
        report.put("after", after)
        report.put("regression", compare(before, after))
        report.put("userTabSettings", JSONObject()
            .put("before", userSettingsBefore)
            .put("after", withContext(Dispatchers.Main) { snapshotSettings(userWebView) }))
        report.put("dedicatedTargetUserAgent", targetUa ?: "null")
        report.put("ok", result != null && result.ok)
        return report
    }

    /**
     * Client for the DEDICATED target only: engine lifecycle callbacks plus
     * the proxy challenge. Never installed on a pool tab.
     */
    private fun installDedicatedClient(webView: WebView) {
        val targetClient = webView.webViewClient ?: return
        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                targetClient.onPageStarted(view, url, favicon)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                targetClient.onPageFinished(view, url)
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?,
            ) {
                targetClient.onReceivedError(view, request, error)
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?,
            ) {
                targetClient.onReceivedHttpError(view, request, errorResponse)
            }

            override fun onReceivedHttpAuthRequest(
                view: WebView?,
                handler: HttpAuthHandler?,
                host: String?,
                realm: String?,
            ) {
                if (handler != null &&
                    com.openminis.app.network.WebViewNetworkProxy.answerAuth(
                        handler, host, realm, view?.url,
                    )
                ) {
                    return
                }
                super.onReceivedHttpAuthRequest(view, handler, host, realm)
            }
        }
    }

    /** One browser_use-shaped measurement: navigate, page info, text, screenshot, tabs. */
    private suspend fun measure(
        pool: BrowserTabPool,
        tab: BrowserTabPool.Tab,
        url: String,
    ): JSONObject {
        val nav = pool.execute(
            BrowserActionInput(action = BrowserAction.NAVIGATE, url = url, tabId = tab.id),
            singleTab = true,
        )
        delay(700)
        val info = pool.execute(
            BrowserActionInput(action = BrowserAction.GET_PAGE_INFO, tabId = tab.id),
            singleTab = true,
        )
        val text = pool.execute(
            BrowserActionInput(action = BrowserAction.GET_TEXT, tabId = tab.id),
            singleTab = true,
        )
        val shot = pool.execute(
            BrowserActionInput(action = BrowserAction.SCREENSHOT, tabId = tab.id),
            singleTab = true,
        )
        val tabs = pool.execute(
            BrowserActionInput(action = BrowserAction.LIST_TABS, tabId = tab.id),
            singleTab = true,
        )
        val raw = shot.base64Image ?: ""
        val bytes = if (raw.isEmpty()) ByteArray(0) else android.util.Base64.decode(raw, android.util.Base64.NO_WRAP)
        return JSONObject().apply {
            put("navigateSuccess", nav.success)
            put("navigateText", nav.text)
            put("url", tab.manager.currentURL.value)
            put("title", tab.manager.pageTitle.value)
            put("pageInfoSuccess", info.success)
            put("textSuccess", text.success)
            put("textLength", text.text.length)
            put("textSha256", sha256(text.text.toByteArray(Charsets.UTF_8)))
            put("screenshotSuccess", shot.success)
            put("screenshotBytes", bytes.size)
            put("screenshotSha256", sha256(bytes))
            put("listTabs", tabs.text)
        }
    }

    private fun compare(before: JSONObject, after: JSONObject): JSONObject = JSONObject().apply {
        put("navigateSuccessEqual", before.optBoolean("navigateSuccess") == after.optBoolean("navigateSuccess"))
        put("urlEqual", before.optString("url") == after.optString("url"))
        put("titleEqual", before.optString("title") == after.optString("title"))
        put("textLengthEqual", before.optInt("textLength") == after.optInt("textLength"))
        put("textSha256Equal", before.optString("textSha256") == after.optString("textSha256"))
        put("screenshotBytesEqual", before.optInt("screenshotBytes") == after.optInt("screenshotBytes"))
        put("screenshotSha256Equal", before.optString("screenshotSha256") == after.optString("screenshotSha256"))
        put("listTabsEqual", before.optString("listTabs") == after.optString("listTabs"))
    }

    /**
     * Probe-side client chain: keep AndroidWebViewTarget's client (the engine
     * needs its page callbacks) while still delivering the host's callbacks.
     *
     * The first bare run showed why this matters: MiniPilot's browser reaches
     * the network through the local HTTP entry, which answers 407 and relies on
     * the HOST client's `onReceivedHttpAuthRequest` to supply the password.
     * Displacing that client made every navigation fail with 407 in 31 ms.
     *
     * This is instrumentation for the probe, NOT a product change — the
     * architecture-level fix (let the browser expose its client chain) belongs
     * to A3.
     */
    private fun installForwardingClient(webView: WebView, hostClient: WebViewClient) {
        val targetClient = webView.webViewClient ?: return
        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                targetClient.onPageStarted(view, url, favicon)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                targetClient.onPageFinished(view, url)
                hostClient.onPageFinished(view, url)
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?,
            ) {
                targetClient.onReceivedError(view, request, error)
                if (request != null && error != null) {
                    hostClient.onReceivedError(view, request, error)
                }
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?,
            ) {
                targetClient.onReceivedHttpError(view, request, errorResponse)
            }

            override fun onReceivedHttpAuthRequest(
                view: WebView?,
                handler: HttpAuthHandler?,
                host: String?,
                realm: String?,
            ) {
                hostClient.onReceivedHttpAuthRequest(view, handler, host, realm)
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?,
            ): Boolean = hostClient.shouldOverrideUrlLoading(view, request)

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?,
            ): WebResourceResponse? = hostClient.shouldInterceptRequest(view, request)

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?,
            ): Boolean = hostClient.onRenderProcessGone(view, detail)
        }
    }

    private fun resultJson(result: BrowserRunResult?): Any {
        if (result == null) return JSONObject().put("timeout", true)
        val envelope = JSONObject(result.toJson().toString())
        envelope.put("logsJson", JSONArray(result.logs))
        return envelope
    }

    private fun resolveTab(pool: BrowserTabPool, params: JSONObject): BrowserTabPool.Tab? {
        val tabs = pool.tabs.value
        if (tabs.isEmpty()) return null
        if (!params.has("tabId") || params.isNull("tabId")) {
            val sel = pool.selectedTabId.value
            return tabs.firstOrNull { it.id == sel } ?: tabs.first()
        }
        return tabs.firstOrNull { it.id == params.optInt("tabId", -1) }
    }

    private fun snapshotSettings(webView: WebView): JSONObject = JSONObject().apply {
        put("javaScriptEnabled", webView.settings.javaScriptEnabled)
        put("domStorageEnabled", webView.settings.domStorageEnabled)
        put("allowFileAccess", webView.settings.allowFileAccess)
        put("allowContentAccess", webView.settings.allowContentAccess)
    }

    private fun restoreSettings(webView: WebView, snapshot: JSONObject) {
        webView.settings.javaScriptEnabled = snapshot.optBoolean("javaScriptEnabled", true)
        webView.settings.domStorageEnabled = snapshot.optBoolean("domStorageEnabled", true)
        webView.settings.allowFileAccess = snapshot.optBoolean("allowFileAccess", true)
        webView.settings.allowContentAccess = snapshot.optBoolean("allowContentAccess", true)
    }

    private fun sha256(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
