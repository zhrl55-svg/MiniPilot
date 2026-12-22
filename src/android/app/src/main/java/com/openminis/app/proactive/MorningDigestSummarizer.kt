package com.openminis.app.proactive

import android.content.Context
import com.openminis.app.MinisApp
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.ThinkingLevel
import com.openminis.app.logging.AppLogger
import com.openminis.app.ui.chat.TitleCandidates
import kotlinx.coroutines.CancellationException
import java.time.ZoneId

/**
 * 晨间总结的云端单轮调用：不建会话、不给工具、不写聊天历史，
 * 按用户主模型组顺序依次尝试，直到某个候选返回可解析的 items。
 */
object MorningDigestSummarizer {

    private const val TAG = "MorningDigestSummarizer"
    private const val MAX_TOKENS = 600
    private const val SYNTHETIC_SESSION_ID = "morning-digest"

    suspend fun summarize(
        context: Context,
        sms: List<SmsInput>,
        inputs: DailyFeedInputs,
        nowMs: Long,
    ): List<DigestItem>? {
        val app = context.applicationContext as? MinisApp ?: return null
        if (!app.subsystemsReady()) {
            AppLogger.warning(TAG, "subsystems not ready -- skipping")
            return null
        }
        val repo = app.providerRepository
        val entries = repo.resolvedAgentLoopEntries()
        if (entries.isEmpty()) {
            AppLogger.warning(TAG, "no agent-loop model candidates")
            return null
        }
        val userPrompt = MorningDigestPrompt.user(sms, inputs, nowMs, ZoneId.systemDefault())
        val systemPrompt = MorningDigestPrompt.system()
        val result = walk(entries) { entry ->
            val provider = TitleCandidates.providerFor(
                repo = repo,
                context = context,
                entry = entry,
                sessionId = SYNTHETIC_SESSION_ID,
            ) ?: return@walk null
            val response = provider.sendMessage(
                messages = listOf(LLMMessage(role = LLMMessage.Role.USER, content = userPrompt)),
                systemPrompt = systemPrompt,
                maxTokens = MAX_TOKENS,
                temperature = null,
                thinkingLevel = ThinkingLevel.OFF,
            )
            MorningDigestParser.parse(response.text)
        }
        if (result == null) {
            AppLogger.warning(TAG, "all model candidates failed; sms=${sms.size}")
        }
        return result
    }

    internal suspend fun <T, R : Any> walk(
        entries: List<T>,
        tryOne: suspend (T) -> R?,
    ): R? {
        for (entry in entries) {
            val value = try {
                tryOne(entry)
            } catch (ce: CancellationException) {
                if (ce.cause == null) throw ce
                null
            } catch (t: Throwable) {
                AppLogger.warning(TAG, "candidate failed: ${t.message ?: t.javaClass.simpleName}")
                null
            }
            if (value != null) return value
        }
        return null
    }
}
