package com.openminis.app.llm.mnn

import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.logging.AppLogger
import org.json.JSONObject

/**
 * 端侧参数抽取器。
 *
 * ## 分工：规则选工具，端侧抽参数
 *
 * 历史探针实测（`LocalIntentProbe`）：
 * - 规则圈候选基本全对，无关说法正确地「不命中 → 转云端」，0 误触发。
 * - 端侧自己选工具：**1/8**。它会照抄 few-shot 的工具名，或把用户话里的词
 *   当工具名编出来（`echo` / `python\_run` / `file_modifier` / `web_opening`）。
 * - 但端侧**抽值很准**：`"path":"/var/minis/memory/GLOBAL.md"` 抽对了，
 *   `"tool_title":"执行Echohello"` 也把命令抓出来了，只是放错了字段。
 *
 * 结论：**0.3B 不会「从列表里选」，但会「从一句话里找值」。**
 * 所以工具名由可配置规则决定，端侧只负责给自由文本槽位补值 —— 任务简单一个量级，
 * 0.3B 完全够用。
 *
 * ## prompt 为什么这么短
 * pilot 的实测（麒麟 990，0.6B）：**系统提示词每多 100 字就多 0.6 秒首字延迟**，
 * 700 字 → 首字 3.5 秒，260 字 → 1.4 秒。端侧小模型的瓶颈是 prompt 长度，
 * 不是模型大小。所以这里只给：
 *   - 一句指令
 *   - 要抽的参数名（一行一个）
 *   - 一个用当前参数名写的示例
 *   - 用户原话
 * 全长 ~120 字。
 */
class LocalIntentPlanner {

    /** 抽取结果。 */
    data class Extraction(
        val tool: String,
        val args: JSONObject,
        /** 模型原始输出（调试用）。 */
        var raw: String = "",
    )

    /**
     * [m-20270101-002] 低置信原因：端侧抽参没抽出可用参数时，丢的是哪一类。
     * 诊断日志（[AssistantDiagnostics]）和 trace 里用 [code] 区分三类。
     */
    enum class LowConfidenceReason(val code: String) {
        /** 模型输出不是一个完整 JSON 对象（无 `{…}` / 括号不闭合 / 解析失败 / 一个要抽的槽位都没有）。 */
        NOT_JSON("not-json"),

        /** JSON 解析出来了，但必填参数（含当前意图下必不可少的可选参数）不全。 */
        MISSING_REQUIRED("missing-required"),

        /** 解析出的值全被逐词/子序列校验丢掉 —— 没有一个值来自用户原话。 */
        VALUE_NOT_IN_UTTERANCE("value-not-in-utterance"),

        /** 模型一次输出都没给出来（generate 返回 null）。没有初稿可交。 */
        GENERATION_FAILED("generation-failed"),
    }

    /**
     * [m-20270101-002] 低置信初稿：交给云端校验的材料，明确不可直接执行。
     *
     * [draftArgs] 是已抽出的部分参数（可能为空）；缺的槽位不在里面。
     * 云端只能把它当「本地小模型猜的意图」，必须按用户原话重新推导全部
     * 参数 —— 初稿里的值一律不可信，凡是不在原话里的都视为占位符。
     */
    data class LowConfidenceDraft(
        val tool: String,
        val draftArgs: JSONObject,
        val reason: LowConfidenceReason,
        /** 缺的必填槽位（仅 [LowConfidenceReason.MISSING_REQUIRED] 时非空）。 */
        val missing: List<String> = emptyList(),
        /** 模型原始输出（截断后进提示用，调试用）。 */
        val raw: String = "",
    )

    /** [parseArgs] 的结果：解析成功，或失败时是哪一类低置信。 */
    sealed class ParseOutcome {
        data class Ok(val args: JSONObject) : ParseOutcome()
        data class Failed(val reason: LowConfidenceReason) : ParseOutcome()
    }

    /** 最近一次抽取的模型原始输出（调试/验收用）。 */
    var lastRaw: String = ""
        private set

