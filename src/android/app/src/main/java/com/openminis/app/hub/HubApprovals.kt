package com.openminis.app.hub

import com.openminis.app.agent.userask.PendingAsk
import com.openminis.app.logging.AppLogger
import com.openminis.app.agent.userask.UserAskCenter
import com.openminis.app.agent.userask.UserAskOption
import com.openminis.app.agent.userask.UserAskQuestion
import com.openminis.app.agent.userask.UserAskQuestionType
import com.openminis.app.agent.userask.UserAskRisk
import com.openminis.app.agent.userask.UserAskResultStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * The approval round trip (contract C4).
 *
 * The PC side sends `event{stage:"approval"}` and waits. The person answers
 * **here**, on the phone that asked for the work — the card is rendered by
 * the existing user-ask UI, inside the tool block that started the call, so
 * the answer and the request sit in the same place in the transcript.
 *
 * Two rules from the contract that shape this file:
 *  - C4.2 `approve` is a *call*, not a frame of its own: it goes out with an
 *    id, has a timeout and gets a result.
 *  - C4.6 the wait happens on the websocket frame layer, never inside an
 *    offload call: an `ASK_ONCE` that blocked an offload IPC would pin the
 *    guest command and one of the 128 offload workers for as long as the
 *    person takes to answer.
 */
object HubApprovals {
    private const val TAG = "HubApprovals"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private const val LABEL_ONCE = "允许一次"
    private const val LABEL_SESSION = "10 分钟内允许这类"
    private const val LABEL_ALWAYS = "总是允许这类"
    private const val LABEL_DENY = "拒绝"

    /** The scope the person picked, sent back with the `approve` call. */
    enum class Scope(val wire: String) {
        ONCE("once"),
        SESSION("session"),
        ALWAYS("always"),
        ;

        companion object {
            fun parse(raw: String): Scope? = entries.firstOrNull { it.wire == raw }
        }
    }

    data class Answer(
        val approvalId: String,
        val allow: Boolean,
        val scope: Scope = Scope.ONCE,
        val ruleKey: String? = null,
        val ruleDisplay: String? = null,
    )

    /**
     * Show the card and answer it.
     *
     * @param onAnswer called once the person answered or the card timed out —
     *   the caller turns that into the `approve` call, carrying the chosen
     *   scope so the PC side can remember the rule.
     */
    fun present(
        card: JSONObject,
        sessionId: String,
        toolCallId: String,
        onAnswer: (Answer) -> Unit,
    ) {
        val approvalId = card.optString("approval_id")
        if (approvalId.isEmpty()) return

        val timeoutSec = card.optInt("timeout", 120)
        val preview = card.optString("preview_zh").ifBlank { card.optString("preview") }
        val device = card.optString("device").ifBlank { "远程设备" }
        val risk = if (card.optString("risk") == "high") UserAskRisk.HIGH else UserAskRisk.MEDIUM
        val offers = offers(card)
        val canRemember = offers.always || offers.session

        val options = buildList {
            add(UserAskOption(LABEL_ONCE, "只执行这一次"))
            if (offers.session) {
                add(UserAskOption(LABEL_SESSION, "同类操作 10 分钟内不再询问"))
            }
            if (offers.always) {
                add(UserAskOption(LABEL_ALWAYS, "总是允许这类，可在 PC 上撤销"))
            }
            add(UserAskOption(LABEL_DENY, "不执行"))
        }
        val question = UserAskQuestion(
            type = UserAskQuestionType.OPTIONS,
            question = preview.ifBlank { "$device 请求执行一个远程动作" },
            header = "$device 的远程请求",
            options = options,
            impact = buildString {
                append("这个动作会在 $device 上真实执行")
                if (canRemember) append("\n规则：").append(offers.ruleDisplay)
            },
            risk = risk,
        )
        val ask = PendingAsk.create(
            requestId = "hub-$approvalId",
            sessionId = sessionId,
            toolCallId = toolCallId,
            questions = listOf(question),
            nowMs = System.currentTimeMillis(),
            timeoutMinutes = ((timeoutSec + 59) / 60).coerceAtLeast(1),
        )
        // ownedByToolCall = false: this card is not the answer of the tool
        // call — the tool call's result is the remote output. Claiming it would
        // make the agent loop expect the card's own JSON as the tool result.
        UserAskCenter.begin(ask, ownedByToolCall = false)

        scope.launch {
            val result = UserAskCenter.wait(ask.requestId)
            val answer = parseAnswer(result, approvalId, offers.ruleKey, offers.ruleDisplay, offers.scopes)
            AppLogger.info(
                TAG,
                "approval $approvalId answered allow=${answer.allow} scope=${answer.scope.wire}",
            )
            onAnswer(answer)
        }
    }

