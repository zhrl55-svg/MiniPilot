package com.openminis.app.tools

import com.openminis.app.ProductionSources
import com.openminis.app.data.TranslateTargetStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** [T-translate-text-path] 文本路径的翻译计划：方向判定、气泡文案、不做口令解析。 */
class TranslateTextTurnTest {

    @After
    fun resetStore() {
        TranslateTargetStore.reset()
    }

    @Test
    fun `auto mode flips direction by script`() {
        val en = TranslateTextTurn.plan("hello how are you", TranslateLanguage.AUTO)
        assertEquals("zh-CN", en.target)
        assertEquals("原文（英文）：hello how are you", en.userText)
        assertTrue(en.assistantPrefix.contains("中文"))

        val zh = TranslateTextTurn.plan("你好世界", TranslateLanguage.AUTO)
        assertEquals("en", zh.target)
        assertEquals("原文（中文）：你好世界", zh.userText)
        assertTrue(zh.assistantPrefix.contains("英语"))
    }

    @Test
    fun `explicit session target is used as-is`() {
        val plan = TranslateTextTurn.plan("hello", "ja")
        assertEquals("ja", plan.target)
        assertEquals("译文（日语）：", plan.assistantPrefix)
        assertEquals("译文（日语）：こんにちは", plan.assistantText("こんにちは"))
    }

    @Test
    fun `text body is never parsed as a language command`() {
        // 正文是内容，不是「翻成…」口令：显式目标语言保持不变，原文完整保留。
        val plan = TranslateTextTurn.plan("帮我把这句话翻成英文", "ja")
        assertEquals("ja", plan.target)
        assertEquals("原文（中文）：帮我把这句话翻成英文", plan.userText)

        // auto 模式下同一句仍按字形判方向（中文→英文），而不是被解析成
        // 「切成英文」口令后丢掉正文。
        val auto = TranslateTextTurn.plan("翻成英文", TranslateLanguage.AUTO)
        assertEquals("en", auto.target)
        assertEquals("原文（中文）：翻成英文", auto.userText)
    }

    @Test
    fun `target store is shared and resets to automatic`() {
        TranslateTargetStore.reset()
        assertEquals(TranslateLanguage.AUTO, TranslateTargetStore.current())
        TranslateTargetStore.set("ja")
        assertEquals("ja", TranslateTargetStore.current())
        TranslateTargetStore.reset()
        assertEquals(TranslateLanguage.AUTO, TranslateTargetStore.current())
    }

    /**
     * [T-translate-text-path] 两条路径都必须写 displayOnly 标记，历史重建
     * 必须跳过它——否则重载/重试/压缩后译文会混进模型上下文。
     */
    @Test
    fun `display-only rows stay out of rebuilt history`() {
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        assertTrue(vm.contains("obj.optBoolean(\"displayOnly\", false)"))
        assertTrue(vm.contains("\"displayOnly\":true"))

        val wake = ProductionSources.read("speech/wake/WakeWordService.kt")
        assertTrue(wake.contains("\"displayOnly\":true"))
    }
}
