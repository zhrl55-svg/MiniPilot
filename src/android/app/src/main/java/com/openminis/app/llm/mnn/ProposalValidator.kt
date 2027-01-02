package com.openminis.app.llm.mnn

import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import org.json.JSONArray
import org.json.JSONObject

/**
 * [m-20270102-003] P0-2：提案校验器（Drexcules `validate_call` 的移植）。
 *
 * 任何模型产出的工具调用 —— 本地 0.3B 抽参（调用点①，快路径入口）与云端
 * plan（调用点②，`ChatViewModel.executeTool` 入口）—— 在执行前过同一道验；
 * held 的调用绝不执行，诊断记下结构化原因。
 *
 * ## 「填已有值」与「自由生成文本」分开校验
 * - [SlotClass.FILL_EXISTING]（path / url / command / old_string / new_string /
 *   query）：值必须来自用户原话，可被规则从原话推导（`LocalIntentPlanner.fillByRule`）。
 *   校验 = 逐词/子序列比对原话；规则推导出来的值天然过这一关，所以「模型没吐好」
 *   时这类槽位不再整体回退云端，而是用规则推导的提案继续本地执行。
 * - [SlotClass.FREE_TEXT]（content 等要理解语义的槽位）：唯一无法从原话确定性
 *   推导的类别，只校验「值是否可由原话推出」（子序列）。不过 → [REASON_FREE_TEXT_HELD]，
 *   这是改造后**唯一**会让本地提案整体回退云端的类别（带初稿提示交给云端校验）。
 *
 * ## 旧三类低置信回退的收敛（D/B/A 的 B）
 * 旧行为：`not-json` / `missing-required` / `value-not-in-utterance` 三类一律整体
 * 回退云端。现在回退与否不再由旧类名决定，而由校验结果决定：
 * - 填已有值槽位：三类都走规则推导 + 校验 → 通过则本地执行（不再回退）；
 * - 自由生成文本槽位：三类都收敛为同一类 `free-text-held` → 回退云端。
 *
 * ## 危险动作单独判定
 * 发消息、支付、删除、改系统设置等危险动作走 [classifyDanger]，与普通结构校验
 * 分开记录（`danger=[…] judged=…`）；危险动作的判定不完整（如 local_capability
 * 的能力/动作不认识、shell 命令为空）→ held。
 *
 * ## hold_repeats
 * 失败调用在什么都没变的情况下原样重提 → 拦一次，返回缓存的失败原因；再提一次
 * 放行（只拦一次）。见 [RepeatGuard]。
 */
object ProposalValidator {

    /** 槽位类别：填已有值 vs 自由生成文本。 */
    enum class SlotClass(val code: String) {
        FILL_EXISTING("fill-existing"),
        FREE_TEXT("free-text"),
    }

    /** 填已有值槽位：值必须逐词（verbatim）或子序列来自用户原话。 */
    val FILL_EXISTING_SLOTS: Set<String> = setOf("path", "url", "command", "old_string", "new_string", "query")

    /** 自由生成文本槽位：要理解语义的槽位。 */
    val FREE_TEXT_SLOTS: Set<String> = setOf("content")

    fun slotClass(slot: String): SlotClass =
        if (slot in FREE_TEXT_SLOTS) SlotClass.FREE_TEXT else SlotClass.FILL_EXISTING

    // ── held 原因码（诊断 / trace 用） ─────────────────────────────
    const val REASON_TOOL_NOT_ALLOWED = "tool-not-allowed"
    const val REASON_MISSING_REQUIRED = "missing-required"
    const val REASON_TYPE_MISMATCH = "type-mismatch"
    const val REASON_EMPTY_OR_NUL = "empty-or-nul"
    const val REASON_FILL_INVALID = "fill-existing-invalid"
    const val REASON_FREE_TEXT_HELD = "free-text-held"
    const val REASON_DANGER_INCOMPLETE = "danger-incomplete"
    const val REASON_REPEAT_HELD = "repeat-held"

    /**
     * 云端工具名白名单：`executeTool` 分发器认识的全部工具名（含历史别名）。
     * 与分发器一一对应 —— 新增工具必须同时登记在这里和 executeTool。
     */
    val CLOUD_TOOL_WHITELIST: Set<String> = setOf(
        "amap_search", "news_search", "stock_quote",
        "pocket_capability", "train_12306",
        "notifications", "health_query", "health_write", "web_search",
        "file_read", "file_write", "file_edit", "read_image",
        "shell_execute", "browser_use",
        "hub_call", "memory_write", "memory_get",
        "local_capability",
        "subagent_task", "delegate_task", "agent_status",
        "user_ask", "switch_mode",
    )