    /**
     * Which lasting options a card may show, and the rule they would write.
     *
     * The PC is the authority: it sends `scopes` for the actions a person may
     * remember, and a `rule_key` only when the rule is safe to store (never
     * for a destructive or money command). The card's `risk` field is a
     * display badge, not a second gate — `shell` is labelled "high" as a
     * whole, and treating that as "no lasting rule" hid the option on every
     * remote shell card.
     */
    internal data class Offers(
        val session: Boolean,
        val always: Boolean,
        val ruleKey: String?,
        val ruleDisplay: String?,
    ) {
        val scopes: Set<Scope>
            get() = buildSet {
                if (session) add(Scope.SESSION)
                if (always) add(Scope.ALWAYS)
            }
    }

    internal fun offers(card: JSONObject): Offers {
        val arr = card.optJSONArray("scopes")
        val scopes = (0 until (arr?.length() ?: 0))
            .mapNotNull { Scope.parse(arr!!.optString(it)) }
            .toSet()
        val ruleKey = card.optString("rule_key").ifBlank { null }
        val ruleDisplay = card.optString("rule_display").ifBlank { null }
        val rememberable = ruleKey != null && ruleDisplay != null
        return Offers(
            session = rememberable && Scope.SESSION in scopes,
            always = rememberable && Scope.ALWAYS in scopes,
            ruleKey = ruleKey,
            ruleDisplay = ruleDisplay,
        )
    }

    /** The card's chosen label, or null when there was no clear selection. */
    internal fun chosenLabel(resultJson: String): String? {
        val arr = runCatching { JSONObject(resultJson).optJSONArray("results") }.getOrNull() ?: return null
        var allowLabel: String? = null
        for (i in 0 until arr.length()) {
            val entry = arr.optJSONObject(i) ?: continue
            if (entry.optString("status") != UserAskResultStatus.ANSWERED.wire) continue
            val text = when (val a = entry.opt("answer")) {
                is String -> a
                is JSONArray -> (0 until a.length()).map { a.optString(it) }.joinToString(" ")
                else -> ""
            }
            // Keep the old fail-closed rule: an explicit denial ANYWHERE wins.
            if (text.contains(LABEL_DENY)) return LABEL_DENY
            if (text.contains(LABEL_ALWAYS)) allowLabel = LABEL_ALWAYS
            else if (text.contains(LABEL_SESSION) && allowLabel != LABEL_ALWAYS) allowLabel = LABEL_SESSION
            else if (text.contains(LABEL_ONCE) && allowLabel == null) allowLabel = LABEL_ONCE
        }
        return allowLabel
    }

    /**
     * Fail-closed answer: only an explicit allow label can become allow=true.
     * A lasting scope is honoured only when the card actually offered it;
     * anything else collapses to "allow once".
     */
    internal fun parseAnswer(
        resultJson: String,
        approvalId: String,
        ruleKey: String?,
        ruleDisplay: String?,
        allowedScopes: Set<Scope>,
    ): Answer {
        val label = chosenLabel(resultJson)
        if (label == LABEL_DENY || label == null) return Answer(approvalId, allow = false)
        val scope = when (label) {
            LABEL_ALWAYS -> if (Scope.ALWAYS in allowedScopes) Scope.ALWAYS else Scope.ONCE
            LABEL_SESSION -> if (Scope.SESSION in allowedScopes) Scope.SESSION else Scope.ONCE
            else -> Scope.ONCE
        }
        if (scope == Scope.ONCE) return Answer(approvalId, allow = true)
        return Answer(approvalId, allow = true, scope = scope, ruleKey = ruleKey, ruleDisplay = ruleDisplay)
    }

    /**
     * The card's result JSON is an array of entries; an answered options
     * question carries the chosen label under "answer". Anything else — a
     * timeout, a dismissal, an unreadable payload — counts as "no".
     */
    // internal, not private: this is the one place where "允许一次" can turn
    // into allow=false, and it already did twice. HubApprovalsTest pins it.
    internal fun parseAllow(resultJson: String): Boolean =
        parseAnswer(resultJson, "", null, null, emptySet()).allow
}
