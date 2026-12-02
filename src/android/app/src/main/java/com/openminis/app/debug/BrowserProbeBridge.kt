package com.openminis.app.debug

import android.content.Context
import org.json.JSONObject

/**
 * [T-004] Reflective hop from the debug RPC dispatcher to the debug/perf-only
 * browser_run coexistence probe.
 *
 * The probe itself lives in the `probe` source set (it needs the pocket-agent
 * JAR), which only `debug` and `perf` compile. Keeping this hop reflective is
 * what stops the release variant from depending on that JAR at all.
 */
internal object BrowserProbeBridge {

    private const val IMPL = "com.openminis.app.probe.PocketBrowserRunProbe"

    fun handle(context: Context, params: JSONObject): Any {
        val cls = try {
            Class.forName(IMPL)
        } catch (_: Throwable) {
            throw RPCException(-32601, "browser_run probe is not built into this variant")
        }
        val method = cls.getMethod("run", Context::class.java, JSONObject::class.java)
        return try {
            method.invoke(null, context, params) ?: JSONObject()
        } catch (e: java.lang.reflect.InvocationTargetException) {
            val cause = e.targetException ?: e
            throw RPCException(-32000, cause.message ?: cause.javaClass.simpleName)
        }
    }
}
