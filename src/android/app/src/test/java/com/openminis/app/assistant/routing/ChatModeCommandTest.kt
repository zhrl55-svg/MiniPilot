package com.openminis.app.assistant.routing

import com.openminis.app.ProductionSources
import com.openminis.app.data.model.ChatMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-android-chat-mode] 口令只认整句：语音转写常带语气词和标点，但
 * 普通句子里顺口提到的「聊聊」不能被当成切换指令。
 *
 * [T-chat-mode-anywhere] 两个方向都要在「任意模式」下可达：助手说一句
 * 想聊天的话切过去，闲聊说一句想干活的话切回来；自然说法由
 * switch_mode 工具兜底。
 */
class ChatModeCommandTest {

    @Test
    fun `whole sentence switches to chat`() {
        assertEquals(ChatMode.CHAT, ChatModeCommand.parse("进入闲聊"))
        assertEquals(ChatMode.CHAT, ChatModeCommand.parse("进入闲聊吧。"))
        assertEquals(ChatMode.CHAT, ChatModeCommand.parse(" 随便聊聊啊"))
        assertEquals(ChatMode.CHAT, ChatModeCommand.parse("陪我聊一会儿～"))
    }

    @Test
    fun `whole sentence switches back to assistant`() {
        assertEquals(ChatMode.ASSISTANT, ChatModeCommand.parse("切回助手"))
        assertEquals(ChatMode.ASSISTANT, ChatModeCommand.parse("退出闲聊吧"))
        assertEquals(ChatMode.ASSISTANT, ChatModeCommand.parse("回到助手！"))
    }

    @Test
    fun `natural phrasings switch to chat`() {
        assertEquals(ChatMode.CHAT, ChatModeCommand.parse("咱们聊聊吧"))
        assertEquals(ChatMode.CHAT, ChatModeCommand.parse("聊聊天"))
        assertEquals(ChatMode.CHAT, ChatModeCommand.parse("陪我聊天～"))
        assertEquals(ChatMode.CHAT, ChatModeCommand.parse("闲聊一会儿"))
    }

    @Test
    fun `natural phrasings switch back to assistant`() {
        assertEquals(ChatMode.ASSISTANT, ChatModeCommand.parse("不聊了"))
        assertEquals(ChatMode.ASSISTANT, ChatModeCommand.parse("开始干活！"))
        assertEquals(ChatMode.ASSISTANT, ChatModeCommand.parse("帮我干活"))
        assertEquals(ChatMode.ASSISTANT, ChatModeCommand.parse("干正事"))
    }

    @Test
    fun `ordinary conversation is not a command`() {
        assertNull(ChatModeCommand.parse("今天天气怎么样"))
        assertNull(ChatModeCommand.parse("我们进入闲聊模式吧，聊聊天气"))
        assertNull(ChatModeCommand.parse("帮我查一下服务器日志"))
        assertNull(ChatModeCommand.parse(""))
        assertNull(ChatModeCommand.parse("   "))
    }

    @Test
    fun `translation mode has exact entry and exit phrases`() {
        assertEquals(ChatMode.TRANSLATE, ChatModeCommand.parse("进入翻译模式"))
        assertEquals(ChatMode.TRANSLATE, ChatModeCommand.parse("翻译模式"))
        assertEquals(ChatMode.TRANSLATE, ChatModeCommand.parse("切换到翻译"))
        assertEquals(ChatMode.ASSISTANT, ChatModeCommand.parse("退出翻译"))
        assertEquals(ChatMode.ASSISTANT, ChatModeCommand.parse("stop translation"))
        assertNull(ChatModeCommand.parse("翻译一下这句话"))
    }

    @Test
    fun `switch_mode tool exists and is exposed in chat mode`() {
        // [T-chat-mode-anywhere] The model-side fallback the docs referenced
        // has to actually exist, and chat mode must keep it in its whitelist —
        // otherwise "stop chatting, do X" can never leave chat mode.
        val tools = ProductionSources.read("tools/AgentTools.kt")
        assertTrue("switch_mode 工具定义缺失", tools.contains("fun switchModeDefinition()"))
        assertTrue("switch_mode 必须加入闲聊白名单", tools.contains("switch_mode"))
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        assertTrue("闲聊白名单必须包含 switch_mode", vm.contains("\"switch_mode\""))
        assertTrue("执行层必须有 switch_mode 分支", vm.contains("\"switch_mode\" -> executeSwitchModeTool"))
    }
}
