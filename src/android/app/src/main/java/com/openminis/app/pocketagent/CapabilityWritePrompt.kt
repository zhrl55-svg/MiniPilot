package com.openminis.app.pocketagent

import com.openminis.app.ui.chat.LocalActionApprovalCenter
import com.openminis.app.ui.chat.LocalActionConfirmation
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One L2 write confirmation. The runtime owns the decision (surface gate,
 * write switch, authorization); this is only the user-facing question.
 *
 * The contract's `undo.description` is carried verbatim into the card so the
 * person sees how to take the action back BEFORE approving it.
 */
internal data class CapabilityWriteConfirmation(
    val contractId: String,
    val capability: String,
    val actionType: String,
    val title: String,
    val summary: String,
    val detail: String,
    val undoDescription: String?,
    val reversible: Boolean,
    val sessionId: String?,
)

/**
 * Production implementation of the runtime's write-confirmation seam.
 *
 * It reuses the process-wide [LocalActionApprovalCenter] banner, so the card
 * is visible from any screen (and as a notification in the background) and
 * there is no second approval mechanism. A missing answer (timeout) is a
 * denial: the page is not touched.
 */
internal object CapabilityWritePrompt {

    const val TIMEOUT_MS = 60_000L

    suspend fun confirm(request: CapabilityWriteConfirmation): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        val id = UUID.randomUUID().toString()
        val action = LocalActionConfirmation(
            id = id,
            title = request.title,
            summary = request.summary,
            detail = buildString {
                append(request.contractId).append('/').append(request.capability)
                append('\n').append(request.actionType)
                if (request.detail.isNotBlank()) append('\n').append(request.detail)
                request.undoDescription?.takeIf { it.isNotBlank() }?.let {
                    append("\n撤销：").append(it)
                }
            },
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
        val result = try {
            withTimeoutOrNull(TIMEOUT_MS) { deferred.await() }
        } finally {
            LocalActionApprovalCenter.clear(id)
        }
        return result == true
    }
}
