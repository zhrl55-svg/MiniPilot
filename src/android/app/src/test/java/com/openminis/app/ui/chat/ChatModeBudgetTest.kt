package com.openminis.app.ui.chat

import com.openminis.app.ProductionSources
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-chat-mode-budget] 闲聊模式不能因为 token/历史窗口太小而「几轮就断片」。
 *
 * 输出上限 800 会在模型想多说两句时硬截断；历史 6 条只够三轮，用户一句
 * 「刚才说的那个」就接不上。本测试锁住放宽后的值，防止回归。
 */
class ChatModeBudgetTest {

    private val source by lazy { ProductionSources.read("ui/chat/ChatViewModel.kt") }

    @Test
    fun `chat mode output budget is at least 4096`() {
        val m = Regex("""CHAT_MODE_MAX_TOKENS\s*=\s*(\d+)""").find(source)
        assertTrue("找不到 CHAT_MODE_MAX_TOKENS", m != null)
        val value = m!!.groupValues[1].toInt()
        assertTrue("闲聊输出上限 $value 太小，几句话就会被截断", value >= 4096)
    }

    @Test
    fun `chat mode history keeps at least eight exchanges`() {
        val m = Regex("""CHAT_MODE_HISTORY_MESSAGES\s*=\s*(\d+)""").find(source)
        assertTrue("找不到 CHAT_MODE_HISTORY_MESSAGES", m != null)
        val value = m!!.groupValues[1].toInt()
        assertTrue("闲聊历史 $value 条太少，几轮就断片", value >= 16)
    }
}
