package com.openminis.app.offload.health

import android.content.Context
import com.openminis.app.agent.userask.PendingAsk
import com.openminis.app.agent.userask.UserAskCenter
import com.openminis.app.agent.userask.UserAskOption
import com.openminis.app.agent.userask.UserAskQuestion
import com.openminis.app.agent.userask.UserAskQuestionType
import com.openminis.app.agent.userask.UserAskResolver
import com.openminis.app.agent.userask.UserAskResultStatus
import com.openminis.app.agent.userask.UserAskRisk
import com.openminis.app.agent.userask.UserAskSettings
import com.openminis.app.logging.AppLogger
import java.util.UUID

/**
 * [PLAN-health-connect v2 Step 5, section 6.2] Once/always confirmation for
 * writing to Health Connect.
 *
 * This is the SAME shape as the hub-contract's risk-tiered approval
 * (docs/specs/hub-contract.md section 4/5, L1 "semantic write": once or
 * always, never a silent write) -- not a new flow invented for health data.
 * Concretely it reuses the card primitive the rest of this app already
 * built for exactly that idea, [UserAskCenter] + [PendingAsk], the same
 * machinery [com.openminis.app.agent.guard.Guard] drives for shell/file/
 * browser risk confirmations.
 *
 * It deliberately does NOT reuse [com.openminis.app.agent.guard.Guard] /
 * [com.openminis.app.agent.guard.ApprovalPolicy] wholesale, even though that
 * object already implements a general once/session/always model: that
 * classifier is a regex-based risk scanner tuned to shell commands, file
 * paths and URLs (ApprovalPolicy.ruleKey only recognizes `shell_execute`,
 * `file_write`, `file_edit`, `browser_use`), and extending its command/path
 * scanning to "is this a health data write" would mean teaching a
 * security-critical, already-dense classifier about an unrelated domain for
 * one call site. The plan's section 6.2 also only wants two choices (once /
 * always), not Guard's three (once / 10-minute session / always) -- matching
 * hub-contract C4.4's `mode.set` scopes of exactly `["once","always"]`, no
 * `"session"`. So this is its own small, metric-keyed state machine that
 * borrows the card UI primitive, not the classifier.
 *
 * "Always" is a persisted per-metric flag (SharedPreferences), not a
 * session-scoped grant: the plan is explicit that the once/always choice
 * should behave like a durable permission decision ("以后都直接执行"),
 * matching the hub-contract's persisted `rule_key`/`always` grants rather
 * than [com.openminis.app.agent.guard.ApprovalPolicy]'s 10-minute session
 * window.
 */
object HealthWriteApproval {

    private const val TAG = "HealthWriteApproval"
    private const val PREFS = "health_write_approval"

    private const val LABEL_ONCE = "仅这次"
    private const val LABEL_ALWAYS = "以后都直接执行"
    private const val LABEL_DENY = "不写入"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun key(metric: HealthMetric) = "always_${metric.name}"

    /** Whether the user has previously chosen "always" for this metric. */
    fun isAlwaysApproved(context: Context, metric: HealthMetric): Boolean =
        runCatching { prefs(context).getBoolean(key(metric), false) }.getOrDefault(false)

    /**
     * Revoke a persisted "always" grant for [metric] -- the Settings-side
     * escape hatch the plan's section 9 implies every persisted rule needs
     * (same spirit as hub-contract's "rule_key... 可按设备撤销").
     */
    fun revokeAlways(context: Context, metric: HealthMetric) {
        runCatching { prefs(context).edit().remove(key(metric)).apply() }
    }

    /** What the person chose on the confirmation card, or the no-card fast path. */
    enum class Choice { ALWAYS_RULE, ONCE, ALWAYS, DENIED, TIMED_OUT }

    data class Decision(val choice: Choice) {
        val approved: Boolean get() = choice == Choice.ALWAYS_RULE || choice == Choice.ONCE || choice == Choice.ALWAYS
    }