    /** 展示摘要字段：不参与必填校验（与 preflight 一致）。 */
    private val NON_BLOCKING = setOf("tool_title")

    /** 允许空串的 (tool, field)：file_edit.new_string="" 是「删除 old_string」的文档写法。 */
    private val EMPTY_STRING_ALLOWED: Map<String, Set<String>> =
        mapOf("file_edit" to setOf("new_string"))

    /** 逐词校验的槽位（与 LocalIntentPlanner.verbatimSlots 同一集合）。 */
    private val VERBATIM_SLOTS = setOf("path", "url", "command", "old_string", "new_string")

    /** 一条校验检查项。 */
    data class Check(val name: String, val ok: Boolean, val detail: String = "") {
        fun format(): String =
            if (detail.isEmpty()) "$name:${if (ok) "ok" else "FAIL"}"
            else "$name:${if (ok) "ok" else "FAIL"}($detail)"
    }

    /** 校验结论。 */
    sealed class Verdict {
        abstract val checks: List<Check>
        abstract val danger: List<String>
        abstract val dangerJudged: Boolean

        /** 结构化摘要：trace / 诊断里能直接看出每项检查与危险动作判定。 */
        abstract fun summary(): String

        data class Approved(
            val args: JSONObject,
            override val checks: List<Check>,
            override val danger: List<String> = emptyList(),
            override val dangerJudged: Boolean = true,
        ) : Verdict() {
            override fun summary(): String =
                "checks=[${checks.joinToString(",") { it.format() }}] " +
                    "danger=[${danger.joinToString(",")}] dangerJudged=$dangerJudged -> approved"

            /** 命中的规则（诊断 rules 字段用）。 */
            val ruleHit: String get() = "P02:proposal-approved"
        }

        data class Held(
            val reason: String,
            val detail: String,
            override val checks: List<Check>,
            override val danger: List<String> = emptyList(),
            override val dangerJudged: Boolean = true,
        ) : Verdict() {
            override fun summary(): String =
                "checks=[${checks.joinToString(",") { it.format() }}] " +
                    "danger=[${danger.joinToString(",")}] dangerJudged=$dangerJudged -> " +
                    "held reason=$reason detail=$detail"

            val ruleHit: String get() = "P02:proposal-held:$reason"
        }
    }

    // ── 调用点①：本地 0.3B 抽参（快路径入口，执行前） ──────────────

    /**
     * 校验本地提案：工具名匹配路由选定的工具（白名单 = AgentTools 定义）、
     * 必填、类型、空值/NUL、值来源（填已有值逐词/子序列来自原话；自由生成文本
     * 必须可由原话推出），危险动作单独判定。
     */
    fun validateLocal(
        tool: String,
        args: JSONObject,
        userText: String,
        def: AgentToolDefinition,
    ): Verdict {
        val checks = mutableListOf<Check>()
        val nameOk = def.name == tool && tool.isNotBlank()
        checks += Check("name", nameOk, if (nameOk) "" else "$tool≠${def.name}")
        if (!nameOk) {
            return Verdict.Held(REASON_TOOL_NOT_ALLOWED, tool, checks, dangerJudged = true)
        }
        var out = JSONObject()
        val structure = checkStructure(def, args, checks, local = true) { out = it }
        val dangerResult = classifyDanger(tool, args)
        if (structure != null) return structure.copy(danger = dangerResult.first, dangerJudged = dangerResult.second)
        if (!dangerResult.second) {
            checks += Check("danger", false, "incomplete")
            return Verdict.Held(
                REASON_DANGER_INCOMPLETE,
                "danger classification incomplete for $tool",
                checks,
                danger = dangerResult.first,
                dangerJudged = false,
            )
        }
        checks += Check("danger", true, dangerResult.first.joinToString(",").ifEmpty { "none" })

        // 值来源：按槽位类别分开校验。
        val slots = def.required + def.parameters.keys
        val seen = LinkedHashSet<String>()
        var freeTextHeld: String? = null
        var fillInvalid: String? = null
        for (slot in slots) {
            if (slot in NON_BLOCKING || !seen.add(slot)) continue
            if (!out.has(slot) || out.isNull(slot)) continue
            val value = out.opt(slot)
            if (value !is String || value.isBlank()) continue
            when (slotClass(slot)) {
                SlotClass.FILL_EXISTING -> {
                    val fromUtterance = when (slot) {
                        in VERBATIM_SLOTS -> LocalIntentPlanner.isVerbatimValue(value, userText)
                        "query" -> LocalIntentPlanner.isDerivedFrom(value, userText)
                        else -> true
                    }
                    checks += Check("source:$slot", fromUtterance, if (fromUtterance) "${slotClass(slot).code}" else "not-from-utterance")
                    if (!fromUtterance) fillInvalid = "$slot:not-from-utterance"
                }
                SlotClass.FREE_TEXT -> {
                    val derived = LocalIntentPlanner.isDerivedFrom(value, userText)
                    checks += Check("source:$slot", derived, if (derived) "${slotClass(slot).code}" else "not-derived")
                    if (!derived) freeTextHeld = "$slot:not-derived"
                }
            }
        }
        if (fillInvalid != null) {
            return Verdict.Held(
                REASON_FILL_INVALID, fillInvalid, checks,
                danger = dangerResult.first, dangerJudged = dangerResult.second,
            )
        }
        if (freeTextHeld != null) {
            return Verdict.Held(
                REASON_FREE_TEXT_HELD, freeTextHeld, checks,
                danger = dangerResult.first, dangerJudged = dangerResult.second,
            )
        }
        return Verdict.Approved(out, checks, danger = dangerResult.first, dangerJudged = dangerResult.second)
    }

