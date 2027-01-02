package com.openminis.app.assistant.floor

import java.util.Locale

/**
 * [m-20270102-004] P1-3：插话分类 floor（steer / fold / reply / stop）。
 *
 * ## 来源
 * 借鉴 Drexcules `abilities/floor.py` 的全双工 floor 四分类：执行中用户插话先做
 * 本地分类 ——
 * - [Kind.STEER] 打断换向：取消当前回合，以新指令重新开始；
 * - [Kind.FOLD] 并入下一步（默认 fallback）：入队，等当前动作/回合边界处理；
 * - [Kind.REPLY] 进度类提问：用本地状态直接回答（不花云端）；
 * - [Kind.STOP] 全停：走已有取消路径停止当前回合（并清空排队）。
 *
 * ## 设计约束
 * - **纯本地、确定性**：关键词/正则分类，不调用任何模型 —— 分类本身不能拖慢
 *   或增加云端调用。
 * - **不静默丢**：任何插话都必须被分类（返回非空 [Decision.reason]）；默认
 *   FOLD 带原因放行，由调用方入队（见 ChatViewModel.sendMessage 的
 *   `interrupt[...]` trace）。
 * - ORDER：STOP → REPLY → STEER → FOLD。STOP 只认整句明确的停止口令（「取消闹钟」
 *   这类带宾语的命令不算 STOP，避免误停）；REPLY 只认整句进度提问。
 *
 * 分类与回复文本都是纯函数，单测在 InterruptionClassifierTest。
 */
object InterruptionClassifier {

    /** 插话类别。 */
    enum class Kind(val wire: String) {
        /** 全停：停止当前回合/任务。 */
        STOP("stop"),

        /** 打断换向：取消当前回合，按新指令重新开始。 */
        STEER("steer"),

        /** 进度类提问：用本地状态直接回答，不花云端。 */
        REPLY("reply"),

        /** 默认：并入下一步（入队，等当前动作/回合边界处理）。 */
        FOLD("fold"),
    }

    /** 分类结果。reason 非空，写进 trace 说明为什么这样分。 */
    data class Decision(
        val kind: Kind,
        val reason: String,
        val matched: String? = null,
    )

    /** 本地进度状态（全部来自本机已有状态：当前步、当前应用/工具、已做动作）。 */
    data class ProgressState(
        val running: Boolean = true,
        val elapsedSeconds: Long? = null,
        val currentToolTitle: String? = null,
        val currentToolName: String? = null,
        val toolRunning: Boolean = false,
        val lastToolTitle: String? = null,
        val lastToolName: String? = null,
        val lastToolOutcome: String? = null,
        val thinking: Boolean = false,
        val queued: Int = 0,
    )

    fun classify(text: String): Decision {
        val normalized = normalize(text)
        if (normalized.isEmpty()) return Decision(Kind.FOLD, "empty-text")
        classifyStop(normalized)?.let { return it }
        classifyReply(normalized)?.let { return it }
        classifySteer(normalized)?.let { return it }
        return Decision(Kind.FOLD, "no-interrupt-cue")
    }

    /**
     * 归一化：小写、全角标点转半角、空白压成一个空格、去掉句尾标点。
     * 保留词内结构（「stop it」保留空格），STOP 另有 compact 形式。
     */
    fun normalize(text: String): String {
        var t = text.trim().lowercase(Locale.ROOT)
        t = t.replace('，', ',').replace('。', '.').replace('！', '!')
            .replace('？', '?').replace('：', ':').replace('；', ';')
            .replace('、', ',')
        t = t.replace(Regex("\\s+"), " ").trim()
        return t.trimEnd('.', '!', '?', '~', '～', '…', ',', ':', ';', ' ')
            .trim()
    }

    // ── STOP：整句明确的停止口令 ─────────────────────────────────────────

    /**
     * compact STOP 模式：去掉空白与标点后整句匹配。只认独立口令 ——
     * 「取消闹钟」带宾语不会命中（那是新指令，FOLD/STEER）。
     */
    private val STOP_COMPACT = Regex(
        "^(?:请|请你|请帮我|帮我|麻烦你|麻烦|快|赶紧|先|please)*?" +
            "(全部停止|停止任务|停止|停下|停下来|停一下|停掉|停|全停|都停下|" +
            "算了别做了|算了|别做了|不要做了|别干了|不要干了|别继续了|不要继续了|" +
            "取消任务|取消|中止|终止|结束任务|" +
            "stopit|stopnow|stop|cancelthat|cancel|abort|halt)" +
            "(?:吧|啊|呀|了|一下|掉)?$",
    )

    private fun classifyStop(normalized: String): Decision? {
        // 去掉空白/标点后再整句匹配；英文的 "stop it" → "stopit"。
        val compact = normalized.replace(Regex("[\\s,，!?.:;、]"), "")
        val m = STOP_COMPACT.matchEntire(compact) ?: return null
        val cue = m.groupValues[1]
        return Decision(Kind.STOP, "stop-command:$cue", cue)
    }

    // ── REPLY：整句进度/状态提问 ─────────────────────────────────────────

