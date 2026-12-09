package com.openminis.app.debug

import android.content.Context
import com.openminis.app.BuildConfig
import com.openminis.app.a11yflow.WriteSwitch
import com.openminis.app.a11yflow.WriteSwitchStore
import com.openminis.app.accessibility.A11yWebAccessibility
import com.openminis.app.accessibility.A11yWebAccessibilityStore
import com.openminis.app.accessibility.MinisAccessibilityService
import com.openminis.app.pocketagent.PaymentPreferencePrompt
import com.openminis.app.pocketagent.PaymentPreferenceStore
import org.json.JSONArray
import org.json.JSONObject

/**
 * A 阶段（写开关 / 任务支付方式）的调试入口，DEV_TOOLS 限定。
 *
 * 这些方法只暴露**宿主自己的配置与卡片**，不执行能力、不碰契约：
 *  - `debug.pocket.writeSwitch`：读/写逐能力写开关（默认关）；
 *  - `debug.pocket.payment.get`：读取任务级支付方式（scope=task:<id>）；
 *  - `debug.pocket.payment.prompt`：在 App 根级弹出支付方式卡片（默认只到付款页），
 *    复用 [com.openminis.app.ui.chat.LocalActionApprovalCenter]；
 *  - `debug.pocket.webAccessibility`：读/写增强 Web 无障碍运行时开关（默认开）。
 *
 * 存在的目的：让验收可以在真机上观测“默认关 / 逐项放行 / 卡片默认项”，
 * 而不需要为每个场景重新打包。
 */
internal object PocketPaymentDebugMethods {

    private const val METHOD_SWITCH = "debug.pocket.writeSwitch"
    private const val METHOD_PAYMENT_GET = "debug.pocket.payment.get"
    private const val METHOD_PAYMENT_PROMPT = "debug.pocket.payment.prompt"
    private const val METHOD_WEB_A11Y = "debug.pocket.webAccessibility"

    val specs: List<DebugMethodRegistry.MethodSpec> = listOf(
        DebugMethodRegistry.MethodSpec(
            name = METHOD_SWITCH,
            description = "[A-stage] Read or replace the host per-capability write switch (default off, empty allow). " +
                "Writes are refused with E_CAPABILITY_WRITE_DISABLED before governance; nothing here registers an execution surface.",
            params = listOf(
                DebugMethodRegistry.ParamSpec("enabled", "boolean", false, null, "Set the switch. Omit to only read."),
                DebugMethodRegistry.ParamSpec("allow", "[string]", false, null, "Per-capability whitelist; requires `enabled`."),
            ),
            returns = "{enabled, allow:[...], path}",
            example = JSONObject().put("enabled", true).put("allow", JSONArray().put("add_to_cart")),
        ),
        DebugMethodRegistry.MethodSpec(
            name = METHOD_PAYMENT_GET,
            description = "[A-stage] Read the task-scoped payment preference (scope=task:<task_id>). " +
                "Absent rows report the default CONFIRM_AT_PAGE.",
            params = listOf(
                DebugMethodRegistry.ParamSpec("task_id", "string", true, null, "Task id used as scope=task:<id>."),
            ),
            returns = "{task_id, scope, mode, max_amount_cents, default_mode}",
            example = JSONObject().put("task_id", "demo-task"),
        ),
        DebugMethodRegistry.MethodSpec(
            name = METHOD_PAYMENT_PROMPT,
            description = "[A-stage] Show the payment-method card at the app root (choices: confirm_at_page default, direct_pay). " +
                "The choice is persisted as scope=task:<task_id>. DEBUG only; the app must be in the foreground.",
            params = listOf(
                DebugMethodRegistry.ParamSpec("task_id", "string", true, null, "Task id used as scope=task:<id>."),
                DebugMethodRegistry.ParamSpec("session_id", "string", false, null, "Chat session id shown in the preview; defaults to a probe session."),
            ),
            returns = "{registered, task_id, scope, default_choice, choices:[{id,title}]}",
            example = JSONObject().put("task_id", "demo-task"),
        ),
        DebugMethodRegistry.MethodSpec(
            name = METHOD_WEB_A11Y,
            description = "[A-a11y-web] Read or replace the runtime enhanced-Web-accessibility switch " +
                "(default on). Toggling clears/sets FLAG_REQUEST_ENHANCED_WEB_ACCESSIBILITY on the live " +
                "MinisAccessibilityService without rebuilding the APK; a later service rebind re-applies it.",
            params = listOf(
                DebugMethodRegistry.ParamSpec("enabled", "boolean", false, null, "Set the switch. Omit to only read."),
            ),
            returns = "{enabled, path, service_connected}",
            example = JSONObject().put("enabled", false),
        ),
    )

