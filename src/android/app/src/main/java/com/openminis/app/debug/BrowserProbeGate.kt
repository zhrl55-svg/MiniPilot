package com.openminis.app.debug

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * T-010: one browser probe run at a time, across debug RPC calls.
 *
 * `BrowserRun.start` already rejects a second run with `busy` for the *same*
 * engine, but every probe RPC builds its own `AndroidBrowserRun`, so two
 * concurrent RPCs used to create two WebView pairs and run over each other.
 * The engine contract is one visible target page, so enforce the same `busy`
 * outcome at the RPC boundary. The result shape matches the engine's own
 * busy failure (`ok=false`, `status=failed`, `err.code=busy`).
 */
internal object BrowserProbeGate {
    private val inFlight = AtomicBoolean(false)

    fun tryEnter(): Boolean = inFlight.compareAndSet(false, true)

    fun exit() {
        inFlight.set(false)
    }

    fun busyResult(): JSONObject = JSONObject().apply {
        put("ok", false)
        put("status", "failed")
        put("value", JSONObject.NULL)
        put(
            "err",
            JSONObject().apply {
                put("message", "a run is already active")
                put("code", "busy")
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