    /**
     * [m-20270101-002] 最近一次抽取失败时的低置信记录；成功时为 null。
     * 调用方在 [extractArgs] 返回 null 后读它 —— 失败原因 + 部分初稿
     * 不再丢掉，而是交给云端校验（见 [AssistantFastPath.lowConfidenceHint]）。
     */
    var lastLowConfidence: LowConfidenceDraft? = null
        private set

    /**
     * [m-20270102-003] P0-2：最近一次 [extractArgs] 的「尽力而为」提案参数 ——
     * 模型解析出的部分参数 + [fillByRule] 从原话推导的填已有值（含失败时只剩
     * 规则推导的情况）。调用方把它交给 [ProposalValidator.validateLocal] 做
     * 结构化提案校验：通过则本地执行（不再因旧三类低置信整体回退云端），
     * 不通过才回退。不含 tool_title。
     */
    var lastProposalArgs: JSONObject = JSONObject()
        private set

    /**
     * few-shot 示例。
     *
     * ★ 不能用「示例值」这类占位符：0.3B 会把占位符原样抄进输出
     * （实测 9 条用例里 7 条输出 `"path":"示例值"`）。示例必须是**另一句
     * 用户话 + 从这句话里抽出的真实值**，模型才会学着「从原话里找值」。
     *
     * 每个工具用 2 条：一条示范最简形式，一条示范带修饰词的形式。
     */
    private data class Demo(val user: String, val output: String)

    private val demos: Map<String, List<Demo>> = mapOf(
        "shell_execute" to listOf(
            Demo("执行 ls /tmp", """{"command":"ls /tmp"}"""),
            Demo("运行命令 df -h", """{"command":"df -h"}"""),
            Demo("运行命令 cat /etc/hosts", """{"command":"cat /etc/hosts"}"""),
        ),
        "file_read" to listOf(
            Demo("读一下 /tmp/notes.md", """{"path":"/tmp/notes.md"}"""),
            Demo("读取文件 /var/minis/memory/GLOBAL.md", """{"path":"/var/minis/memory/GLOBAL.md"}"""),
        ),
        "file_write" to listOf(
            Demo("把 hello 写入 /tmp/a.txt", """{"path":"/tmp/a.txt","content":"hello"}"""),
            Demo("写文件 /tmp/x.txt 内容为 你好", """{"path":"/tmp/x.txt","content":"你好"}"""),
        ),
        "file_edit" to listOf(
            Demo(
                "修改 /tmp/conf.ini 里的 port=80 为 port=8080",
                """{"path":"/tmp/conf.ini","old_string":"port=80","new_string":"port=8080"}""",
            ),
            Demo(
                "把 /etc/hosts 里的 127.0.0.1 改成 0.0.0.0",
                """{"path":"/etc/hosts","old_string":"127.0.0.1","new_string":"0.0.0.0"}""",
            ),
        ),
        "browser_use" to listOf(
            Demo(
                "打开网页 https://www.qq.com/news",
                """{"action":"navigate","url":"https://www.qq.com/news"}""",
            ),
            Demo(
                "在浏览器打开 www.baidu.com",
                """{"action":"navigate","url":"www.baidu.com"}""",
            ),
        ),
        "memory_write" to listOf(
            Demo("记住我喜欢喝咖啡", """{"content":"我喜欢喝咖啡"}"""),
            Demo("记一下 我的项目在 /home/me/app", """{"content":"我的项目在 /home/me/app"}"""),
        ),
        "amap_search" to listOf(
            Demo("附近有超市吗", """{"query":"超市"}"""),
            Demo("找一家附近的咖啡店", """{"query":"咖啡店"}"""),
        ),
    )

    /**
     * 「逐字复制型」的槽位：值必须来自用户原话，不能是模型自己造的。
     *
     * 实测 0.3B 在这几类上会吐垃圾（`command:"l"`、`path:"/tmp(datajson)}"`、
     * 占位符 `"示例值"`、照抄示例里的值）。所以对这几类做**逐词校验**：
     * 值的每个词都必须在用户原话里出现过，否则这个值作废 → 走规则兜底
     * 或转云端。
     *
     * 不在名单里的槽位（action / content / keywords / scope …）是「要理解语义」
     * 的，模型写不出来就转云端，不做词面校验。
     */
    private val verbatimSlots = setOf("path", "url", "command", "old_string", "new_string")