    suspend fun dispatch(context: Context, method: String, params: JSONObject): Any {
        if (!BuildConfig.DEV_TOOLS) {
            throw RPCException(-32601, "Method not found: $method. Call 'rpc.discover' to list available methods.")
        }
        return when (method) {
            METHOD_SWITCH -> writeSwitch(context, params)
            METHOD_PAYMENT_GET -> paymentGet(context, params)
            METHOD_PAYMENT_PROMPT -> paymentPrompt(context, params)
            METHOD_WEB_A11Y -> webAccessibility(context, params)
            else -> throw RPCException(-32601, "Method not found: $method")
        }
    }

    private fun writeSwitch(context: Context, params: JSONObject): JSONObject {
        if (params.has("enabled") || params.has("allow")) {
            val enabled = params.optBoolean("enabled", false)
            val allow = params.optJSONArray("allow")?.let { array ->
                (0 until array.length()).mapNotNull { index -> array.optString(index).trim().takeIf(String::isNotEmpty) }.toSet()
            }.orEmpty()
            WriteSwitchStore.save(context, WriteSwitch(enabled = enabled, allow = allow))
        }
        return switchJson(WriteSwitchStore.load(context), WriteSwitchStore.file(context).absolutePath)
    }

    /** 测试用：应用一次读写并返回生效的开关。 */
    internal fun writeSwitchForTest(context: Context, params: JSONObject = JSONObject()): WriteSwitch {
        writeSwitch(context, params)
        return WriteSwitchStore.load(context)
    }

    private fun webAccessibility(context: Context, params: JSONObject): JSONObject {
        if (params.has("enabled")) {
            val raw = params.opt("enabled")
            if (raw !is Boolean) throw RPCException(-32602, "enabled must be a boolean")
            A11yWebAccessibilityStore.save(context, A11yWebAccessibility(enabled = raw))
            // 让正在运行的服务立刻置/清 flag；服务未绑定时由下次 onServiceConnected 生效。
            MinisAccessibilityService.getInstance()?.refreshWebAccessibilityPreference()
        }
        val value = A11yWebAccessibilityStore.load(context)
        return JSONObject()
            .put("enabled", value.enabled)
            .put("path", A11yWebAccessibilityStore.file(context).absolutePath)
            .put("service_connected", MinisAccessibilityService.getInstance() != null)
    }

    /** 测试用：应用一次读写并返回生效的增强 Web 无障碍开关。 */
    internal fun webAccessibilityForTest(
        context: Context,
        params: JSONObject = JSONObject(),
    ): A11yWebAccessibility {
        webAccessibility(context, params)
        return A11yWebAccessibilityStore.load(context)
    }

    private fun switchJson(switch: WriteSwitch, path: String): JSONObject = JSONObject()
        .put("enabled", switch.enabled)
        .put("allow", JSONArray(switch.allow.sorted()))
        .put("path", path)

    private fun paymentGet(context: Context, params: JSONObject): JSONObject {
        val taskId = params.optString("task_id").trim()
        if (taskId.isEmpty()) throw RPCException(-32602, "task_id is required")
        val preference = PaymentPreferenceStore.get(context, taskId)
        return JSONObject()
            .put("task_id", taskId)
            .put("scope", preference.scope)
            .put("mode", if (preference.mode == pocketagent.auth.PaymentMode.DIRECT_PAY) "direct_pay" else "confirm_at_page")
            .put("max_amount_cents", preference.maxAmountCents)
            .put("default_mode", "confirm_at_page")
    }

    private fun paymentPrompt(context: Context, params: JSONObject): JSONObject {
        val taskId = params.optString("task_id").trim()
        if (taskId.isEmpty()) throw RPCException(-32602, "task_id is required")
        val sessionId = params.optString("session_id").trim().ifEmpty { "payment-preference-probe" }
        val card = PaymentPreferencePrompt.ask(context, sessionId, taskId)
        val choices = JSONArray()
        card.choices.forEach { choice ->
            choices.put(JSONObject().put("id", choice.id).put("title", choice.title))
        }
        return JSONObject()
            .put("registered", true)
            .put("task_id", taskId)
            .put("scope", "task:$taskId")
            .put("default_choice", card.defaultChoiceId ?: JSONObject.NULL)
            .put("choices", choices)
    }
}
