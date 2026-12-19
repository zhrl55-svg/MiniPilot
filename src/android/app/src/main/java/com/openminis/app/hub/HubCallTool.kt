package com.openminis.app.hub

import android.content.Context
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.tools.ToolExecutionResult
import org.json.JSONObject

/**
 * The `hub_call` tool (contract M4): one tool, one action, one target.
 *
 * Two rules the contract insists on and that this file implements:
 *  - the `device` enum is rebuilt from the live device table, so the model
 *    never has to guess an id;
 *  - the result carries a provenance marker ([PROVENANCE_PREFIX]). Without it
 *    the model cannot tell the remote output from one of its own local tool
 *    results, and the semantics of the turn fall apart.
 */
object HubCallTool {
    const val NAME = "hub_call"

    /** M4 — the marker that tells the model where the output came from. */
    const val PROVENANCE_PREFIX = "[来自 %s] "

    /** The actions the PC side implements (contract C3.1 / C3.2). */
    val ACTIONS = listOf(
        "info", "shell", "files", "file.get", "file.put", "screen", "mode.set",
        "rules.list", "rules.remove", "rules.clear", "notify", "message",
    )

    fun definition(devices: List<String>): AgentToolDefinition = AgentToolDefinition(
        name = NAME,
        description = "Run an action on another device of your account (a computer that is signed " +
            "in to the same relay) — read its files, list a directory, run a shell command there, " +
            "take a screenshot of its screen, or pop a desktop notification there. The other device " +
            "answers, and a risky action (anything that writes) asks the person for approval on " +
            "this phone first. Use it for work that belongs to the other machine: building there, " +
            "reading a log file there, checking a service there, telling the person on that screen " +
            "that something is done. The output comes back tagged with the device it came from.",
        parameters = mapOf(
            "tool_title" to AgentToolParam("string", "A concise 5-10 word summary shown to the user on the block in the tool bar and in the transcript. Use the same language as the user."),
            "device" to AgentToolParam(
                "string",
                "The remote device to act on — one of the devices currently online in your account.",
                enumValues = devices.ifEmpty { listOf("（暂无在线设备）") },
            ),
            "action" to AgentToolParam(
                "string",
                "What to do on that device. `info`: system facts (includes the current approval mode). " +
                    "`shell`: run one command (/bin/sh -c). " +
                    "`files`: list a directory. `file.get`: read a file (base64 comes back; prefer `files` " +
                    "or `shell` for small reads). `file.put`: write a file. `screen`: a screenshot of the screen. " +
                    "`mode.set`: change how often that device asks for approval (`ask` every step, `smart` " +
                    "read-only free + 10-minute grants, `auto` project mode: ordinary shell writes/builds/git, " +
                    "file.put, screen and rules.* run free; only destructive deletes, money actions and mode " +
                    "changes ask). A mode change always asks the person first. " +
                    "`notify`: pop a desktop notification on that device, with the given title and body. " +
                    "`message`: send a real-time chat message to that device (args {text, reply?}); " +
                    "the other side's agent receives it and can answer without a tool call. " +
                    "Set reply=false for an FYI that needs no answer.",
                enumValues = ACTIONS,
            ),
            "args" to AgentToolParam(
                "object",
                "The arguments of the action: shell → {command, cwd?, timeout_ms?}; files → {path?, depth?}; " +
                    "file.get → {path, offset?, length?}; file.put → {path, mime, data(base64)}; " +
                    "screen → {display?}; info → {} (includes mode and allow_rules); " +
                    "mode.set → {mode: ask|smart|auto}; " +
                    "rules.list / rules.remove / rules.clear → {} / {key} / {} (manage PC auto-approval); " +
                    "notify → {title?, body?, receipt?} — title/body optional, title defaults to \"minis\"; " +
                    "receipt is an optional machine-readable handover " +
                    "{re, status: working|done|blocked, summary, artifacts:[{path, sha256?, lines?}], needs:[…]} " +
                    "that the other side can read without parsing the text; " +
                    "message → {text, reply?} — a real-time chat message (reply defaults to true).",
            ),
        ),
        required = listOf("tool_title", "device", "action", "args"),
        propertyOrdering = listOf("tool_title", "device", "action", "args"),
    )

