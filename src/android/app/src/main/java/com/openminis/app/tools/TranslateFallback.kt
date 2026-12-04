package com.openminis.app.tools

import android.content.Context
import com.openminis.app.MinisApp
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.ModelEntry
import com.openminis.app.data.model.ThinkingLevel
import com.openminis.app.data.repository.ProviderRepository
import com.openminis.app.logging.AppLogger
import com.openminis.app.provider.ProviderFactory

/**
 * [T-voice-translate-fallback] 免 key 端点被限流或不可用时的云端 LLM 兜底。
 *
 * 走 App 现有的 provider 路径（ProviderFactory + repository 的凭据），不另造
 * HTTP 客户端；按可用条目顺序最多试 3 个，谁成功用谁。产出的译文仍然交给
 * 调用方用云端 TTS 朗读——这条函数只负责拿到文本。
 */
object TranslateFallback {

    private const val TAG = "TranslateFallback"
    private const val MAX_CANDIDATES = 10

    /**
     * Translation runs on one aggregator only: Magpie. It is the provider the
     * app already talks to and the one whose upstreams the user keeps on.
     * Entries from other instances stay at the TAIL of the chain, so a full
     * Magpie outage degrades to another provider instead of hard-failing.
     */
    private const val PREFERRED_PROVIDER = "Magpie"

    suspend fun translate(context: Context, text: String, target: String): String {
        val app = context.applicationContext as? MinisApp
            ?: error("MinisApp 未初始化")
        val repo = app.providerRepository
        // One entry per model id: the same model can be listed under several
        // provider instances, and burning candidate slots on duplicates of a
        // dead upstream wastes the whole chain.
        val all = repo.allVisibleEntries().distinctBy { it.baseModel.id }
        val preferred = all.filter { entry ->
            repo.instance(entry.providerInstanceId)?.label
                ?.equals(PREFERRED_PROVIDER, ignoreCase = true) == true
        }
        // At most MAX-2 from Magpie, so two slots always stay free for the
        // tail: if Magpie's whole top is upstreams that are switched off, the
        // chain must still reach a provider that is not.
        val candidates = (preferred.take(MAX_CANDIDATES - 2) + all)
            .distinctBy { it.baseModel.id }
            .take(MAX_CANDIDATES)
        if (candidates.isEmpty()) error("没有可用的模型")
        var last: Throwable? = null
        for (entry in candidates) {
            try {
                return send(repo, entry, context, text, target)
            } catch (t: Throwable) {
                last = t
                AppLogger.info(TAG, "candidate ${entry.baseModel.id} failed: ${t.message}")
            }
        }
        throw last ?: IllegalStateException("LLM 翻译失败")
    }

    private suspend fun send(
        repo: ProviderRepository,
        entry: ModelEntry,
        context: Context,
        text: String,
        target: String,
    ): String {
        val instance = repo.instance(entry.providerInstanceId)
            ?: error("provider instance ${entry.providerInstanceId} 不存在")
        val apiKey = repo.requestCredential(instance)
            ?: error("${instance.label} 没有可用凭据")
        val provider = ProviderFactory.create(
            instance,
            apiKey,
            entry.baseModel,
            context,
            sessionId = ProviderFactory.oneOffSessionId(),
            overrides = entry.overrides,
        )
        val response = provider.sendMessage(
            messages = listOf(LLMMessage(role = LLMMessage.Role.USER, content = text)),
            systemPrompt = systemPrompt(target),
            maxTokens = (text.length * 3 + 200).coerceIn(200, 1500),
            thinkingLevel = ThinkingLevel.OFF,
        )
        val out = response.text.trim().trim('"', '“', '”', '「', '」', '\'', ' ')
        if (out.isBlank()) error("模型返回空译文")
        AppLogger.info(TAG, "llm translate ok target=$target chars=${out.length} model=${entry.baseModel.id}")
        return out
    }

    internal fun systemPrompt(target: String): String =
        "You are a translation engine. Translate the user's message into " +
            TranslateLanguage.promptName(target) +
            ". Output ONLY the translation — no quotes, no explanations, no preamble. " +
            "Keep names, numbers and formatting intact. " +
            "If the text is already in the target language, output it unchanged."
}