    /**
     * Decide whether [metric] needs a confirmation card right now, and show
     * it if so. Returns [Decision.approved] = true exactly when the write
     * should proceed.
     *
     * - If a persisted "always" grant already exists, returns
     *   [Choice.ALWAYS_RULE] immediately -- no card. This is "后续同类写入都不
     *   再弹确认卡片" from the plan's section 6.2 and the acceptance item 4 in
     *   section 10.
     * - Otherwise shows a two-choice-plus-deny card (once / always / deny)
     *   and waits for the user's answer, recording "always" into
     *   SharedPreferences if chosen.
     *
     * [summary] is the human-readable description of exactly what will be
     * written (e.g. "体重 70.0 kg"), shown on the card -- callers must build
     * it from the value they actually parsed out of the user's own words
     * (see HealthWriteTool), never from a value the model invented, per the
     * plan's section 6.2 last paragraph.
     */
    suspend fun checkAndMaybeConfirm(
        context: Context,
        metric: HealthMetric,
        summary: String,
        sessionId: String,
        toolCallId: String,
    ): Decision {
        if (isAlwaysApproved(context, metric)) {
            AppLogger.info(TAG, "[health-write] always_rule metric=${metric.name}")
            return Decision(Choice.ALWAYS_RULE)
        }
        val options = listOf(
            UserAskOption(LABEL_ONCE, "只写入这一次，下次同类写入仍会再问"),
            UserAskOption(LABEL_ALWAYS, "以后${metric.displayName}的写入请求都直接执行，可在设置里撤销"),
            UserAskOption(LABEL_DENY, "不写入"),
        )
        val question = UserAskQuestion(
            type = UserAskQuestionType.OPTIONS,
            question = "要把 $summary 写入 Health Connect 吗？",
            header = "健康数据写入确认 · ${metric.displayName}",
            options = options,
            impact = summary,
            risk = UserAskRisk.MEDIUM,
        )
        val ask = PendingAsk.create(
            requestId = "health-write-${UUID.randomUUID()}",
            sessionId = sessionId,
            toolCallId = toolCallId,
            questions = listOf(question),
            nowMs = System.currentTimeMillis(),
            // Same floor as Guard.requestApproval: a write must never hang
            // the agent run forever if nobody answers the card.
            timeoutMinutes = UserAskSettings.timeoutMinutes(context).coerceAtLeast(1),
        )
        UserAskCenter.begin(ask, ownedByToolCall = false)
        AppLogger.info(
            TAG,
            "[health-write] waiting_approval metric=${metric.name} sid=${sessionId.take(8)} tool=${toolCallId.take(16)}",
        )
        val resultJson = UserAskCenter.wait(ask.requestId)
        val decision = decisionFromCardResult(resultJson)
        if (decision.choice == Choice.ALWAYS) {
            runCatching { prefs(context).edit().putBoolean(key(metric), true).apply() }
            AppLogger.info(TAG, "[health-write] always_granted metric=${metric.name}")
        } else {
            AppLogger.info(TAG, "[health-write] decision=${decision.choice} metric=${metric.name}")
        }
        return decision
    }

    /**
     * Pure mapping from the user_ask tool_result JSON to a [Decision].
     * Unit-tested directly (HealthWriteApprovalTest) without going through
     * [UserAskCenter] at all -- the same separation [Guard.approvalFrom]
     * uses for its own card-result parsing.
     */
    internal fun decisionFromCardResult(resultJson: String?): Decision {
        val entry = UserAskResolver.parseResults(resultJson).firstOrNull()
            ?: return Decision(Choice.DENIED)
        return when (entry.status) {
            UserAskResultStatus.TIMEOUT -> Decision(Choice.TIMED_OUT)
            UserAskResultStatus.ANSWERED, UserAskResultStatus.OTHER, UserAskResultStatus.DELEGATED -> {
                val answer = entry.answer.joinToString(" ")
                when {
                    answer.startsWith(LABEL_ALWAYS) -> Decision(Choice.ALWAYS)
                    answer.startsWith(LABEL_ONCE) -> Decision(Choice.ONCE)
                    else -> Decision(Choice.DENIED)
                }
            }
            else -> Decision(Choice.DENIED)
        }
    }
}