    /**
     * Run the call and render the answer for the transcript.
     *
     * @param sessionId the chat session the card of a pending approval belongs to.
     * @param toolCallId the tool call's own id — the approval card is rendered
     *   inside this tool block, so the person answers next to the request.
     */
    suspend fun execute(
        argsJson: String,
        sessionId: String,
        toolCallId: String,
        context: Context,
    ): ToolExecutionResult {
        val args = try {
            JSONObject(argsJson)
        } catch (e: Exception) {
            return ToolExecutionResult("参数不是合法 JSON：${e.message}", false)
        }
        val deviceName = args.optString("device", "").trim()
        val action = args.optString("action", "").trim()

        if (deviceName.isEmpty() || action.isEmpty()) {
            return ToolExecutionResult("device 与 action 都要填。", false)
        }
        val device = Hub.find(deviceName)
        if (device == null) {
            val online = Hub.onlineTargetNames()
            return ToolExecutionResult(
                "找不到设备「$deviceName」。当前在线：${if (online.isEmpty()) "无" else online.joinToString(", ")}",
                false,
            )
        }
        if (!device.online) {
            return ToolExecutionResult("设备「${device.name}」不在线。", false)
        }
        if (!ACTIONS.contains(action)) {
            return ToolExecutionResult("不支持的动作：$action", false)
        }
        // [self-improve 2026-12-19 B] Name the broken field before anything
        // goes on the wire. Previously a bad `args` (stringified, double
        // encoded, a placeholder, or missing the action's field) became an
        // empty object and the PC answered only "shell needs args.command".
        actionArgsProblem(args, action)?.let {
            return ToolExecutionResult(it, false)
        }
        val actionArgs = actionArgs(args)

        // [T-hub-message-push] `message` is not a call — there is nothing to
        // execute on the other side. It is an account-level event; the model
        // gets an immediate sent/failed answer instead of a 15-minute call.
        if (action == "message") {
            val text = actionArgs.optString("text", "").trim()
            if (text.isEmpty()) {
                return ToolExecutionResult("message 需要 args.text", false)
            }
            val body = JSONObject()
                .put("stage", "message")
                .put("id", "p-${System.currentTimeMillis()}")
                .put("text", text.take(4000))
                .put("reply", actionArgs.optBoolean("reply", true))
            val ok = Hub.sendEvent(device.id, body)
            val prefix = PROVENANCE_PREFIX.format(device.name)
            return ToolExecutionResult(
                if (ok) prefix + "消息已实时发出" else prefix + "发送失败：hub 通道不在线",
                ok,
            )
        }

        // [T-hub-receipt] A notify may carry a machine-readable handover.
        // It is checked here, before anything goes on the wire, so the model
        // learns that the object was wrong instead of the other side storing
        // a half-valid receipt.
        if (action == "notify") {
            val problem = receiptProblem(actionArgs)
            if (problem != null) {
                return ToolExecutionResult("receipt 不合法：$problem", false)
            }
        }

        val result = Hub.call(device.id, action, actionArgs, sessionId, toolCallId)
        val prefix = PROVENANCE_PREFIX.format(device.name)
        if (!result.ok) {
            val why = when (result.error) {
                "not_allowed" -> "对方拒绝了这次操作（${result.message.orEmpty()}）"
                "device_offline" -> "对方不在线"
                "not_controllable" -> "对方没有开放远程控制"
                "timeout" -> "对方没有在期限内回应"
                "rate_limited" -> "对方暂时不接受更多请求，稍后再试"
                else -> result.message?.takeIf { it.isNotBlank() } ?: result.error ?: "未知错误"
            }
            return ToolExecutionResult(prefix + "失败：$why", false)
        }
        val rendered = render(result.body, context, sessionId)
        // A screenshot is a picture: hand it to the model as an image, not
        // as a path it has to go and read.
        val image = imageBytes(result.body)
        return ToolExecutionResult(prefix + rendered, true, imageData = image)
    }