    /**
     * 「子序列」型槽位：值必须是用户原话的一部分，措辞可以变、字不能凭空多。
     *
     * 用**子序列**而不是子串：「附近的超市」不是「附近有超市吗」的子串，
     * 但去掉空白标点后是它的子序列 —— 模型把「超市」从「附近有超市吗」里
     * 摘出来是合法���，凭空造一个「家乐福」就不是。
     */
    private val subsequenceSlots = setOf("query")

    /**
     * 每条规则真正要抽的槽位。
     *
     * 默认取 `required`（去掉 tool_title），但有些参数在 schema 里是可选的、
     * 对这个意图却必不可少 —— 比如 browser_use 的 `url`：只抽到 action=navigate
     * 而没 URL，执行必然失败。这类工具在这里补上。
     */
    private val extraSlots: Map<String, List<String>> = mapOf(
        "browser_use" to listOf("url"),
    )

    private fun slotsOf(def: AgentToolDefinition): List<String> {
        val required = def.required.filter { it != "tool_title" }
        val extra = extraSlots[def.name].orEmpty()
            .filter { it in def.parameters && it !in required }
        return required + extra
    }

    /**
     * Resolve an existing agent tool through the same user-editable route
     * store the chat fast path uses. The old hard-coded `ruleHints` list is
     * deliberately gone: editing a keyword in Settings must be the only way
     * to change this decision.
     *
     * @return the selected tool, or null when no enabled route maps to one of
     *   the supplied tools (the caller falls back to the cloud).
     */
    fun resolveTool(
        context: android.content.Context,
        userText: String,
        tools: List<AgentToolDefinition>,
    ): AgentToolDefinition? {
        val routes = com.openminis.app.assistant.routing.AssistantRouteStore.get(context).snapshot()
        val best = com.openminis.app.assistant.routing.AssistantRouteMatcher
            .rank(userText, routes)
            .firstOrNull { it.score >= com.openminis.app.assistant.routing.AssistantRouteMatcher.MIN_SCORE }
            ?: return null
        return tools.firstOrNull { it.name == best.route.capability }
    }

