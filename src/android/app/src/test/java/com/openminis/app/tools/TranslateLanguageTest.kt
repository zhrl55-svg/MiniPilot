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
    fun `natural spoken commands set the target`() {
        // [T-voice-translate-natural] 真实口语（真机实测过的原句）。
        assertEquals("en", TranslateLanguage.parseTarget("你能说把这句话翻译成英语吗"))
        assertEquals("en", TranslateLanguage.parseTarget("现在我说你能可以译成英文吗"))
        assertEquals("ja", TranslateLanguage.parseTarget("翻成日语"))
        assertEquals("ja", TranslateLanguage.parseTarget("翻译成日语"))
        assertEquals("en", TranslateLanguage.parseTarget("切成英文"))
        assertEquals("ja", TranslateLanguage.parseTarget("我要听日语"))
        assertEquals("ja", TranslateLanguage.parseTarget("switch to japanese"))
    }

    @Test
    fun `content requests are not language commands`() {
        // [T-voice-translate-ab] 「把这句话/把这段话」是想翻内容，不是设置。
        assertNull(TranslateLanguage.parseTarget("把这段话翻译成日语"))
        assertNull(TranslateLanguage.parseTarget("请把这段话翻译成日语"))
        assertNull(TranslateLanguage.parseTarget("帮我把这句话翻译成英语"))
        assertNull(TranslateLanguage.parseTarget("把这段话翻译成日语吧"))
        assertNull(TranslateLanguage.parseTarget("能帮我把这句话翻译成日语吗"))
    }

    @Test
    fun `explicit setting commands still switch`() {
        assertEquals("ja", TranslateLanguage.parseTarget("翻成日语"))
        assertEquals("ja", TranslateLanguage.parseTarget("翻译成日语"))
        assertEquals("ja", TranslateLanguage.parseTarget("切换成日语"))
        assertEquals("en", TranslateLanguage.parseTarget("改成英语"))
        assertEquals("ja", TranslateLanguage.parseTarget("用日语说"))
        assertEquals("en", TranslateLanguage.parseTarget("我要听英语"))
        assertEquals("en", TranslateLanguage.parseTarget("换成英文"))
        assertEquals("zh-CN", TranslateLanguage.parseTarget("设为中文"))
        assertEquals("ja", TranslateLanguage.parseTarget("switch to japanese"))
    }

    @Test
    fun `speech-form requests still switch`() {
        // [T-voice-translate-ab] 真机实测的两句：要求助手改用某语言。
        assertEquals("en", TranslateLanguage.parseTarget("你能说把这句话翻译成英语吗"))
        assertEquals("en", TranslateLanguage.parseTarget("现在我说你能可以译成英文吗"))
    }

    @Test
    fun `please-speak and want-to-speak stay content consistently`() {
        // 两句都没有设置动词、也不是「我要听」，结论一致：按内容处理。
        assertNull(TranslateLanguage.parseTarget("请说日语"))
        assertNull(TranslateLanguage.parseTarget("我想说日语"))
    }

    @Test
    fun `questions about translation stay content`() {
        // [T-voice-translate-natural] 问「意思/区别/会不会」的不是设置口令。
        assertNull(TranslateLanguage.parseTarget("把这段话翻译成日语的意思是什么"))
        assertNull(TranslateLanguage.parseTarget("翻译成日语和翻译成英文有什么区别"))
        assertNull(TranslateLanguage.parseTarget("我说的话会被翻译成日语吗"))
    }

    @Test
    fun `translation mode gets its own longer listen window`() {
        // [T-voice-translate-window] 翻译模式念完后继续聆听的时间更长，
        // 且是设置项；其他模式仍用普通休眠窗口。
        assertEquals(30_000L, com.openminis.app.speech.wake.WakeWordSettings.listenWindowMs(true, 8_000L, 30_000L))
        assertEquals(8_000L, com.openminis.app.speech.wake.WakeWordSettings.listenWindowMs(false, 8_000L, 30_000L))
        assertTrue(
            com.openminis.app.speech.wake.WakeWordSettings.DEFAULT_TRANSLATE_LISTEN_WINDOW_MS >
                com.openminis.app.speech.wake.WakeWordSettings.DEFAULT_VOICE_SLEEP_WINDOW_MS,
        )
        val wake = ProductionSources.read("speech/wake/WakeWordService.kt")
        assertTrue("服务按模式选窗口", wake.contains("WakeWordSettings.listenWindowMs("))
        assertTrue("翻译窗口来自设置", wake.contains("translateListenWindowMs"))
    }

    @Test
    fun `translation bubbles reach an open chat immediately`() {
        // [T-voice-translate] UI 只在打开/发送时重载消息，不观察 messages 表；
        // 写库后必须推给仍然活着的 ChatViewModel，否则窗口里看不到。
        val wake = ProductionSources.read("speech/wake/WakeWordService.kt")
        assertTrue(wake.contains("appendExternalDisplayMessage"))
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        assertTrue(vm.contains("fun appendExternalDisplayMessage("))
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