    /** The body of a `shell` result reads like a terminal; the rest is JSON. */
    private fun render(body: JSONObject?, context: Context, sessionId: String): String {
        if (body == null) return "（空结果）"
        if (body.has("stdout") || body.has("exit_code")) {
            val sb = StringBuilder()
            sb.append("exit_code=").append(body.optInt("exit_code", 0))
            body.optString("duration_ms").takeIf { it.isNotBlank() }?.let { sb.append(" ").append(it).append("ms") }
            if (body.optBoolean("truncated", false)) sb.append(" (输出被截断)")
            sb.append("\n")
            val out = body.optString("stdout", "")
            if (out.isNotEmpty()) sb.append(out.trimEnd()).append("\n")
            val err = body.optString("stderr", "")
            if (err.isNotBlank()) sb.append("--- stderr ---\n").append(err.trimEnd()).append("\n")
            return sb.toString().trimEnd()
        }
        val slim = JSONObject()
        for (k in body.keys()) {
            if (k == "data") {
                // P2.5: the bytes are the point of the action. Write them
                // where the model can actually reach them and say where —
                // a character count made `screen` and `file.get` useless.
                val landed = land(context, sessionId, body.optString(k), body.optString("mime", "application/octet-stream"))
                if (landed == null) {
                    slim.put(k, "<${body.optString(k).length} base64 字符，未能落盘>")
                } else {
                    slim.put(k, landed)
                }
            } else {
                slim.put(k, body.opt(k))
            }
        }
        return slim.toString(2)
    }

    /**
     * [T-hub-receipt] Why a notify's receipt is refused, or null when it is
     * fine.
     *
     * The check happens before anything goes on the wire, so the model learns
     * that the object was wrong instead of the other side storing a
     * half-valid receipt.
     */
    internal fun receiptProblem(args: JSONObject): String? {
        if (!args.has("receipt") || args.isNull("receipt")) return null
        val problems = HubReceipt.problems(args.optJSONObject("receipt"))
        if (problems.isEmpty()) return null
        return problems.joinToString("；")
    }

    /**
     * "args" is an object in the schema, but a model may hand it over as a
     * JSON string. Accept both: an empty args made the PC answer
     * "shell needs args.command" instead of running anything.
     *
     * [self-improve 2026-12-19 B] Also unwraps multi-encoded strings
     * (`"\"{...}\""`), and [actionArgsProblem] reports which field/layer is
     * wrong when the value cannot become a JSON object.
     */
    internal fun actionArgs(args: JSONObject): JSONObject = when (val raw = args.opt("args")) {
        is JSONObject -> raw
        is String -> parseArgsString(raw) ?: JSONObject()
        else -> JSONObject()
    }

    /** Parse a possibly multi-encoded JSON-object string (up to 3 layers). */
    private fun parseArgsString(raw: String): JSONObject? {
        var text = raw.trim()
        repeat(3) {
            if (text.startsWith("{")) {
                return runCatching { JSONObject(text) }.getOrNull()
            }
            val unquoted = runCatching { JSONObject("{\"v\":$text}").optString("v", "") }.getOrNull()
            if (unquoted.isNullOrBlank() || unquoted == text) return null
            text = unquoted.trim()
        }
        return null
    }

    /** A short example of the action's args shape, for error messages. */
    private fun exampleArgs(action: String): String = when (action) {
        "shell" -> """{"command":"ls -la"}"""
        "files" -> """{"path":"."}"""
        "file.get" -> """{"path":"a.txt"}"""
        "file.put" -> """{"path":"a.txt","mime":"text/plain","data":"<base64>"}"""
        "mode.set" -> """{"mode":"auto"}"""
        "rules.remove" -> """{"key":"shell:ls"}"""
        "message" -> """{"text":"..."}"""
        else -> "{}"
    }

