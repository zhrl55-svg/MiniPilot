package com.openminis.app.service

import com.openminis.app.agent.userask.PendingAsk
import com.openminis.app.agent.userask.UserAskQuestion
import com.openminis.app.agent.userask.UserAskQuestionType
import com.openminis.app.config.confirm.PendingConfigChange
import com.openminis.app.config.confirm.PendingConfigChangeItem
import com.openminis.app.config.ConfigRisk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class BackgroundApprovalOverlayTest {

    private lateinit var sink: RecordingSink

    @Before
    fun setUp() {
        sink = RecordingSink()
        BackgroundApprovalOverlay.sink = sink
    }

    @After
    fun tearDown() {
        BackgroundApprovalOverlay.sink = null
        BackgroundApprovalOverlay.resetForTest()
    }

    @Test
    fun `user ask card is offered only while app is backgrounded`() {
        val ask = ask("ask-1")
        BackgroundApprovalOverlay.onForegroundChanged(true)
        BackgroundApprovalOverlay.onAskChanged(ask, appForeground = true)
        assertNull(sink.current)

        BackgroundApprovalOverlay.onForegroundChanged(false)
        assertNotNullCard("ask-1")
    }

    @Test
    fun `user ask answer goes back through UserAskCenter without opening activity`() {
        val ask = ask("ask-2")
        BackgroundApprovalOverlay.onForegroundChanged(false)
        BackgroundApprovalOverlay.onAskChanged(ask, appForeground = false)
        val card = sink.current!!
        assertEquals(2, card.actions.size)
        card.actions[0].onClick()
        assertTrue(sink.activityOpens.isEmpty())
    }

    @Test
    fun `local action approval is offered in background and dismiss clears it`() {
        var confirmed: String? = null
        BackgroundApprovalOverlay.onForegroundChanged(false)
        BackgroundApprovalOverlay.onLocalApproval(
            id = "local-1",
            title = "发送消息",
            summary = "发给张三",
            options = listOf("取消" to null, "确认" to "yes"),
            onOption = { confirmed = it },
        )
        val card = sink.current!!
        assertEquals("发送消息", card.title)
        card.actions[1].onClick()
        assertEquals("yes", confirmed)
        BackgroundApprovalOverlay.onLocalApprovalCleared("local-1")
        assertNull(sink.current)
    }

    @Test
    fun `config confirmation is offered in background and answer uses gate callback`() {
        var approved = false
        BackgroundApprovalOverlay.onForegroundChanged(false)
        val change = PendingConfigChange(
            id = "cfg-1",
            caption = "debug.minisConfig.exec",
            items = listOf(
                PendingConfigChangeItem(displayName = "通知", path = "agentTools.userAsk.notifyInBackground", oldDisplay = "false", newDisplay = "true", verb = "set", risk = ConfigRisk.NORMAL),
            ),
        )
        BackgroundApprovalOverlay.onConfigPending(change, appForeground = false, onApprove = { approved = true }, onReject = { })
        val card = sink.current!!
        assertTrue(card.title.isNotBlank())
        card.actions.first { it.label.contains("应用") || it.label.contains("Allow") }.onClick()
        assertTrue(approved)
    }

    @Test
    fun `resolved ask and foreground transition dismiss overlay`() {
        BackgroundApprovalOverlay.onForegroundChanged(false)
        BackgroundApprovalOverlay.onAskChanged(ask("ask-3"), appForeground = false)
        assertNotNullCard("ask-3")
        BackgroundApprovalOverlay.onAskChanged(ask("ask-3").copy(state = com.openminis.app.agent.userask.UserAskState.ANSWERED), appForeground = false)
        assertNull(sink.current)

        BackgroundApprovalOverlay.onAskChanged(ask("ask-4"), appForeground = false)
        BackgroundApprovalOverlay.onForegroundChanged(true)
        assertNull(sink.current)
    }

    @Test
    fun `interrupt prompt shows regardless foreground and takes priority over local card`() {
        var stop = false
        var cont = false
        BackgroundApprovalOverlay.onForegroundChanged(true)
        BackgroundApprovalOverlay.onInterruptPrompt(
            id = "int-1",
            title = "检测到触摸",
            body = "是否停止当前任务？",
            onStop = { stop = true },
            onContinue = { cont = true },
        )
        val card = sink.current!!
        assertTrue(card.id.contains("interrupt:int-1"))
        assertEquals("停止任务", card.actions[0].label)
        assertEquals("继续任务", card.actions[1].label)
        assertTrue(card.actions[0].destructive)
        assertTrue(card.actions[1].primary)
        card.actions[0].onClick()
        assertTrue(stop)
        card.actions[1].onClick()
        assertTrue(cont)

        BackgroundApprovalOverlay.onForegroundChanged(false)
        BackgroundApprovalOverlay.onLocalApproval(
            id = "local-1",
            title = "发送消息",
            summary = "发给张三",
            options = listOf("取消" to null, "确认" to "yes"),
            onOption = { },
            appForeground = false,
        )
        assertTrue(sink.current!!.id.contains("interrupt:int-1"))
        BackgroundApprovalOverlay.onInterruptPromptCleared("int-1")
        assertTrue(sink.current!!.id.contains("local:local-1"))
        BackgroundApprovalOverlay.onInterruptPromptCleared("wrong-id")
        assertTrue(sink.current!!.id.contains("local:local-1"))
    }

    private fun assertNotNullCard(id: String) {
        val card = sink.current
        assertNotNull("expected overlay card for $id", card)
        assertTrue(card!!.id.contains(id))
    }

    private fun ask(id: String) = PendingAsk.create(
        requestId = id,
        sessionId = "session-1",
        toolCallId = "tool-1",
        questions = listOf(
            UserAskQuestion(
                type = UserAskQuestionType.OPTIONS,
                question = "是否允许？",
                header = "安全确认",
                options = listOf(com.openminis.app.agent.userask.UserAskOption("不执行"), com.openminis.app.agent.userask.UserAskOption("允许一次")),
            ),
        ),
        nowMs = 1L,
        timeoutMinutes = 1,
    )

    private class RecordingSink : BackgroundApprovalOverlay.Sink {
        var current: BackgroundApprovalOverlay.Card? = null
        val activityOpens = mutableListOf<String>()
        override fun show(card: BackgroundApprovalOverlay.Card) { current = card }
        override fun hide() { current = null }
        override fun openActivity(reason: String) { activityOpens += reason }
    }
}
