package com.openminis.app.debug

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import pocketagent.engines.webview.BrowserRunOptions
import pocketagent.engines.webview.android.AndroidBrowserRun

/**
 * T-011: `browser_snapshot` and ref-based click/type over debug RPC only.
 *
 * One dedicated off-screen WebView pair is kept alive for the debug session,
 * so a `snap` hands out refs that a later `clickRef` / `typeRef` call can
 * still resolve. `BrowserRun` itself is single-run and its ref bookkeeping is
 * run-scoped, therefore every RPC starts a fresh script over the *same*
 * target page: the driver rebuilds the target-side ref registry in place
 * (no navigation), and the host keeps the cross-call ledger.
 *
 * Ref safety (T-003 semantics, enforced at the RPC boundary):
 *  - refs belong to the document they were issued on; the host records the
 *    snapshot URL and rejects any ref after the page navigated, before any
 *    target JavaScript runs (no click, no type);
 *  - refs from an older snapshot of the same document are `ref_stale`;
 *  - the in-run script re-snapshots and compares role/name/stable_hint before
 *    acting, so a DOM change cannot silently retarget a ref.
 *
 * The engine pair is closed after ten idle minutes, and every call shares
 * [BrowserProbeGate] with the run/net probes (one browser workload at a time).
 */
internal object BrowserSnapProbeMethods {
    private const val IDLE_CLOSE_MS = 10 * 60 * 1000L

    private data class NodeIdentity(val role: String, val name: String, val hint: String)

    private class Session(
        val driver: WebView,
        val target: WebView,
        val engine: AndroidBrowserRun,
    ) {
        /** URL the latest snapshot was taken on. */
        var snapshotUrl: String? = null

        /** Refs handed out by the latest snapshot. */
        var latest: MutableMap<String, NodeIdentity> = LinkedHashMap()

        /** Every ref handed out on [snapshotUrl] (older snapshots inclusive). */
        val issued: MutableMap<String, NodeIdentity> = LinkedHashMap()

        /** Last URL observed after a script finished. */
        var liveUrl: String? = null
    }

    private var session: Session? = null
    private val main = Handler(Looper.getMainLooper())
    private val closeIdle = Runnable { closeSession() }

    private fun requireDevTools() {
        if (!com.openminis.app.BuildConfig.DEV_TOOLS) {
            throw RPCException(-32601, "browser_snapshot probes exist only in debug builds")
        }
    }

    // ------------------------------------------------------------------
    // RPC entry points
    // ------------------------------------------------------------------

    suspend fun snap(context: Context, params: JSONObject): JSONObject = withContext(Dispatchers.Main) {
        requireDevTools()
        if (!BrowserProbeGate.tryEnter()) return@withContext BrowserProbeGate.busyResult()
        try {
            main.removeCallbacks(closeIdle)
            val s = ensureSession(context)
            val url = params.optString("url", "")
            val script = params.optString("script", "").ifEmpty { snapScript(url, params) }
            val result = runScript(s, script, params)
            result.optJSONObject("value")?.let { recordSnapshot(s, it) }
            envelope(result, s)
        } finally {
            main.postDelayed(closeIdle, IDLE_CLOSE_MS)
            BrowserProbeGate.exit()
        }
    }

    suspend fun clickRef(context: Context, params: JSONObject): JSONObject = withContext(Dispatchers.Main) {
        requireDevTools()
        if (!BrowserProbeGate.tryEnter()) return@withContext BrowserProbeGate.busyResult()
        try {
            main.removeCallbacks(closeIdle)
            val override = params.optString("script", "")
            val rawRef = params.optString("ref", "")
            if (override.isEmpty() && rawRef.isEmpty()) {
                throw RPCException(-32602, "Missing 'ref' param")
            }
            if (override.isNotEmpty()) {
                val s = ensureSession(context)
                val result = runScript(s, override, params)
                updateAfterRun(s, result)
                envelope(result, s)
            } else {
                val s = session
                val gate = gateRef(s, rawRef)
                if (gate != null) return@withContext gate
                val ref = normalizeRef(rawRef)
                val identity = s!!.latest.getValue(ref)
                val expectedUrl = s.snapshotUrl!!
                val result = runScript(s, clickScript(ref, identity, expectedUrl), params)
                updateAfterRun(s, result)
                envelope(result, s)
            }
        } finally {
            main.postDelayed(closeIdle, IDLE_CLOSE_MS)
            BrowserProbeGate.exit()
        }
    }

