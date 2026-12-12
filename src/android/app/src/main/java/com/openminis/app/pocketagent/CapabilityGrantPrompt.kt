package com.openminis.app.pocketagent

import com.openminis.app.ui.chat.LocalActionApprovalCenter
import com.openminis.app.ui.chat.LocalActionConfirmation
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 「这一次允许吗」——按次授权。
 *
 * 在这之前，写能力要被放行只有一个办法：先用调试 RPC 把常驻写开关打开，
 * 再去请求。也就是说，真正决定「能不能改目标站点」的不是用户的回答，而是
 * 一个后台的、带白名单的开关。那条路对用户根本不可达。
 *
 * 这里把授权还给它该在的地方：用户当场点的那一下。
 *
 * - 授权是**一次性**的：只对本次调用的 contract/capability 生效，不落盘、
 *   不记忆、不延长。
 * - 答案缺失（超时）、拒绝、异常，全部按拒绝处理：页面零动作。
 * - 这不是把写开关架空：常驻开关仍是「今天别问我」的便捷路径，而这里
 *   只补上「没有常驻放行时，用户当场能不能同意」这一条。
 */
internal object CapabilityGrantPrompt {

    /** 用户看清金额与撤销方式所需的时间；到点按拒绝。 */
    const val TIMEOUT_MS = 90_000L

    data class Request(
        val contractId: String,
        val capability: String,
        val actionType: String,
        val title: String,
        val summary: String,
        val undoDescription: String?,
        val reversible: Boolean,
        val sessionId: String?,
    )

    suspend fun ask(request: Request): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        val id = UUID.randomUUID().toString()
        val detail = buildString {
            append(request.contractId).append('/').append(request.capability)
            append('\n').append(request.actionType)
            request.undoDescription?.takeIf { it.isNotBlank() }?.let {
                append("\n撤销：").append(it)
            }
            append("\n只允许这一次；不会记住，也不影响下次。")
        }
        val action = LocalActionConfirmation(
            id = id,
            title = request.title,
            summary = request.summary,
            detail = detail,
            capability = request.capability,
            action = request.actionType,
            destructive = !request.reversible,
            timeoutSeconds = (TIMEOUT_MS / 1000L).toInt(),
        )
        withContext(Dispatchers.Main) {
            LocalActionApprovalCenter.register(
                LocalActionApprovalCenter.Pending(
                    sessionId = request.sessionId ?: "local",
                    action = action,
                    confirm = { deferred.complete(true) },
                    cancel = { deferred.complete(false) },
                ),
            )
        }
        val answer = try {
            withTimeoutOrNull(TIMEOUT_MS) { deferred.await() }
        } finally {
            LocalActionApprovalCenter.clear(id)
        }
        return answer == true
    }
}