    private fun jsonType(value: Any?): String = when (value) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> "JSONObject"
        is org.json.JSONArray -> "JSONArray"
        is String -> "String"
        is Boolean -> "boolean"
        is Number -> "number"
        else -> value.javaClass.simpleName
    }

    /**
     * Why [args] cannot be used for [action], or null when it is fine.
     * Names the offending field, the expected type and what actually arrived.
     */
    internal fun actionArgsProblem(args: JSONObject, action: String): String? {
        val raw = args.opt("args")
        val obj: JSONObject = when {
            raw == null || raw == JSONObject.NULL -> JSONObject()
            raw is JSONObject -> raw
            raw is String -> {
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) {
                    return "动作 $action 的 args 是空字符串；期望 JSON 对象，例如 ${exampleArgs(action)}"
                }
                if (trimmed.equals(action, ignoreCase = true)) {
                    return "动作 $action 的 args 收到的是动作名占位符 String「$trimmed」，不是参数对象；" +
                        "期望 JSON 对象，例如 ${exampleArgs(action)}"
                }
                parseArgsString(trimmed) ?: return "动作 $action 的 args 期望 JSON 对象，实际收到 " +
                    "String「${trimmed.take(120)}」（不是可解析的 JSON 对象；" +
                    "请直接传对象，例如 ${exampleArgs(action)}）"
            }
            else -> return "动作 $action 的 args 期望 JSON 对象，实际收到 ${jsonType(raw)}「${raw.toString().take(80)}」"
        }

        fun requireString(key: String): String? {
            val v = obj.opt(key)
            if (v == null || v == JSONObject.NULL) {
                return "动作 $action 缺少必填字段 args.$key（期望 string，实际缺失）；例如 ${exampleArgs(action)}"
            }
            if (v !is String) {
                return "动作 $action 的 args.$key 期望 string，实际收到 ${jsonType(v)}「${v.toString().take(80)}」"
            }
            if (v.isBlank()) {
                return "动作 $action 的 args.$key 为空字符串（期望非空 string）"
            }
            return null
        }

        return when (action) {
            "shell" -> requireString("command")
            "files", "file.get" -> requireString("path")
            "file.put" -> requireString("path") ?: requireString("data")
            "mode.set" -> requireString("mode")
            "rules.remove" -> requireString("key")
            "message" -> requireString("text")
            else -> null
        }
    }

    /**
     * Write the payload where the sandbox can actually read it.
     *
     * The bytes land in the chat session's own offloads directory
     * (`filesDir/minis-sessions/<sessionId>/offloads`), which PRoot
     * bind-mounts at `/var/minis/offloads` for that session (see
     * [com.openminis.app.sandbox.SessionMounts]) — so the model can read
     * the file back from inside the sandbox at the path we report.
     *
     * The external-files-dir copy the old code used had no such mount:
     * the guest never saw the `hub` subdirectory, so `file.get` handed
     * the model a "已落盘" message and nothing it could open.
     */
    private fun land(context: Context, sessionId: String, data: String, mime: String): String? {
        if (data.isEmpty()) return null
        return try {
            val bytes = android.util.Base64.decode(data, android.util.Base64.DEFAULT)
            val out = java.io.File(context.filesDir, "minis-sessions/$sessionId/offloads").also { it.mkdirs() }
            val ext = when {
                mime.contains("png") -> "png"
                mime.contains("jpeg") || mime.contains("jpg") -> "jpg"
                mime.contains("json") -> "json"
                mime.contains("text") -> "txt"
                else -> "bin"
            }
            val file = java.io.File(out, "remote-${System.currentTimeMillis()}.$ext")
            file.writeBytes(bytes)
            "已落盘 ${file.length()} 字节：/var/minis/offloads/${file.name}"
        } catch (e: Exception) {
            null
        }
    }

    /** The decoded picture of a `screen` result, for the model to look at. */
    private fun imageBytes(body: JSONObject?): ByteArray? {
        val data = body?.optString("data") ?: return null
        if (!body.optString("mime", "").startsWith("image/")) return null
        if (data.isEmpty()) return null
        return try {
            android.util.Base64.decode(data, android.util.Base64.DEFAULT)
        } catch (e: Exception) {
            null
        }
    }
}