    // ── 调用点②：云端 plan（executeTool 入口） ─────────────────────

    /**
     * 校验云端工具调用：工具名白名单 → 必填 → 类型/枚举/空值/NUL → 危险动作单独判定。
     * 通过时返回规范化后的参数（数字字符串归一成数字等），不通过返回 Held。
     */
    fun validateCloud(name: String, args: JSONObject, tools: List<AgentToolDefinition>): Verdict {
        val checks = mutableListOf<Check>()
        val whitelisted = name in CLOUD_TOOL_WHITELIST
        checks += Check("name", whitelisted, if (whitelisted) "" else name.take(40))
        if (!whitelisted) {
            return Verdict.Held(REASON_TOOL_NOT_ALLOWED, name.take(60), checks, dangerJudged = true)
        }
        val dangerResult = classifyDanger(name, args)
        if (!dangerResult.second) {
            checks += Check("danger", false, "incomplete")
            return Verdict.Held(
                REASON_DANGER_INCOMPLETE,
                "danger classification incomplete for $name",
                checks,
                danger = dangerResult.first,
                dangerJudged = false,
            )
        }
        checks += Check("danger", true, dangerResult.first.joinToString(",").ifEmpty { "none" })
        val def = tools.firstOrNull { it.name == name }
        if (def == null) {
            // 白名单内但本次 schema 没暴露（开关关闭 / 被前置分支拒绝）：交给原分发器
            // 给出它自己的错误信息，这里只做危险动作记录，不重复拒绝。
            checks += Check("schema", true, "not-exposed-this-run")
            return Verdict.Approved(args, checks, danger = dangerResult.first, dangerJudged = dangerResult.second)
        }
        var out = JSONObject()
        val structure = checkStructure(def, args, checks, local = false) { out = it }
        if (structure != null) return structure.copy(danger = dangerResult.first, dangerJudged = dangerResult.second)
        return Verdict.Approved(out, checks, danger = dangerResult.first, dangerJudged = dangerResult.second)
    }

    /**
     * 结构校验（两个调用点共用）：必填非空、类型（integer/number/boolean/string/
     * array/object，字符串能归一成数字/布尔时接受并归一）、enum、NUL/空值。
     * 通过返回 null 并把规范化后的参数写进 [onOut]；失败返回 Held。
     */
    private fun checkStructure(
        def: AgentToolDefinition,
        args: JSONObject,
        checks: MutableList<Check>,
        local: Boolean,
        onOut: (JSONObject) -> Unit,
    ): Verdict.Held? {
        val out = JSONObject()
        val missing = mutableListOf<String>()
        val nulOrEmpty = mutableListOf<String>()
        val typeErrors = mutableListOf<String>()

        // 全量遍历参数做类型/空值校验，同时构造规范化参数。
        val keys = args.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (args.isNull(key)) continue
            val value = args.opt(key)
            if (value is String && value.contains('\u0000')) {
                nulOrEmpty += key
                continue
            }
            val param = def.parameters[key]
            if (param == null) {
                out.put(key, value)
                continue
            }
            when (val normalized = normalizeTyped(key, value, param, local)) {
                is TypedResult.Ok -> out.put(key, normalized.value)
                is TypedResult.Bad -> typeErrors += "${key}:${normalized.why}"
            }
        }