    /**
     * 抽取参数。返回 null = 端侧没抽出可用的参数 → 调用方转云端。
     *
     * 必须在后台线程调用（内部会阻塞跑推理）。
     */
    fun extractArgs(
        userText: String,
        def: AgentToolDefinition,
        model: LocalMnnModel,
    ): Extraction? {
        lastRaw = ""
        lastLowConfidence = null
        lastProposalArgs = JSONObject()
        // tool_title 由规则从用户话截，不让模型生成 —— 它只是给用户看的摘要，
        // 而模型最容易在这里抄示例把参数抽歪。
        val slots = slotsOf(def)
        if (slots.isEmpty()) {
            // 这个工具没有必填的业务参数（只有摘要）→ 规则已经够用，不必问端侧。
            val args = JSONObject()
            args.put("tool_title", AssistantFastPath.titleFor(def.name, args, userText))
            return Extraction(def.name, args)
        }

        val prompt = buildPrompt(userText, slots, def)
        var raw = model.generate(prompt) ?: run {
            // 模型一次输出都没给出来 —— 没有初稿可交，只留原因。
            // [m-20270102-003] 规则推导的提案仍可能齐全（填已有值类），留给调用方校验。
            lastProposalArgs = fillByRule(userText, slots) ?: JSONObject()
            lastLowConfidence = LowConfidenceDraft(
                def.name, JSONObject(), LowConfidenceReason.GENERATION_FAILED, raw = "",
            )
            return null
        }
        lastRaw = raw
        // 0.3B 偶尔会把 JSON 吐坏（实测 `{"path": "/tmp(data.json)}`）。
        // 同一 prompt 重试一次通常就好了 —— 只在解析失败时多花一次延迟。
        var parsed = parseArgs(raw, slots, userText)
        if (parsed is ParseOutcome.Failed) {
            val retryRaw = model.generate(prompt)
            if (retryRaw == null) {
                // 重试时模型没输出 —— 但第一轮的解析失败原因更精确，留着它；
                // raw 仍是第一轮的输出，提示里写的是第一轮的失败原因，不矛盾。
                // （写 GENERATION_FAILED 会丢掉第一轮原因，还会让提示一边说
                // 「模型没有输出」一边贴出第一轮输出，自相矛盾。）
                lastProposalArgs = fillByRule(userText, slots) ?: JSONObject()
                lastLowConfidence = LowConfidenceDraft(
                    def.name, JSONObject(), parsed.reason, raw = raw,
                )
                return null
            }
            raw = retryRaw
            lastRaw = raw
            parsed = parseArgs(raw, slots, userText)
        }
        val parsedArgs: JSONObject = when (parsed) {
            is ParseOutcome.Ok -> parsed.args
            is ParseOutcome.Failed -> {
                val reason = parsed.reason
                // 模型没救回来 —— 路径/网址/编辑串这类「原文里就有」的槽位用规则兜底。
                fillByRule(userText, slots) ?: run {
                    lastProposalArgs = JSONObject()
                    lastLowConfidence = LowConfidenceDraft(
                        def.name, JSONObject(), reason, raw = raw,
                    )
                    return null
                }
            }
        }

        val args = JSONObject()
        val parsedKeys = parsedArgs.keys()
        while (parsedKeys.hasNext()) {
            val k = parsedKeys.next()
            args.put(k, parsedArgs.optString(k))
        }
        // 模型漏掉的路径/网址/编辑串同样用规则补上（模型给了但被防抄检查丢掉的值也算漏）。
        fillByRule(userText, slots, args)
        // [m-20270102-003] P0-2：尽力而为的提案（模型值 + 规则推导值），供提案校验。
        lastProposalArgs = JSONObject(args.toString())
        // 摘要最后算：它要用到上面填好的 path/url/command，
        // 所以是「动作 + 关键参数」而不是用户原话的前 N 个字。
        args.put("tool_title", AssistantFastPath.titleFor(def.name, args, userText))

        // 必填参数（含当前意图下必不可少的可选参数）必须齐全 ——
        // 缺了就转云端，不要拿半截参数去执行。
        val essential = def.required + extraSlots[def.name].orEmpty()
        val missing = essential.filter { key ->
            !args.has(key) || args.optString(key).isBlank()
        }
        if (missing.isNotEmpty()) {
            AppLogger.info(TAG, "端侧抽参丢弃：缺 $missing（raw=「${raw.take(80)}」）")
            // [m-20270101-002] 缺的是必填参数，但已抽出的部分参数是初稿 ——
            // 不丢弃，交给云端校验。tool_title 只是展示摘要，不是工具参数，不进初稿。
            val draftArgs = JSONObject(args.toString()).also { it.remove("tool_title") }
            // [m-20270102-003] P0-2：同样留作提案校验的输入（自由生成文本槽位缺失
            // → 校验 held → 回退云端并带初稿）。
            lastProposalArgs = JSONObject(draftArgs.toString())
            lastLowConfidence = LowConfidenceDraft(
                def.name, draftArgs, LowConfidenceReason.MISSING_REQUIRED,
                missing = missing, raw = raw,
            )
            return null
        }
        AppLogger.info(TAG, "端侧抽参：${def.name} ${args} ← 「${userText.take(30)}」")
        return Extraction(def.name, args, raw)
    }

