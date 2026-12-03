package com.openminis.app.ui.chat

import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-chat-mode-no-punctuation] 闲聊模式的正文去标点靠系统提示约束模型，
 * 不做渲染层后处理。这里锁住三件事：
 * 1) 提示词里确实有「不用标点 用空格断句」的规则；
 * 2) 这条后缀只在闲聊模式追加，助手模式不受影响；
 * 3) 规则文本自身不带标点——模型会照着提示词里的写法模仿。
 */
class ChatModePunctuationPromptTest {

    private val source by lazy { ProductionSources.read("ui/chat/ChatViewModel.kt") }

    /** `CHAT_MODE_PROMPT_SUFFIX = """` 到闭合 `"""` 之间的规则文本。 */
    private val suffix by lazy {
        val marker = "CHAT_MODE_PROMPT_SUFFIX = \"\"\""
        val start = source.indexOf(marker)
        assertTrue("找不到 CHAT_MODE_PROMPT_SUFFIX", start >= 0)
        val body = source.indexOf("\"\"\"", start + marker.length)
        assertTrue("CHAT_MODE_PROMPT_SUFFIX 没有闭合", body >= 0)
        source.substring(start, body)
    }

    @Test
    fun `chat suffix forbids punctuation and asks for single spaces`() {
        assertTrue("缺少「不要出现任何标点符号」", suffix.contains("不要出现任何标点符号"))
        assertTrue("缺少「必须只有一行 整段不换行」", suffix.contains("必须只有一行 整段不换行"))
        assertTrue("缺少「只用一个空格隔开」", suffix.contains("只用一个空格隔开"))
        assertTrue(
            "缺少标点类别清单",
            suffix.contains("句号 逗号 问号 感叹号 顿号 分号 冒号 引号 括号 破折号 省略号"),
        )
    }

    @Test
    fun `suffix is appended only in chat mode`() {
        // 声明 1 处 + 追加 1 处；多出来的引用意味着规则可能扩散到助手模式。
        assertEquals(
            "闲聊后缀应只在闲聊模式引用一次，不能全局追加",
            2,
            Regex("CHAT_MODE_PROMPT_SUFFIX").findAll(source).count(),
        )
        assertTrue(
            "闲聊后缀必须挂在 chatIsOn 分支上",
            source.contains("val systemNow = if (chatIsOn) {") &&
                source.contains("(loopSystemPrompt ?: \"\") + CHAT_MODE_PROMPT_SUFFIX"),
        )
    }

    @Test
    fun `rule text itself uses spaces instead of punctuation`() {
        val ruleLine = suffix.lines().firstOrNull { it.contains("不要出现任何标点符号") }
        assertTrue("找不到去标点规则行", ruleLine != null)
        for (ch in "，。？！、；：（）「」『』“”‘’《》—…·") {
            assertTrue("规则文本自身带了标点 '$ch'：$ruleLine", !ruleLine!!.contains(ch))
        }
    }
}
