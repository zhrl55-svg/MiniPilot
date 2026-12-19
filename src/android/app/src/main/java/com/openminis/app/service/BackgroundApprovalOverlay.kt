package com.openminis.app.service

import com.openminis.app.agent.userask.PendingAsk
import com.openminis.app.agent.userask.UserAskAnswer
import com.openminis.app.agent.userask.UserAskCenter
import com.openminis.app.agent.userask.UserAskConfirmChoice
import com.openminis.app.agent.userask.UserAskQuestionType
import com.openminis.app.agent.userask.UserAskState
import com.openminis.app.config.confirm.PendingConfigChange
import com.openminis.app.logging.AppLogger

/**
 * [T-android-approval-overlay] One process-wide card for every ask that needs a
 * person while MiniPilot is in the background.
 *
 * WHY: the cards used to live only inside the chat Activity. An ask raised while
 * the user was operating another app therefore either became a notification or
 * (worse) dragged MiniPilot back to the foreground, pushing the target app out
 * of focus. The overlay is a SECOND entrance to the SAME asks: its buttons call
 * the very same UserAskCenter / LocalActionApprovalCenter / ConfigConfirmationGate
 * callbacks, so wait(), first-answer-wins, timeouts and result JSON do not fork.
 *
 * This object owns only the state and the card description. The window itself
 * lives in [ApprovalOverlayController] so the state machine stays JVM-testable.
 */
object BackgroundApprovalOverlay {

    private const val TAG = "ApprovalOverlay"

    data class Action(
        val label: String,
        val onClick: () -> Unit,
        val primary: Boolean = false,
        val destructive: Boolean = false,
    )

    data class Card(
        val id: String,
        val title: String,
        val body: String,
        val actions: List<Action>,
        val footer: String? = null,
    )

    interface Sink {
        fun show(card: Card)
        fun hide()
        /** Only ever called from an explicit user tap on a fallback action. */
        fun openActivity(reason: String)
    }

    @Volatile
    var sink: Sink? = null

    private val lock = Any()
    private var appForeground = true
    private val asks = LinkedHashMap<String, PendingAsk>()
    private var local: LocalCard? = null
    private var config: ConfigCard? = null
    private var interrupt: Card? = null

    private data class LocalCard(
        val id: String,
        val title: String,
        val summary: String,
        val options: List<Pair<String, String?>>,
        val onOption: (String?) -> Unit,
    )

    private data class ConfigCard(
        val id: String,
        val change: PendingConfigChange,
        val onApprove: () -> Unit,
        val onReject: () -> Unit,
    )

    fun onForegroundChanged(foreground: Boolean) {
        synchronized(lock) { appForeground = foreground }
        publish()
    }

    fun onAskChanged(ask: PendingAsk, appForeground: Boolean = isAppForeground()) {
        synchronized(lock) {
            this.appForeground = appForeground
            if (ask.state == UserAskState.PENDING) asks[ask.requestId] = ask else asks.remove(ask.requestId)
        }
        publish()
    }

    fun onAskRemoved(requestId: String) {
        synchronized(lock) { asks.remove(requestId) }
        publish()
    }

    /**
     * Replace the whole pending-ask snapshot. The UI's StateFlow only keeps
     * open asks, so an ask that was dismissed while backgrounded must also
     * disappear from the overlay without waiting for a terminal transition.
     */
    fun onAsksChanged(pending: Collection<PendingAsk>, appForeground: Boolean = isAppForeground()) {
        synchronized(lock) {
            this.appForeground = appForeground
            asks.clear()
            pending.forEach { if (it.state == UserAskState.PENDING) asks[it.requestId] = it }
        }
        publish()
    }

    fun onLocalApproval(
        id: String,
        title: String,
        summary: String,
        options: List<Pair<String, String?>>,
        onOption: (String?) -> Unit,
        appForeground: Boolean = isAppForeground(),
    ) {
        synchronized(lock) {
            this.appForeground = appForeground
            local = LocalCard(id, title, summary, options, onOption)
        }
        publish()
    }

    fun onLocalApprovalCleared(id: String) {
        synchronized(lock) {
            if (local?.id == id) local = null
        }
        publish()
    }

    fun onLocalApprovalCleared() {
        synchronized(lock) { local = null }
        publish()
    }

    fun onConfigPending(
        change: PendingConfigChange,
        appForeground: Boolean = isAppForeground(),
        onApprove: () -> Unit,
        onReject: () -> Unit,
    ) {
        synchronized(lock) {
            this.appForeground = appForeground
            config = ConfigCard(change.id, change, onApprove, onReject)
        }
        publish()
    }

    fun onConfigCleared(id: String) {
        synchronized(lock) {
            if (config?.id == id) config = null
        }
        publish()
    }

    fun onConfigCleared() {
        synchronized(lock) { config = null }
        publish()
    }

    /**
     * [JR-05] 触摸打断确认卡片：用户触摸正在执行的无障碍流程时阻塞流程并询问
     * 是否停止。它优先于 ask/本地审批/配置卡片，且不受应用前后台限制——
     * 此时前台通常是被操作的目标应用。
     */
    fun onInterruptPrompt(
        id: String,
        title: String,
        body: String,
        onStop: () -> Unit,
        onContinue: () -> Unit,
    ) {
        synchronized(lock) {
            interrupt = Card(
                id = "interrupt:$id",
                title = title,
                body = body,
                actions = listOf(
                    Action("停止任务", onStop, destructive = true),
                    Action("继续任务", onContinue, primary = true),
                ),
            )
        }
        publish()
    }

