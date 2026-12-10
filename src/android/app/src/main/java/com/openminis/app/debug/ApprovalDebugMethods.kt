package com.openminis.app.debug

import android.content.Context
import com.openminis.app.agent.userask.PendingAsk
import com.openminis.app.agent.userask.UserAskCenter
import com.openminis.app.agent.userask.UserAskDismissReason
import com.openminis.app.agent.userask.UserAskOption
import com.openminis.app.agent.userask.UserAskQuestion
import com.openminis.app.agent.userask.UserAskQuestionType
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * [T-android-approval-overlay] DEV_TOOLS-only fixtures for the background
 * approval overlay. They register asks through the REAL [UserAskCenter], so
 * the card, its answer path and the resulting JSON are the production ones;
 * only the trigger is synthetic.
 */
internal object ApprovalDebugMethods {

    fun inject(context: Context, params: JSONObject): JSONObject {
        val title = params.optString("title", "后台审批测试").ifBlank { "后台审批测试" }
        val body = params.optString("body", "MiniPilot 在后台等待你确认。")
        val raw = params.optJSONArray("options") ?: JSONArray().apply {
            put("不执行")
            put("允许一次")
        }
        val options = buildList {
            for (i in 0 until raw.length()) {
                raw.optString(i).takeIf { it.isNotBlank() }?.let { add(UserAskOption(it)) }
            }
        }.ifEmpty {
            listOf(UserAskOption("不执行"), UserAskOption("允许一次"))
        }
        val sessionId = params.optString("sessionId", "debug-approval").ifBlank { "debug-approval" }
        val requestId = "debug-" + UUID.randomUUID()
        val ask = PendingAsk.create(
            requestId = requestId,
            sessionId = sessionId,
            toolCallId = requestId,
            questions = listOf(
                UserAskQuestion(
                    type = UserAskQuestionType.OPTIONS,
                    question = body,
                    header = title,
                    options = options,
                ),
            ),
            nowMs = System.currentTimeMillis(),
            timeoutMinutes = 5,
        )
        UserAskCenter.begin(ask, ownedByToolCall = false)
        return JSONObject().apply {
            put("requestId", requestId)
            put("sessionId", sessionId)
            put("options", raw)
        }
    }

    fun clear(params: JSONObject): JSONObject {
        val id = params.optString("requestId", "")
        if (id.isNotBlank()) UserAskCenter.dismiss(id, UserAskDismissReason.STOPPED)
        return JSONObject().put("dismissed", id)
    }
}