    private val REPLY_PATTERNS: List<Pair<String, Regex>> = listOf(
        "progress-where" to Regex(
            "^(?:现在|目前|那|请问|说说|告诉我|看一下|看看|帮我看看)?\\s*" +
                "(?:进行到哪(?:一)?步?了?|到哪(?:一)?步?了?|做到哪(?:一)?步?了?|" +
                "进展到哪(?:一)?步?了?|" +
                "进度(?:怎么样|如何|呢|是多少|多少|到哪了)?|" +
                "进展(?:怎么样|如何|到哪了)?|进行得怎么样|进行得如何)$",
        ),
        "progress-doing" to Regex(
            "^(?:现在|你|目前)?\\s*(?:正在|在)?\\s*(?:干|做)(?:什么|嘛|啥)(?:呢|呀|啊)?$",
        ),
        "progress-status" to Regex(
            "^(?:现在|目前|那|已经)?\\s*" +
                "(?:怎么样了|好了吗|好了没|完成了吗|完成了没|" +
                "还要多久|还有多久|多久能好|快好了吗|快好了没)(?:了|呢|吗)?$",
        ),
        "progress-en" to Regex(
            "^(?:what'?s\\s+)?(?:the\\s+)?(?:progress|status)\\??$",
        ),
        "how-going-en" to Regex("^how'?s\\s+it\\s+going\\??$"),
        "how-going-en-2" to Regex("^how\\s+is\\s+it\\s+going\\??$"),
        "how-long-en" to Regex("^how\\s+long(?:\\s+until\\s+done)?\\??$"),
    )

    private fun classifyReply(normalized: String): Decision? {
        for ((name, regex) in REPLY_PATTERNS) {
            if (regex.matches(normalized)) {
                return Decision(Kind.REPLY, "progress-question:$name", name)
            }
        }
        return null
    }

    // ── STEER：纠正/换向的提示词 ───────────────────────────────────────

    private val STEER_PATTERNS: List<Pair<String, Regex>> = listOf(
        "negation-lead" to Regex(
            "^(?:不对|错了|你搞错了|弄错了|不是(?:这个|这样|那样|这么|让你|要这个))",
        ),
        "do-not-lead" to Regex(
            "^(?:你)?(?:先)?(?:别|不要)(?:用|点|打开|弄|搞|做|执行|继续用)",
        ),
        "change-lead" to Regex(
            "^(?:改成|换成|改用|改为|改去|换一个|换个|换种|重来)",
        ),
        "change-inline" to Regex(
            "(?:^|[, ])(?:改成|换成|改用|改为|换一下|换一个|换个|换种|换个方式|不要用|别用|别点|别打开|别弄|别搞|先别|先不)",
        ),
        "change-mid" to Regex(
            "(?:换一个|换个|换种)(?:方式|方法|思路|方案|来做|来吧)",
        ),
        "intent-fix" to Regex("我要的是|我不是要|不是要这个|不是要你"),
        "instead-en" to Regex("\\binstead\\b"),
        "no-lead-en" to Regex("^(?:no|nope|actually|wrong)\\b"),
        "change-en" to Regex("\\b(?:change|switch|use)\\b.*\\bto\\b"),
    )

    private fun classifySteer(normalized: String): Decision? {
        for ((name, regex) in STEER_PATTERNS) {
            if (regex.containsMatchIn(normalized)) {
                return Decision(Kind.STEER, "course-correction:$name", name)
            }
        }
        return null
    }

    // ── REPLY：用本地状态拼一句进度回答 ─────────────────────────────────

    /**
     * 用本地状态直接回答「进行到哪了」。只用已有状态（当前步/工具、上一动作、
     * 已运行秒数、排队数），不调用云端、不改 agentHistory。
     */
    fun progressAnswer(state: ProgressState): String {
        if (!state.running) return "当前没有正在执行的任务。"
        val parts = ArrayList<String>()
        parts += "进行中"
        state.elapsedSeconds?.takeIf { it >= 0 }?.let { parts += "已运行约 ${it} 秒" }
        val curTitle = state.currentToolTitle?.trim()?.takeIf { it.isNotEmpty() }
        val curName = state.currentToolName?.trim()?.takeIf { it.isNotEmpty() }
        when {
            state.toolRunning && curTitle != null -> parts += "当前步骤：$curTitle"
            state.toolRunning && curName != null -> parts += "当前工具：$curName"
            state.toolRunning -> parts += "正在执行工具"
            state.thinking -> parts += "模型正在思考"
            curTitle != null -> parts += "当前步骤：$curTitle"
            curName != null -> parts += "当前工具：$curName"
            else -> parts += "正在生成回复"
        }
        val last = state.lastToolTitle?.trim()?.takeIf { it.isNotEmpty() }
            ?: state.lastToolName?.trim()?.takeIf { it.isNotEmpty() }
        if (last != null) {
            val outcome = state.lastToolOutcome?.trim()?.takeIf { it.isNotEmpty() }
            parts += if (outcome != null) "上一步：$last（$outcome）" else "上一步：$last"
        }
        if (state.queued > 0) parts += "另有 ${state.queued} 条消息排队"
        return parts.joinToString(" · ") + "。"
    }
}