    suspend fun typeRef(context: Context, params: JSONObject): JSONObject = withContext(Dispatchers.Main) {
        requireDevTools()
        if (!BrowserProbeGate.tryEnter()) return@withContext BrowserProbeGate.busyResult()
        try {
            main.removeCallbacks(closeIdle)
            val override = params.optString("script", "")
            val rawRef = params.optString("ref", "")
            val text: String? = if (params.has("text") && !params.isNull("text")) params.optString("text", "") else null
            if (override.isEmpty() && (rawRef.isEmpty() || text == null)) {
                throw RPCException(-32602, "Missing 'ref' or 'text' param")
            }
            if (override.isNotEmpty()) {
                val s = ensureSession(context)
                val result = runScript(s, override, params)
                updateAfterRun(s, result)
                envelope(result, s)
            } else {
                val s = session
                val gate = gateRef(s, rawRef)
                if (gate != null) return@withContext gate
                val ref = normalizeRef(rawRef)
                val identity = s!!.latest.getValue(ref)
                val expectedUrl = s.snapshotUrl!!
                val result = runScript(s, typeScript(ref, identity, expectedUrl, text!!), params)
                updateAfterRun(s, result)
                envelope(result, s)
            }
        } finally {
            main.postDelayed(closeIdle, IDLE_CLOSE_MS)
            BrowserProbeGate.exit()
        }
    }

    // ------------------------------------------------------------------
    // Host-side ref ledger
    // ------------------------------------------------------------------

    /**
     * Returns a `ref_stale` envelope when [rawRef] must not reach the target,
     * or null when the in-run identity check may proceed. A navigation since
     * the snapshot is rejected here, so no target JavaScript runs at all.
     */
    private fun gateRef(s: Session?, rawRef: String): JSONObject? {
        if (s == null || s.snapshotUrl == null) {
            return staleResult("no snapshot in this session; call debug.browser.snap first")
        }
        val live = s.liveUrl
        if (live != null && live != s.snapshotUrl) {
            return staleResult("page navigated to $live after the snapshot; call debug.browser.snap again")
        }
        val ref = normalizeRef(rawRef)
        return when {
            s.latest.containsKey(ref) -> null
            s.issued.containsKey(ref) ->
                staleResult("ref $ref was issued by an earlier snapshot; call debug.browser.snap again")
            else -> staleResult("ref $ref was not issued by the latest snapshot; call debug.browser.snap first")
        }
    }

    private fun recordSnapshot(s: Session, value: JSONObject) {
        val snap = value.optJSONObject("snapshot") ?: return
        val href = value.optString("href", "").ifEmpty { s.liveUrl ?: return }
        val nodes = snap.optJSONArray("nodes") ?: JSONArray()
        val map = LinkedHashMap<String, NodeIdentity>()
        for (i in 0 until nodes.length()) {
            val node = nodes.optJSONObject(i) ?: continue
            val ref = node.optString("ref", "")
            if (ref.isEmpty()) continue
            map[ref] = NodeIdentity(
                node.optString("role", ""),
                node.optString("name", ""),
                node.optString("stable_hint", ""),
            )
        }
        if (href != s.snapshotUrl) {
            // Refs are document-scoped: refs handed out on another document
            // must stay unusable, even if the numbering repeats.
            s.issued.clear()
        }
        s.snapshotUrl = href
        s.liveUrl = href
        s.latest = map
        s.issued.putAll(map)
    }

    private fun updateAfterRun(s: Session, result: JSONObject) {
        val value = result.optJSONObject("value") ?: return
        val after = value.optString("after", "").ifEmpty {
            value.optString("href", "")
        }
        if (after.isNotEmpty()) s.liveUrl = after
    }

    private fun normalizeRef(raw: String): String = if (raw.startsWith("@")) raw else "@$raw"

    // ------------------------------------------------------------------
    // Scripts
    // ------------------------------------------------------------------

    private fun snapScript(url: String, params: JSONObject): String {
        val scope = if (params.optString("scope", "") == "viewport") "viewport" else "full"
        val opts = JSONObject().put("scope", scope)
        val maxNodes = params.optInt("maxNodes", 0)
        val maxBytes = params.optInt("maxBytes", 0)
        if (maxNodes > 0) opts.put("max_nodes", maxNodes)
        if (maxBytes > 0) opts.put("max_bytes", maxBytes)
        val goto = if (url.isNotEmpty()) "await p.goto(${JSONObject.quote(url)});\n" else ""
        return goto +
            "const snap = await p.snapshot($opts);\n" +
            "const href = await p.evaluate(() => location.href);\n" +
            "const title = await p.title();\n" +
            "return {snapshot: snap, href: href, title: title};"
    }

    private fun identityCheck(ref: String, id: NodeIdentity, expectedUrl: String): String {
        val want = JSONObject()
            .put("ref", ref)
            .put("role", id.role)
            .put("name", id.name)
            .put("hint", id.hint)
        return "function stale(msg) { const e = new Error(msg); e.pocketCode = 'ref_stale'; throw e; }\n" +
            "const want = $want;\n" +
            "const expectUrl = ${JSONObject.quote(expectedUrl)};\n" +
            "const before = await p.evaluate(() => location.href);\n" +
            "if (before !== expectUrl) stale('page changed since the snapshot (' + before + ')');\n" +
            "const snap = await p.snapshot();\n" +
            "const nodes = snap.nodes || [];\n" +
            "const node = nodes.find(n => n.ref === want.ref);\n" +
            "if (!node) stale('ref ' + want.ref + ' is not in a fresh snapshot; call debug.browser.snap again');\n" +
            "if ((node.role || '') !== want.role || (node.name || '') !== want.name || (node.stable_hint || '') !== want.hint) {\n" +
            "  stale('ref ' + want.ref + ' now maps to a different element (' + node.role + ' \"' + node.name + '\")');\n" +
            "}\n"
    }

