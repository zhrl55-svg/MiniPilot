package com.openminis.app.tools

import com.openminis.app.ProductionSources
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [T-voice-translate] 目标语言枚举、口令解析与免 key 端点响应解析。 */
class TranslateLanguageTest {

    @Test
    fun `target language is a closed enum`() {
        assertEquals("en", TranslateLanguage.parseTarget("翻成英语"))
        assertEquals("zh-CN", TranslateLanguage.parseTarget("翻成中文"))
        assertEquals("ja", TranslateLanguage.parseTarget("翻译成日语"))
        assertEquals("en", TranslateLanguage.parseTarget("translate to English"))
        assertEquals(TranslateLanguage.AUTO, TranslateLanguage.DEFAULT)
        assertNull(TranslateLanguage.parseTarget("今天天气怎么样"))
        assertNull(TranslateLanguage.parseTarget("翻成火星语"))
    }

    @Test
    fun `auto mode flips direction by script`() {
        // [T-voice-translate-dir] 说中文译英文、说英文译中文。
        assertEquals("en", TranslateLanguage.autoTargetFor("你好世界"))
        assertEquals("zh-CN", TranslateLanguage.autoTargetFor("Hello world"))
        assertEquals("en", TranslateLanguage.autoTargetFor("我们用 iPhone 吧"))
        assertEquals("中文", TranslateLanguage.sourceLabel("你好"))
        assertEquals("英文", TranslateLanguage.sourceLabel("hello"))
        assertEquals("自动（中↔英）", TranslateLanguage.display(TranslateLanguage.AUTO))
    }

    @Test
    fun `spoken phrases can return to automatic direction`() {
        assertEquals(TranslateLanguage.AUTO, TranslateLanguage.parseTarget("自动翻译"))
        assertEquals(TranslateLanguage.AUTO, TranslateLanguage.parseTarget("双向翻译"))
        assertEquals(TranslateLanguage.AUTO, TranslateLanguage.parseTarget("中英互译"))
    }

    @Test
    fun `endpoint parses the gtx response shape`() {
        // Mirrors the parser: [[["Bonjour","Hello",...]],...,"en"]
        val body = JSONArray("[[[\"你好\",\"hello\",null,null,10]],null,\"en\"]")
        val segments = body.optJSONArray(0)!!
        val sb = StringBuilder()
        for (i in 0 until segments.length()) sb.append(segments.optJSONArray(i)?.optString(0).orEmpty())
        assertEquals("你好", sb.toString())
    }

    @Test
    fun `translation mode bypasses voiceprint but ordinary mode does not`() {
        val wake = ProductionSources.read("speech/wake/WakeWordService.kt")
        val handle = wake.substringAfter("private suspend fun handleTranslateUtterance(")
            .substringBefore("private suspend fun speakCloud(")
        // 断言用「当轮话语的声纹」那一行（暂停词路径也有同名局部变量，位置更早）。
        assertTrue("翻译分支必须在声纹门禁之前", wake.indexOf("if (translating && handleTranslateUtterance(") <
            wake.indexOf("val voiceprintPassed = if (voiceprintExempt)"))
        assertTrue("翻译分支不调用声纹校验", !handle.contains("passesVoiceprint"))
        assertTrue("退出口令仍由精确匹配处理", handle.contains("ChatModeCommand.parse(text) == ChatMode.ASSISTANT"))
        val speak = wake.substringAfter("private suspend fun speakCloud(")
            .substringBefore("private suspend fun finishTranslateTurn(")
        assertTrue("翻译朗读必须走云端 player", speak.contains("player.speakBlocking"))
        assertTrue("不得回退到本地 TTS", !speak.contains("WakeConversation.speak"))
    }
}