        // 必填：缺失 / null / 空串（白名单除外）/ 本地侧空白串。
        for (field in def.required) {
            if (field in NON_BLOCKING) continue
            if (!args.has(field) || args.isNull(field)) {
                missing += field
                continue
            }
            val raw = args.opt(field)
            if (raw is String) {
                val emptyAllowed = EMPTY_STRING_ALLOWED[def.name]?.contains(field) == true
                val isMissing = if (local) {
                    raw.isBlank() && !emptyAllowed
                } else {
                    raw.isEmpty() && !emptyAllowed
                }
                if (isMissing) missing += field
            }
        }

        checks += Check("required", missing.isEmpty(), missing.joinToString(","))
        checks += Check("type", typeErrors.isEmpty(), typeErrors.joinToString(",").take(120))
        checks += Check("empty-or-nul", nulOrEmpty.isEmpty(), nulOrEmpty.joinToString(","))

        if (missing.isNotEmpty()) {
            val freeTextMissing = missing.firstOrNull { slotClass(it) == SlotClass.FREE_TEXT }
            val reason = if (freeTextMissing != null) REASON_FREE_TEXT_HELD else REASON_MISSING_REQUIRED
            val detail = if (freeTextMissing != null) "$freeTextMissing:missing" else missing.joinToString(",")
            return Verdict.Held(reason, detail, checks.toList())
        }
        if (typeErrors.isNotEmpty()) {
            return Verdict.Held(REASON_TYPE_MISMATCH, typeErrors.joinToString(",").take(160), checks.toList())
        }
        if (nulOrEmpty.isNotEmpty()) {
            return Verdict.Held(REASON_EMPTY_OR_NUL, nulOrEmpty.joinToString(","), checks.toList())
        }
        onOut(out)
        return null
    }

    private sealed class TypedResult {
        data class Ok(val value: Any) : TypedResult()
        data class Bad(val why: String) : TypedResult()
    }

    private fun normalizeTyped(key: String, value: Any, param: AgentToolParam, local: Boolean): TypedResult {
        val type = param.type.lowercase()
        val ok: Any = when (type) {
            "string" -> {
                if (value !is String) return TypedResult.Bad("expected-string")
                val enums = param.enumValues
                if (!enums.isNullOrEmpty() && value.isNotEmpty()) {
                    val exact = enums.firstOrNull { it == value }
                    if (exact != null) exact
                    else enums.firstOrNull { it.equals(value.trim(), ignoreCase = true) }
                        ?: return TypedResult.Bad("not-in-enum")
                } else value
            }
            "integer" -> when {
                value is Byte || value is Short || value is Int || value is Long -> (value as Number).toLong()
                value is java.math.BigInteger -> try {
                    value.longValueExact()
                } catch (e: ArithmeticException) {
                    return TypedResult.Bad("not-integer")
                }
                value is Number -> {
                    val d = value.toDouble()
                    // 拒绝非整数、NaN/Infinity 及超出 Long 范围的浮点（避免 toLong() 静默饱和）。
                    if (!d.isFinite() || d != Math.rint(d) ||
                        d < -9223372036854775808.0 || d >= 9223372036854775808.0
                    ) {
                        return TypedResult.Bad("not-integer")
                    }
                    d.toLong()
                }
                value is String && value.trim().matches(Regex("""-?\d+""")) -> value.trim().toLongOrNull()
                    ?: return TypedResult.Bad("not-integer")
                else -> return TypedResult.Bad("expected-integer")
            }
            "number" -> when {
                value is Number -> value
                value is String && value.trim().toDoubleOrNull() != null -> value.trim().toDouble()
                else -> return TypedResult.Bad("expected-number")
            }
            "boolean" -> when {
                value is Boolean -> value
                value is String && value.trim().equals("true", ignoreCase = true) -> true
                value is String && value.trim().equals("false", ignoreCase = true) -> false
                else -> return TypedResult.Bad("expected-boolean")
            }
            "array" -> when {
                value is JSONArray -> value
                value is String && value.trim().startsWith("[") -> value
                else -> return TypedResult.Bad("expected-array")
            }
            "object" -> when {
                value is JSONObject -> value
                value is String && value.trim().startsWith("{") -> value
                else -> return TypedResult.Bad("expected-object")
            }
            else -> value
        }
        // 本地抽参出来的都是字符串；非 string 类型已经归一过。
        return TypedResult.Ok(ok)
    }

    // ── 危险动作单独判定 ────────────────────────────────────────────

    /** shell 里的破坏性命令（与 LocalAssistantRouter.DESTRUCTIVE 同一口径，另加写入类）。 */
    private val DANGEROUS_SHELL = Regex(
        """(^|[\s;&|(])(rm|mv|cp|dd|mkfs|mkswap|chmod|chown|kill|killall|pkill|""" +
            """shutdown|reboot|halt|poweroff|insmod|rmmod|truncate|shred|wipe|""" +
            """sudo|su|doas|passwd|iptables|ufw|systemctl|service|apt|apk|yum|dnf|pip|npm)\b""",
        RegexOption.IGNORE_CASE,
    )

    /** 不在注册表里的危险能力名（发消息 / 支付）：出现即判定不完整 → held。 */
    private val DANGEROUS_UNREGISTERED_CAPS = setOf(
        "send_message", "sms", "email", "send_email", "wechat", "message", "payment", "pay",
    )

    /**
     * 危险动作分类（与普通结构校验分开记录）。
     *
     * @return Pair(命中的危险标签, 判定是否完整)。不完整（危险动作但参数不足以
     *   判断危险程度）→ 调用方 held。
     */
    fun classifyDanger(name: String, args: JSONObject): Pair<List<String>, Boolean> {
        val tags = mutableListOf<String>()
        when (name) {
            "local_capability" -> {
                val cap = args.optString("capability").trim()
                val action = args.optString("action").trim()
                if (cap.isBlank() || action.isBlank()) return emptyList<String>() to false
                val capability = com.openminis.app.assistant.routing.LocalCapabilityRegistry.get(cap)
                    ?: return listOf("unknown-capability") to false
                val act = capability.action(action) ?: return listOf("unknown-action") to false
                if (cap == "settings" && action == "set") tags += "change-system-settings"
                if (action == "delete" || action == "cancel") tags += "delete"
                if (cap == "contacts" && action == "dial") tags += "call"
                // 危险类别里该能力是否可辨识：action/risk 都在注册表里 → 完整。
                if (act.name.isBlank()) return tags to false
                return tags.distinct() to true
            }
            "shell_execute" -> {
                val cmd = args.optString("command").trim()
                if (cmd.isEmpty()) return emptyList<String>() to false
                if (DANGEROUS_SHELL.containsMatchIn(cmd)) tags += "destructive-command"
                tags += "run-command"
                return tags.distinct() to true
            }
            "file_write", "file_edit" -> tags += "overwrite-file"
            "hub_call", "subagent_task", "delegate_task" -> tags += "remote-execute"
            else -> Unit
        }
        // 工具名直接就是发消息/支付类（未登记的工具名已经在白名单拦掉，这里兜底）。
        val lower = name.lowercase()
        if (DANGEROUS_UNREGISTERED_CAPS.any { lower.contains(it) }) {
            return (tags + "send-message-or-payment").distinct() to false
        }
        return tags.distinct() to true
    }

    // ── hold_repeats：失败调用原样重提拦一次 ────────────────────────

    /**
     * 失败调用重提拦截器（Drexcules `hold_repeats`）：同一调用（工具名+键排序参数
     * 完全一致）上次执行失败 → 下一次原样重提只拦一次，返回缓存的失败原因；
     * 再提一次放行。调用成功或参数变化即清空缓存。
     */
    class RepeatGuard {
        private var lastFailedKey: String? = null
        private var lastFailure: String? = null
        private var heldOnce = false

        /** 命中返回缓存的失败原因（并标记已拦一次）；否则 null 放行。 */
        fun check(key: String): String? {
            if (key == lastFailedKey && lastFailure != null && !heldOnce) {
                heldOnce = true
                return lastFailure
            }
            return null
        }

        fun recordFailure(key: String, reason: String) {
            lastFailedKey = key
            lastFailure = reason.take(300)
            heldOnce = false
        }

        fun recordSuccess(key: String) {
            if (key == lastFailedKey) {
                lastFailedKey = null
                lastFailure = null
                heldOnce = false
            }
        }

        fun clear() {
            lastFailedKey = null
            lastFailure = null
            heldOnce = false
        }
    }

    /** 调用指纹：工具名 + 键排序后的参数，用来判断「原样重提」。 */
    fun callKey(name: String, args: JSONObject): String {
        val keys = args.keys().asSequence().toList().sorted()
        val sb = StringBuilder(name).append('|')
        for (k in keys) sb.append(k).append('=').append(args.opt(k)?.toString() ?: "null").append(';')
        return sb.toString()
    }
}