    private fun clickScript(ref: String, id: NodeIdentity, expectedUrl: String): String {
        return identityCheck(ref, id, expectedUrl) +
            "const clicked = await p.click(want.ref);\n" +
            "let after = before;\n" +
            "for (let i = 0; i < 15; i++) {\n" +
            "  await p.sleep(300);\n" +
            "  let href = null;\n" +
            "  try { href = await p.evaluate(() => location.href); } catch (e) { href = null; }\n" +
            "  if (href) after = href;\n" +
            "  if (after !== before) break;\n" +
            "}\n" +
            "let title = '';\n" +
            "try { title = await p.title(); } catch (e) {}\n" +
            "let text = '';\n" +
            "try { text = await p.evaluate(() => (document.body ? document.body.innerText : '').slice(0, 300)); } catch (e) {}\n" +
            "return {ref: want.ref, name: want.name, clicked: clicked, before: before, after: after,\n" +
            "        urlChanged: before !== after, title: title, text: text, nodes: nodes.length};"
    }

    private fun typeScript(ref: String, id: NodeIdentity, expectedUrl: String, text: String): String {
        return identityCheck(ref, id, expectedUrl) +
            "const typed = await p.type(want.ref, ${JSONObject.quote(text)});\n" +
            "await p.sleep(250);\n" +
            "let readback = null;\n" +
            "try {\n" +
            "  readback = await p.evaluate(() => {\n" +
            "    const el = document.activeElement;\n" +
            "    if (!el) return null;\n" +
            "    return {tag: el.tagName, value: (el.value === undefined ? null : el.value),\n" +
            "            text: (el.textContent || '').slice(0, 200)};\n" +
            "  });\n" +
            "} catch (e) {}\n" +
            "return {ref: want.ref, name: want.name, typed: typed, before: before, readback: readback};"
    }

    // ------------------------------------------------------------------
    // Session lifecycle (main thread)
    // ------------------------------------------------------------------

    private fun ensureSession(context: Context): Session {
        session?.let { return it }
        val app = context.applicationContext
        val driver = WebView(app)
        val target = WebView(app)
        // MiniPilot routes WebView traffic through WebViewNetworkProxy; a
        // request without credentials comes back as HTTP 407. Answer the
        // proxy's auth challenge exactly like the run/net probes do.
        val delegate = object : pocketagent.engines.webview.android.TargetWebViewDelegate {
            override fun onReceivedHttpAuthRequest(
                view: WebView?,
                handler: android.webkit.HttpAuthHandler,
                host: String?,
                realm: String?,
            ) {
                if (!com.openminis.app.network.WebViewNetworkProxy.answerAuth(handler, host, realm, view?.url)) {
                    handler.cancel()
                }
            }
        }
        val engine = AndroidBrowserRun(driver, target, BrowserRunOptions(), targetDelegate = delegate)
        return Session(driver, target, engine).also { session = it }
    }

    private fun closeSession() {
        val s = session ?: return
        session = null
        runCatching { s.engine.close() }
        runCatching { s.driver.loadUrl("about:blank") }
        runCatching { s.driver.destroy() }
        runCatching { s.target.loadUrl("about:blank") }
        runCatching { s.target.destroy() }
    }

    // ------------------------------------------------------------------
    // Result plumbing
    // ------------------------------------------------------------------

    private suspend fun runScript(s: Session, script: String, params: JSONObject): JSONObject {
        val options = BrowserRunOptions(
            timeoutMs = params.optLong("timeoutMs", 60_000L),
            navigationTimeoutMs = params.optLong("navigationTimeoutMs", 15_000L),
            opTimeoutMs = params.optLong("opTimeoutMs", 30_000L),
        )
        val deferred = CompletableDeferred<String>()
        s.engine.start(script, options) { result ->
            deferred.complete(result.toJson().toString())
        }
        return JSONObject(deferred.await())
    }

    private fun envelope(result: JSONObject, s: Session): JSONObject = JSONObject().apply {
        put("ok", result.optBoolean("ok", false))
        put("status", result.optString("status", "unknown"))
        put("value", result.opt("value"))
        put("err", result.opt("err"))
        put("logs", result.opt("logs"))
        put("navigations", result.opt("navigations"))
        put("ms", result.optLong("ms", 0))
        put(
            "session",
            JSONObject().apply {
                put("snapshotUrl", s.snapshotUrl ?: JSONObject.NULL)
                put("liveUrl", s.liveUrl ?: JSONObject.NULL)
                put("refs", s.latest.size)
                put("issuedRefs", s.issued.size)
            },
        )
    }

    private fun staleResult(message: String): JSONObject = JSONObject().apply {
        put("ok", false)
        put("status", "failed")
        put("value", JSONObject.NULL)
        put(
            "err",
            JSONObject().apply {
                put("message", message)
                put("code", "ref_stale")
                put("name", "PocketError")
                put("line", 1)
                put("col", 1)
            },
        )
        put("logs", JSONArray())
        put("navigations", JSONArray())
        put("ms", 0)
    }
}
