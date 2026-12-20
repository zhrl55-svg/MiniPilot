package com.openminis.app.scheduled

import android.content.Context
import com.openminis.app.MinisApp
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.ThinkingLevel
import com.openminis.app.logging.AppLogger
import com.openminis.app.ui.chat.TitleCandidates
import java.util.concurrent.ConcurrentHashMap

/**
 * [T-conditional-trigger] PLAN sec.4 Phase 3 / sec.5 -- single-turn semantic
 * judgment for [ConditionSpec.NotificationSemantic] leaves: "does this
 * notification satisfy <criterion>?", answered yes/no by the model the TASK
 * is already bound to (`task.modelId` / `task.modelBinding`), the same
 * resolution [ScheduledAgentRunner] uses for the task's own prompt.
 *
 * Hard requirements carried over unchanged from the PLAN's v1-v3 red lines
 * (sec.7 "limiting and first-time confirmation are hard requirements"):
 *  - This call does NOT create a chat session, does NOT touch chat history,
 *    and does NOT give the model any tools. It is a bare
 *    `LLMProvider.sendMessage(...)` with exactly one user message -- the
 *    same "no agent loop" shape [SessionTitleRegenerator] uses for title
 *    generation, chosen for the same reason: this is a classification call,
 *    not a conversation turn.
 *  - Rate-limited PER LEAF (PLAN sec.5), not per task: a task with two
 *    `NotificationSemantic` leaves gets [ScheduledTask.conditionJudgeBudgetPerHour]
 *    calls per hour for EACH leaf, because each leaf is reacting to an
 *    independent notification stream and a shared/divided budget would make
 *    a task's effective rate depend on how many semantic leaves someone
 *    happened to add to it.
 *
 * [T-conditional-trigger] PLAN sec.5's first-time user confirmation is
 * enforced by [NotificationSemanticConsent]: [judge] checks it before every
 * call and fails closed until the user has accepted the dialog shown the
 * first time a NotificationSemantic leaf is saved in the editor. This covers
 * tasks that might be created by other means too (e.g. a hand-edited store
 * row), not just the editor path.
 */
object ScheduledConditionJudge {

    private const val TAG = "ScheduledConditionJudge"

    /** Used when [ScheduledTask.conditionJudgeBudgetPerHour] is null. */
    const val DEFAULT_BUDGET_PER_HOUR = 12

    private const val WINDOW_MS = 60 * 60 * 1000L

    /** Max characters of notification title/text fed into the judge prompt -- plenty for a classification call. */
    private const val MAX_NOTIFICATION_CHARS = 300

    /** fire timestamps, per "$taskId:$leafId" key, within the trailing hour. */
    private val windows = ConcurrentHashMap<String, ArrayDeque<Long>>()

    /**
     * Whether a judge call for [key] is allowed right now under [budgetPerHour];
     * if so, records this attempt. Synchronized per-key critical section is
     * cheap (a handful of longs) and keeps two notifications arriving back
     * to back from both slipping through a check-then-act race.
     */
    private fun tryConsumeBudget(key: String, budgetPerHour: Int, now: Long): Boolean = synchronized(windows) {
        val dq = windows.getOrPut(key) { ArrayDeque() }
        while (dq.isNotEmpty() && now - dq.first() > WINDOW_MS) dq.removeFirst()
        if (dq.size >= budgetPerHour) return@synchronized false
        dq.addLast(now)
        true
    }

    /**
     * Ask the model whether [notificationTitle] / [notificationText] satisfy
     * [leaf]'s criterion. Returns false (never throws) on any failure --
     * rate-limited, no bound/available model, every candidate model
     * erroring -- matching PLAN sec.7's "fail closed, never fire from an
     * ambiguous judge call" spirit; the caller only treats a definite `true`
     * as the leaf having fired.
     */
    suspend fun judge(
        context: Context,
        task: ScheduledTask,
        leaf: ConditionSpec.NotificationSemantic,
        notificationTitle: String,
        notificationText: String,
    ): Boolean {
        if (!NotificationSemanticConsent.isConfirmed(context)) {
            AppLogger.info(
                TAG,
                "judge skipped: first-use confirmation not granted task=${task.id.take(8)} leaf=${leaf.leafId().take(24)}",
            )
            return false
        }
        val budget = task.conditionJudgeBudgetPerHour ?: DEFAULT_BUDGET_PER_HOUR
        val key = "${task.id}:${leaf.leafId()}"
        val now = System.currentTimeMillis()
        if (!tryConsumeBudget(key, budget, now)) {
            AppLogger.info(
                TAG,
                "judge skipped: budget exceeded task=${task.id.take(8)} leaf=${leaf.leafId().take(24)} budget=$budget/h",
            )
            return false
        }

        val app = context.applicationContext as? MinisApp ?: run {
            AppLogger.warning(TAG, "judge: Application is not MinisApp -- skipping")
            return false
        }
        if (!app.subsystemsReady()) {
            AppLogger.warning(TAG, "judge: MinisApp subsystems not initialized -- skipping")
            return false
        }

        val candidates = TitleCandidates.forSession(
            app.providerRepository,
            sessionId = task.id,
            primary = TitleCandidates.PrimarySource.parse(task.modelBinding),
            sessionModelId = task.modelId,
        )
        if (candidates.isEmpty()) {
            AppLogger.warning(TAG, "judge: no usable model bound to task=${task.id.take(8)} -- skipping")
            return false
        }

        val prompt = buildPrompt(leaf.criterion, notificationTitle, notificationText)
        val result = TitleCandidates.walk(candidates, origin = "condition-judge") { entry ->
            val provider = TitleCandidates.providerFor(app.providerRepository, app, entry, sessionId = task.id)
                ?: return@walk null
            // [T-conditional-trigger] Bare sendMessage, no tools, maxTokens=8:
            // this is a yes/no classification, not a conversation turn. No
            // ChatRepository session is created and nothing here is persisted
            // to any chat history (PLAN sec.7 red line).
            val response = provider.sendMessage(
                messages = listOf(LLMMessage(role = LLMMessage.Role.USER, content = prompt)),
                systemPrompt = JUDGE_SYSTEM_PROMPT,
                maxTokens = 8,
                temperature = null,
                thinkingLevel = ThinkingLevel.OFF,
            )
            parseYesNo(response.text)
        }
        return result ?: false
    }

    private fun buildPrompt(criterion: String, title: String, text: String): String = buildString {
        append("Notification title: ").append(title.take(MAX_NOTIFICATION_CHARS)).append('\n')
        append("Notification text: ").append(text.take(MAX_NOTIFICATION_CHARS)).append('\n')
        append("Criterion: ").append(criterion.take(MAX_NOTIFICATION_CHARS))
    }

    /** Strict parse: only an unambiguous leading yes/no counts, so a hedging or truncated reply never fires the task. */
    internal fun parseYesNo(raw: String): Boolean {
        val cleaned = raw.trim().lowercase().removePrefix("\"").removeSuffix("\"")
        return cleaned == "yes" || cleaned.startsWith("yes ") || cleaned.startsWith("yes,") || cleaned.startsWith("yes.")
    }

    private const val JUDGE_SYSTEM_PROMPT =
        "You are a strict yes/no classifier for a notification-triggered automation rule. " +
            "Given a notification and a short criterion, reply with exactly one word: " +
            "\"yes\" if the notification clearly satisfies the criterion, otherwise \"no\". " +
            "Never explain, never add punctuation beyond the single word, never ask a question."
}
