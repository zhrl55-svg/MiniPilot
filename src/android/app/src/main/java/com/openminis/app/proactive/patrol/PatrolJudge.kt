package com.openminis.app.proactive.patrol

import android.content.Context
import com.openminis.app.MinisApp
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.ThinkingLevel
import com.openminis.app.logging.AppLogger
import com.openminis.app.proactive.MorningDigestSummarizer
import com.openminis.app.ui.chat.TitleCandidates

/**
 * 「值不值得汇报」的判断：单轮、无工具、不写聊天历史的云端调用（复用
 * MorningDigestSummarizer 的 provider 解析与候选轮询）。系统提示词 = 规则
 * 文本（每次从可改的规则文件读取），用户消息 = 四块 digest。
 *
 * 边界：这一调用没有任何工具/动作能力，结构上只能“说”，不能执行对外动作；
 * 需要用户本人或对外的事只能在正文里提醒。
 */
data class PatrolDecision(
    val report: Boolean,
    val lines: List<String>,
    val reason: String,
) {
    val text: String get() = lines.joinToString("\n")
    val conclusion: String get() = lines.firstOrNull().orEmpty()
}

object PatrolJudge {

    private const val TAG = "ProactivePatrol"
    private const val MAX_TOKENS = 800
    private const val SYNTHETIC_SESSION_ID = "proactive-patrol"
    const val SILENT_PHRASE = "无值得汇报的事项"
    private val SILENT_LINE = Regex("^巡检\\s*\\d{1,2}:\\d{2}\\s*[：:]\\s*无值得汇报的事项[。.]?$")
    private val SILENT_ANY_TIME = Regex("^巡检[^：:]{0,12}[：:]\\s*无值得汇报的事项[。.]?$")

    /**
     * 解析模型输出：
     *  - 空输出 → 静默（reason=模型无输出，不打扰）；
     *  - 只有一行且是「巡检 HH:MM：无值得汇报的事项」→ 静默；
     *  - 否则算汇报，按 maxLines 截断（规则要求 ≤6 行，超了截断不丢首行）。
     */
    fun parseDecision(raw: String?, maxLines: Int): PatrolDecision {
        val cleaned = raw.orEmpty().replace("\r\n", "\n").trim()
        if (cleaned.isEmpty()) {
            return PatrolDecision(false, emptyList(), "模型无输出")
        }
        val lines = cleaned.split('\n').map { it.trimEnd() }.filter { it.isNotBlank() }
        if (lines.size == 1 && (SILENT_LINE.matches(lines[0]) || SILENT_ANY_TIME.matches(lines[0]))) {
            return PatrolDecision(false, emptyList(), lines[0])
        }
        if (lines.size == 1 && lines[0].contains(SILENT_PHRASE)) {
            return PatrolDecision(false, emptyList(), lines[0])
        }
        val limit = maxLines.coerceAtLeast(1)
        val kept = lines.take(limit)
        return PatrolDecision(true, kept, "规则判定值得汇报")
    }

    /**
     * 候选顺序：配置的 judge_models → agent-loop 配置条目 → 其余可见聊天模型
     * （排除语音/嵌入/视觉等非聊天条目，最多补 6 个兜底）。逐个尝试直到拿到
     * 非空回复；单个候选失败只记日志，不影响后面的候选。
     */
    suspend fun ask(context: Context, rules: String, digest: String, judgeModels: List<String> = emptyList()): String? {
        val app = context.applicationContext as? MinisApp ?: return null
        if (!app.subsystemsReady()) {
            AppLogger.warning(TAG, "subsystems not ready -- skipping judge call")
            return null
        }
        val repo = app.providerRepository
        val entries = candidates(repo.allVisibleEntries(), repo.resolvedAgentLoopEntries(), judgeModels, { it.id })
        if (entries.isEmpty()) {
            AppLogger.warning(TAG, "no model candidates")
            return null
        }
        AppLogger.info(TAG, "judge candidates=${entries.size} first=${entries.first().id}")
        return MorningDigestSummarizer.walk(entries) { entry ->
            val provider = TitleCandidates.providerFor(
                repo = repo,
                context = context,
                entry = entry,
                sessionId = SYNTHETIC_SESSION_ID,
            ) ?: return@walk null
            val response = provider.sendMessage(
                messages = listOf(LLMMessage(role = LLMMessage.Role.USER, content = digest)),
                systemPrompt = rules,
                maxTokens = MAX_TOKENS,
                temperature = null,
                thinkingLevel = ThinkingLevel.OFF,
            )
            response.text.takeIf { it.isNotBlank() }?.also {
                AppLogger.info(TAG, "judge ok entry=${entry.id}")
            }
        }
    }

    private val NON_CHAT_HINTS = listOf(
        "speech", "tts", "asr", "whisper", "embed", "rerank", "vision-only",
        "image", "audio", "video", "music", "transcribe", "realtime", "search",
    )

    /** 纯函数：拼出候选列表（去重、封顶 [MAX_CANDIDATES]）。 */
    fun <T> candidates(
        visible: List<T>,
        agentLoop: List<T>,
        judgeModels: List<String>,
        idOf: (T) -> String,
        maxCandidates: Int = MAX_CANDIDATES,
    ): List<T> {
        val out = mutableListOf<T>()
        val seen = mutableSetOf<String>()
        fun add(e: T) {
            if (out.size >= maxCandidates) return
            if (seen.add(idOf(e))) out.add(e)
        }
        if (judgeModels.isNotEmpty()) {
            for (id in judgeModels) visible.firstOrNull { idOf(it) == id }?.let(::add)
        }
        agentLoop.forEach(::add)
        var fallback = 0
        for (e in visible) {
            if (fallback >= 6 || out.size >= maxCandidates) break
            val id = idOf(e).lowercase()
            if (NON_CHAT_HINTS.any { id.contains(it) }) continue
            val before = out.size
            add(e)
            if (out.size > before) fallback++
        }
        return out
    }

    private const val MAX_CANDIDATES = 8
}