    /**
     * prompt 构造。极简是硬要求，见类注释的性能说明。
     */
    fun buildPrompt(userText: String, slots: List<String>, def: AgentToolDefinition): String {
        val sb = StringBuilder()
        sb.append("从用户的话里提取参数值，只输出一个 JSON 对象，不要解释。\n")
        sb.append("值必须原样抄自用户的话，不要编造。\n")
        sb.append("参数：").append(slots.joinToString(",")).append("\n")
        sb.append("示例：\n")
        val list = demos[def.name].orEmpty()
        if (list.isEmpty()) {
            // 没有该工具的示例时不要硬造占位符 —— 宁可少一个 shot。
            sb.append("用户：").append(userText.take(60)).append("\n")
            sb.append("输出：")
            return sb.toString()
        }
        for (d in list) {
            sb.append("用户：").append(d.user).append("\n")
            sb.append("输出：").append(d.output).append("\n")
        }
        sb.append("用户：").append(userText.take(60)).append("\n")
        sb.append("输出：")
        return sb.toString()
    }

    /**
     * 解析模型输出。容错：模型可能把 JSON 包在 ```json 里，或前后有废话。
     *
     * [userText] 非空时会丢弃「用户话里没有、但示例里有」的值 ——
     * 这是照抄示例的确定性证据。
     *
     * 失败时返回是哪一类低置信（[LowConfidenceReason]），而不是笼统的 null：
     * 没有完整 JSON → [NOT_JSON]；解析出的值全被逐词/子序列校验丢掉 →
     * [VALUE_NOT_IN_UTTERANCE]；解析出来但一个要抽的槽位都没有，也算
     * [NOT_JSON]（输出不是本工具可用的 JSON）。
     */
    fun parseArgs(raw: String, slots: List<String>, userText: String = ""): ParseOutcome {
        val text = raw.trim()
        val start = text.indexOf('{')
        if (start < 0) return ParseOutcome.Failed(LowConfidenceReason.NOT_JSON)
        val end = text.lastIndexOf('}')
        if (end <= start) return ParseOutcome.Failed(LowConfidenceReason.NOT_JSON)
        val obj = try {
            JSONObject(text.substring(start, end + 1))
        } catch (_: Exception) {
            return ParseOutcome.Failed(LowConfidenceReason.NOT_JSON)
        }
        // 只接受我们问过的参数名 —— 模型自己加的键一律丢掉。
        // （不能用 `for ((k, v) in obj)`：JSONObject 实现了 Map，
        //   Kotlin 的解构在它上面会报 component1/component2 歧义。）
        val out = JSONObject()
        var droppedByUtterance = 0
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (!slots.contains(k)) continue
            val v = obj.optString(k)
            if (userText.isNotBlank()) {
                if (k in verbatimSlots && !isVerbatim(v, userText)) {
                    droppedByUtterance++
                    AppLogger.info(TAG, "丢弃不在用户原话里的参数 $k=$v")
                    continue
                }
                if (k in subsequenceSlots && !isDerivedFrom(v, userText)) {
                    droppedByUtterance++
                    AppLogger.info(TAG, "丢弃不是用户原话子序列的参数 $k=$v")
                    continue
                }
            }
            out.put(k, v)
        }
        if (out.length() == 0) {
            val reason = if (droppedByUtterance > 0) {
                LowConfidenceReason.VALUE_NOT_IN_UTTERANCE
            } else {
                LowConfidenceReason.NOT_JSON
            }
            return ParseOutcome.Failed(reason)
        }
        return ParseOutcome.Ok(out)
    }

    /**
     * 逐词校验：值的每个词都得在用户原话里出现过。
     *
     * 用「词」而不是「子串」：`l` 是 `ls -la` 的子串，但显然不是用户要的命令。
     */
    private fun isVerbatim(value: String, userText: String): Boolean =
        isVerbatimValue(value, userText)

    private fun tokenize(text: String): List<String> =
        text.split(TOKEN_SPLIT).map { it.trim() }.filter { it.isNotBlank() }

    /**
     * 规则兜底：路径 / 网址 / 编辑串这类值原文里就有，模型只是偶尔把它吐坏。
     *
     * 只补「复制粘贴」型的槽位（path / url / command / old_string / new_string）——
     * content 那种要理解语义的值仍然只信模型，缺了就回退（提案校验会 held）。
     *
     * [m-20270102-003] P0-2：从 private 改为 internal，并把 old_string / new_string
     * 纳入规则推导 —— 「把 /tmp/a.txt 里的 a 改成 b」这类句子旧串/新串都在原话里，
     * 模型输出坏了（not-json / 值不在原话 / 漏槽）也能由规则推导出合规提案，
     * 不再因为旧三类低置信整体回退云端。
     */
    internal fun fillByRule(
        userText: String,
        slots: List<String>,
        into: JSONObject? = null,
    ): JSONObject? {
        val out = into ?: JSONObject()
        if (slots.contains("path") && out.optString("path").isBlank()) {
            PATH_REGEX.find(userText)?.let { out.put("path", it.value) }
        }
        if (slots.contains("url") && out.optString("url").isBlank()) {
            URL_REGEX.find(userText)?.let { out.put("url", it.value) }
        }
        if (slots.contains("command")) {
            // 命令是「触发词后面的原文」，规则比模型可靠：
            // 模型实测会把 "ls -la" 截成 "ls"。规则结果不合法（带中文、
            // 抽不出命令）时才用模型的值。
            ruleCommand(userText)?.let { out.put("command", it) }
        }
        if (slots.contains("old_string") || slots.contains("new_string")) {
            ruleEditStrings(userText)?.let { (old, newValue) ->
                if (slots.contains("old_string") && out.optString("old_string").isBlank()) {
                    out.put("old_string", old)
                }
                if (slots.contains("new_string") && out.optString("new_string").isBlank()) {
                    out.put("new_string", newValue)
                }
            }
        }
        return if (out.length() == 0) null else out
    }

    /**
     * [m-20270102-003] file_edit 的规则兜底：从「把 X 里的 A 改成 B」「X 里的 A 改为 B」
     * 「把 A 换成 B」这类说法里抽出 (old_string, new_string)。两个值都必须逐词来自
     * 原话（规则只搬运原文，不编造），且不能相同；抽不出返回 null，交给模型/云端。
     */
    private fun ruleEditStrings(userText: String): Pair<String, String>? {
        for (regex in EDIT_STRING_PATTERNS) {
            val m = regex.find(userText) ?: continue
            val old = m.groupValues[1].trim().trim('「', '」', '“', '”', '"', '\'')
            val newValue = m.groupValues[2].trim().trim('「', '」', '“', '”', '"', '\'')
            if (old.isBlank() || newValue.isBlank() || old == newValue) continue
            if (!isVerbatimValue(old, userText) || !isVerbatimValue(newValue, userText)) continue
            return old to newValue
        }
        return null
    }

    /**
     * 命令的规则兜底：剥掉「运行命令」「执行一下」「在终端里跑个」这类前缀，
     * 再去掉「脚本 / 命令 / 指令」这类填充词，剩下的必须是一串纯 ASCII。
     *
     * 只 whitelist 地删填充词、其余中文一律保留并判为不合格 ——
     * 「rm -rf / 千万别」这种如果把中文统统删掉，就会变成一条真会执行的
     * 危险命令，宁可转云端。
     */
    private fun ruleCommand(userText: String): String? {
        val stripped = userText.trim().replace(COMMAND_PREFIX_REGEX, "").trim()
        if (stripped.isEmpty()) return null
        val tokens = stripped.split(TOKEN_SPLIT)
            .map { it.trim() }
            .filter { it.isNotBlank() && it !in COMMAND_FILLER_WORDS }
        if (tokens.isEmpty()) return null
        val command = tokens.joinToString(" ")
        if (command.any { it.code > 127 }) return null
        return command
    }

    /** 给用户看的工具调用摘要：从用户话里截，不经模型。 */
    fun titleOf(userText: String): String {
        val t = userText.trim().replace(Regex("\\s+"), " ")
        return if (t.length <= 12) t else t.substring(0, 12) + "…"
    }

    companion object {
        private const val TAG = "LocalIntentPlanner"

        /** 标点：子序列比对时忽略。 */
        private const val PUNCTUATION = "，。；、！？：,.!?;:'\"()（）【】[]{}"

        /**
         * [content] 的字符（去掉空白标点后）是否是 [userText] 的**子序列**。
         *
         * 用子序列而不是子串：「附近的超市」不是「附近有超市吗」的子串，
         * 但去掉空白标点后是它的子序列 —— 模型把「超市」从「附近有超市吗」里
         * 摘出来是合法的，凭空造一个「家乐福」就不是。
         *
         * 放在 companion 里是因为安全闸（[LocalAssistantRouter]）也要用同一份判定 ——
         * 两处各写一遍，迟早会漂移。
         */
        fun isDerivedFrom(content: String, userText: String): Boolean {
            val c = content.filter { !it.isWhitespace() && it !in PUNCTUATION }
            if (c.isEmpty()) return false
            val u = userText.filter { !it.isWhitespace() && it !in PUNCTUATION }
            var i = 0
            for (ch in u) {
                if (ch == c[i]) {
                    i++
                    if (i == c.length) return true
                }
            }
            return false
        }

        /**
         * [m-20270102-003] 逐词校验（与 [parseArgs] 的 verbatimSlots 同一判定）：
         * 值的每个词都在用户原话里出现过。P0-2 的 [ProposalValidator] 复用这一份，
         * 不另写一套。
         */
        fun isVerbatimValue(value: String, userText: String): Boolean {
            val words = value.trim().split(WHITESPACE).filter { it.isNotBlank() }
            if (words.isEmpty()) return false
            val spoken = userText.split(TOKEN_SPLIT).map { it.trim() }.filter { it.isNotBlank() }
            return words.all { w -> spoken.any { it.equals(w, ignoreCase = true) } }
        }

        /** 路径：`/tmp/data.json`、`/var/minis/memory/GLOBAL.md`。 */
        private val PATH_REGEX = Regex("""/(?:[A-Za-z0-9_.\-~]+/)*[A-Za-z0-9_.\-~]+""")

        /**
         * [m-20270102-003] file_edit 的旧串/新串规则模式（按优先级）：
         * 「把 … 里的 A 改成/改为/换成 B」「A 改成/替换为 B」。
         */
        private val EDIT_STRING_PATTERNS = listOf(
            Regex("""(?:把|将)?[^，。；;]{0,40}?里的\s*([^\s，,。；;]+)\s*(?:改成|改为|换成|替换成|替换为|更改为|为)\s*([^\s，,。；;]+)"""),
            Regex("""(?:把|将)\s*([^\s，,。；;]+)\s*(?:改成|改为|换成|替换成|替换为|更改为)\s*([^\s，,。；;]+)"""),
            Regex("""([^\s，,。；;]+)\s*(?:改成|改为|替换成|替换为|更改为)\s*([^\s，,。；;]+)"""),
        )

        /** 网址：`https://example.com/x`、`www.baidu.com`。 */
        private val URL_REGEX = Regex("""https?://\S+|\bwww\.[A-Za-z0-9.\-]+\S*""")

        /** 值的分词：空白 + 中文标点。 */
        private val WHITESPACE = Regex("""\s+""")
        private val TOKEN_SPLIT = Regex("""[\s,，。；;、！？!?:：]+""")

        /** 命令前缀：跑命令的各种中文说法。 */
        private val COMMAND_PREFIX_REGEX = Regex(
            """^(?:请|帮我|麻烦|你)?\s*(?:在[\u4e00-\u9fa5]{0,8}?(?:里|中))?\s*""" +
                """(?:运行命令|执行命令|运行|执行|跑一下|跑个|跑)\s*(?:一下|下|一条|个)?\s*""" +
                """(?:命令|指令)?\s*[:：,，]?\s*""" +
                """|(?:shell|sh|bash|cmd|command)\s+"""
        )

        /** 命令里可以安全剥掉的填充词（其余中文一律判为不合格）。 */
        private val COMMAND_FILLER_WORDS = setOf("脚本", "命令", "指令")
    }
}
