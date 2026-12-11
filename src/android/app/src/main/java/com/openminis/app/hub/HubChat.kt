package com.openminis.app.hub

import android.content.Context
import android.content.Context.MODE_PRIVATE
import com.openminis.app.MinisApp
import com.openminis.app.debug.HeadlessChatRunner
import com.openminis.app.logging.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/**
 * [T-hub-message-push] The phone's half of the account-level chat channel.
 *
 * A `message` event is not a tool call: it arrives unsolicited, from a PC
 * that has no call in flight. The phone runs one ordinary agent turn in a
 * dedicated session and sends the answer back as another `message` event.
 *
 * Design constraints:
 *  - one turn at a time: the relay may deliver two messages back-to-back,
 *    and two ChatViewModels driving the same session would interleave;
 *  - the session id is persisted, so a process restart continues the same
 *    conversation instead of starting from an empty context;
 *  - `reply:false` means "do not answer" — it is how the PC stops a
 *    ping-pong loop between two agents;
 *  - an error is sent back explicitly. Silence would look like delivery.
 */
object HubChat {
    private const val TAG = "HubChat"
    private const val PREFS = "minis_hub_chat"
    private const val KEY_SESSION = "session_id"
    private const val KEY_TITLE = "WorkBuddy"
    private const val TURN_TIMEOUT_MS = 5 * 60 * 1000L
    private const val MAX_TEXT = 4000

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val turnLock = Mutex()

    /** Recent event ids, so a re-delivered frame cannot start a second turn. */
    private val seen = object : LinkedHashMap<String, Boolean>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean =
            size > 64
    }

    fun onIncoming(
        context: Context,
        fromId: String,
        fromName: String,
        body: JSONObject,
    ) {
        val text = body.optString("text", "").trim().take(MAX_TEXT)
        if (text.isEmpty()) {
            AppLogger.warning(TAG, "empty message from $fromName — ignored")
            return
        }
        val eventId = body.optString("id", "")
        synchronized(seen) {
            if (eventId.isNotEmpty() && seen.containsKey(eventId)) {
                AppLogger.info(TAG, "duplicate message $eventId — ignored")
                return
            }
            if (eventId.isNotEmpty()) seen[eventId] = true
        }
        val expectReply = body.optBoolean("reply", true)
        HubService.notifyMessage(context, fromName.ifBlank { "WorkBuddy" }, text)
        if (!expectReply) {
            AppLogger.info(TAG, "message $eventId is FYI (reply=false) — no turn")
            return
        }
        scope.launch {
            turnLock.withLock {
                runTurn(context.applicationContext, fromId, fromName, eventId, text, expectReply)
            }
        }
    }

    private suspend fun runTurn(
        context: Context,
        fromId: String,
        fromName: String,
        eventId: String,
        text: String,
        expectReply: Boolean,
    ) {
        val app = context as? MinisApp ?: run {
            AppLogger.error(TAG, "MinisApp unavailable — cannot run the hub turn")
            return
        }
        if (!app.subsystemsReady()) {
            reply(fromId, eventId, null, "MiniPilot 还在启动，稍后再试")
            return
        }
        val sessionId = try {
            ensureSession(app)
        } catch (t: Throwable) {
            AppLogger.error(TAG, "cannot ensure the hub session: ${t.message}")
            reply(fromId, eventId, null, "无法创建对话：${t.message}")
            return
        }
        AppLogger.info(TAG, "message from $fromName → session ${sessionId.take(8)} (${text.length} chars)")
        val promptText = "【WorkBuddy 私信】\n$text\n\n" +
            "这是来自电脑上 WorkBuddy 的直接消息。直接回复这条消息；" +
            "只有消息明确要求时才调用工具，不要为了确认消息而检查文件、会话或定时任务。"
        val result = try {
            HeadlessChatRunner.prompt(
                context = app,
                sessionId = sessionId,
                text = promptText,
                attachments = emptyList(),
                wait = true,
                timeoutMs = TURN_TIMEOUT_MS,
                turnHint = "The user message is a direct chat message from $fromName over the hub. " +
                    "Answer it as MiniPilot, concisely. Do not call tools just to acknowledge.",
            )
        } catch (t: Throwable) {
            AppLogger.error(TAG, "hub turn failed: ${t.message}")
            reply(fromId, eventId, null, "处理失败：${t.message}")
            return
        }
        val answer = result.responseText?.trim()
        AppLogger.info(TAG, "hub turn ${result.status} (${result.timedOut}) answer=${answer?.take(80)}")
        if (!expectReply) return
        if (answer.isNullOrBlank() || result.status == "Error" || result.status == "Rejected") {
            val why = when {
                result.status == "Timeout" -> "处理超时"
                result.status == "Rejected" -> "本轮被拒绝（${result.responseText ?: "no_provider"}）"
                answer.isNullOrBlank() -> "没有生成回复"
                else -> result.status
            }
            reply(fromId, eventId, null, why)
        } else {
            reply(fromId, eventId, answer, null)
        }
    }

    private suspend fun ensureSession(app: MinisApp): String {
        val prefs = app.getSharedPreferences(PREFS, MODE_PRIVATE)
        val saved = prefs.getString(KEY_SESSION, null)
        if (!saved.isNullOrBlank() && app.chatRepository.getSession(saved) != null) {
            return saved
        }
        val sid = HeadlessChatRunner.ensureSession(app, modelId = null)
        HeadlessChatRunner.applyModelOverride(app, sid, modelEntryId = null, modelGroupId = null)
        app.chatRepository.updateSessionTitle(sid, KEY_TITLE)
        prefs.edit().putString(KEY_SESSION, sid).apply()
        AppLogger.info(TAG, "created hub session ${sid.take(8)}")
        return sid
    }

    private fun reply(to: String, replyTo: String, text: String?, error: String?) {
        val body = JSONObject()
            .put("stage", "message")
            .put("id", "m-${System.currentTimeMillis()}")
            .put("reply", false)
            .put("text", text ?: "")
        if (replyTo.isNotEmpty()) body.put("reply_to", replyTo)
        if (!error.isNullOrBlank()) body.put("error", error)
        val ok = Hub.sendEvent(to, body)
        if (!ok) AppLogger.warning(TAG, "reply to $to was not delivered (link down)")
    }
}