    fun onInterruptPromptCleared(id: String) {
        synchronized(lock) {
            if (interrupt?.id == "interrupt:$id") interrupt = null
        }
        publish()
    }

    fun resetForTest() {
        synchronized(lock) {
            appForeground = true
            asks.clear()
            local = null
            config = null
            interrupt = null
        }
        sink?.hide()
    }

    private fun isAppForeground(): Boolean = synchronized(lock) { appForeground }

    private fun publish() {
        val target = synchronized(lock) {
            interrupt ?: if (appForeground) {
                null
            } else {
                firstAskCard()
                    ?: local?.let(::localCard)
                    ?: config?.let(::configCard)
            }
        }
        val s = sink
        if (target == null) {
            s?.hide()
        } else {
            s?.show(target)
        }
    }

    private fun firstAskCard(): Card? {
        val ask = asks.values
            .filter { it.state == UserAskState.PENDING }
            .minByOrNull { it.createdAtMs }
            ?: return null
        return askCard(ask)
    }

    private fun askCard(ask: PendingAsk): Card? {
        val index = ask.currentIndex.coerceIn(0, ask.questions.lastIndex.coerceAtLeast(0))
        val question = ask.questions.getOrNull(index) ?: return null
        val body = buildString {
            append(question.question)
            question.impact?.takeIf { it.isNotBlank() }?.let { append("\n\n").append(it) }
        }
        val actions = mutableListOf<Action>()
        when (question.type) {
            UserAskQuestionType.OPTIONS -> {
                val options = question.options.orEmpty()
                if (options.isEmpty()) {
                    // Free text cannot be typed in a non-focusable overlay
                    // without stealing the target app's input focus. This is
                    // an explicit user choice, never automatic.
                    actions += Action("打开 MiniPilot 回答", { sink?.openActivity("free-text") }, primary = true)
                } else {
                    options.forEachIndexed { i, option ->
                        val selected = i in ask.answers.getOrNull(index)?.selected.orEmpty()
                        val label = if (question.multiSelect && selected) "✓ ${option.label}" else option.label
                        val destructive = looksRefusing(option.label)
                        actions += Action(
                            label = label,
                            onClick = {
                                val current = UserAskCenter.asks.value[ask.requestId]?.answers?.getOrNull(index) ?: UserAskAnswer()
                                UserAskCenter.updateAnswer(ask.requestId, index, current.withOption(i, question))
                                if (!question.multiSelect) UserAskCenter.submitQuestion(ask.requestId, index)
                            },
                            primary = question.multiSelect && selected,
                            destructive = destructive && !question.multiSelect,
                        )
                    }
                    if (question.multiSelect) {
                        actions += Action(
                            "提交",
                            { UserAskCenter.submitQuestion(ask.requestId, index) },
                            primary = true,
                        )
                    }
                }
                if (index > 0) {
                    actions += Action("上一条", { UserAskCenter.goTo(ask.requestId, index - 1) })
                }
            }
            UserAskQuestionType.CONFIRM -> {
                actions += Action(
                    "不执行",
                    { UserAskCenter.confirm(ask.requestId, index, UserAskConfirmChoice.DENY) },
                    destructive = true,
                )
                actions += Action(
                    "允许",
                    { UserAskCenter.confirm(ask.requestId, index, UserAskConfirmChoice.APPROVE) },
                    primary = true,
                )
            }
        }
        val progress = when {
            ask.questions.size > 1 -> "第 ${index + 1}/${ask.questions.size} 个问题"
            ask.deferred -> "可以稍后回答"
            ask.expiresAtMs != null -> "等待回答"
            else -> null
        }
        return Card(
            id = "ask:${ask.requestId}",
            title = question.header?.takeIf { it.isNotBlank() } ?: "需要你的确认",
            body = body,
            actions = actions,
            footer = progress,
        )
    }

    private fun localCard(p: LocalCard): Card {
        val actions = p.options.map { (label, choiceId) ->
            Action(
                label = label,
                onClick = { p.onOption(choiceId) },
                primary = !looksRefusing(label),
                destructive = looksRefusing(label),
            )
        }
        return Card(
            id = "local:${p.id}",
            title = p.title,
            body = p.summary,
            actions = actions,
        )
    }

    private fun configCard(c: ConfigCard): Card {
        val items = c.change.items.joinToString("\n") { item ->
            "• ${item.displayName}: ${item.oldDisplay} → ${item.newDisplay}"
        }
        val body = listOfNotNull(c.change.caption?.takeIf { it.isNotBlank() }, items)
            .joinToString("\n\n")
        return Card(
            id = "config:${c.id}",
            title = "确认配置修改",
            body = body,
            actions = listOf(
                Action("拒绝", c.onReject, destructive = true),
                Action("应用全部", c.onApprove, primary = true),
            ),
        )
    }

    private fun looksRefusing(label: String): Boolean =
        label.contains("拒绝") || label.contains("取消") || label.contains("不执行") ||
            label.contains("reject", ignoreCase = true) ||
            label.contains("deny", ignoreCase = true) ||
            label.contains("cancel", ignoreCase = true)
}
