package com.openminis.app.assistant.execution

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class MorningBriefComposerTest {
    private val now = LocalDateTime.of(2026, 12, 22, 8, 30) // 星期二

    private val brief = """
        {
          "weather": {"source": "open-meteo", "data": {"summary": "晴，5~12°C"}},
          "news": {
            "国内": [{"title": "国内一"}, {"title": "国内二"}],
            "国际": [{"title": "国际一"}],
            "财经": [{"title": "财经一"}, {"title": "财经二"}, {"title": "财经三"}]
          },
          "market": {
            "a_share": {"上证指数": "3672 +0.54%"},
            "us": ["纳斯达克 +0.8%"]
          }
        }
    """.trimIndent()

    @Test
    fun `compose includes date weather news market and reminders`() {
        val text = MorningBriefComposer.compose(brief, listOf("交电费：今天截止"), now)
        assertTrue(text.contains("12月22日 星期二"))
        assertTrue(text.contains("晴，5~12°C"))
        assertTrue(text.contains("国内一"))
        assertTrue(text.contains("国际一"))
        assertTrue(text.contains("财经三"))
        assertTrue(text.contains("上证指数"))
        assertTrue(text.contains("纳斯达克 +0.8%"))
        assertTrue(text.contains("交电费：今天截止"))
    }

    @Test
    fun `missing or broken brief degrades gracefully`() {
        val text = MorningBriefComposer.compose(null, listOf("牙医 09:30"), now)
        assertTrue(text.contains("12月22日 星期二"))
        assertTrue(text.contains("晨报资料暂时没取到"))
        assertTrue(text.contains("稍后再试一次"))
        assertTrue(text.contains("牙医 09:30"))
        val broken = MorningBriefComposer.compose("{not json", emptyList(), now)
        assertTrue(broken.contains("晨报资料暂时没取到"))
        assertFalse(broken.contains("提醒事项"))
    }

    @Test
    fun `wrong field types do not crash and are omitted`() {
        val odd = """{"weather": null, "news": "should be object", "market": {"a_share": 123}}"""
        val text = MorningBriefComposer.compose(odd, emptyList(), now)
        assertTrue(text.contains("12月22日 星期二"))
    }

    @Test
    fun `music starts only when nothing is playing`() {
        assertFalse(MorningBriefComposer.shouldStartMusic(isPlaying = true))
        assertTrue(MorningBriefComposer.shouldStartMusic(isPlaying = false))
    }

    @Test
    fun `compose formats the real prefetch schema`() {
        val real = """
            {
              "date": "2026-12-22",
              "weather": {"data": {"city": "张掖市", "temp": "-13.7", "humidity": "57%", "quality": "良", "type": "多云", "high": "高温 -2℃", "low": "低温 -12℃", "wind": "东南风2级"}, "source": "itboy"},
              "news": {
                "domestic": [{"title": "国内一"}, {"title": "国内二"}],
                "intl": [{"title": "国际一"}],
                "finance": [{"title": "财经一"}]
              },
              "market": {
                "a_share": {"s_sh000001": {"name": "上证指数", "price": "3624.2613", "chg": "4.5213", "pct": "0.12"}},
                "us": {"gb_dji": {"name": "道琼斯", "price": "49799.8281", "pct": "0.45", "time": "2026-12-22 05:44:04"}}
              }
            }
        """.trimIndent()
        val text = MorningBriefComposer.compose(real, emptyList(), now)
        assertTrue(text.contains("张掖市"))
        assertTrue(text.contains("多云"))
        assertTrue(text.contains("-13.7"))
        assertTrue(text.contains("国际一"))
        assertTrue(text.contains("上证指数"))
        assertTrue(text.contains("+0.12%"))
        assertFalse(text.contains("\"name\""))
        assertTrue(text.contains("道琼斯"))
        assertTrue(text.contains("+0.45%"))
    }

    @Test
    fun `json null fields never render as the literal word null`() {
        val withNulls = """
            {
              "weather": {"data": {"city": null, "type": null, "temp": null}},
              "news": {"domestic": [{"title": null}, {"title": "有效标题"}]},
              "market": {"a_share": {"s_sh000001": {"name": null, "price": "1"}}}
            }
        """.trimIndent()
        val text = MorningBriefComposer.compose(withNulls, emptyList(), now)
        assertTrue(text.contains("有效标题"))
        assertFalse(text.contains("null"))
    }

    @Test
    fun `only category ends carry sentence enders or newlines`() {
        val real = """
            {
              "weather": {"data": {"city": "张掖市", "temp": "-13.7", "quality": "良", "type": "多云", "high": "高温 -2℃", "low": "低温 -12℃", "wind": "东南风2级"}},
              "news": {
                "domestic": [{"title": "国内一"}, {"title": "国内二"}],
                "intl": [{"title": "国际一"}],
                "finance": [{"title": "财经一"}, {"title": "财经二"}, {"title": "财经三"}]
              },
              "market": {
                "a_share": {"s_sh000001": {"name": "上证指数", "price": "3624.2613", "chg": "4.5213", "pct": "0.12"}},
                "us": {"gb_dji": {"name": "道琼斯", "price": "49799.8281", "pct": "0.45", "time": "2026-12-22 05:44:04"}}
              }
            }
        """.trimIndent()
        val text = MorningBriefComposer.compose(real, listOf("交电费：今天截止", "牙医 09:30"), now)
        val sentences = com.openminis.app.speech.SpeechSentenceSplitter
            .extractCompleteSentences(StringBuilder(text), streaming = false)
        assertEquals(
            listOf(
                "早上好，今天是12月22日 星期二。",
                "天气：张掖市：多云，-13.7°C（高温 -2℃ / 低温 -12℃），东南风2级，空气良。",
                "今日提醒事项：交电费：今天截止；牙医 09:30。",
                "国内新闻：国内一；国内二。",
                "国际新闻：国际一。",
                "财经新闻：财经一；财经二；财经三。",
                "A股：上证指数 3624.26（+0.12%）。",
                "美股：道琼斯 49799.83（+0.45%）。",
            ),
            sentences,
        )
    }

    @Test
    fun `dynamic text sentence enders are neutralized inside categories`() {
        val tricky = """
            {
              "weather": {"data": {"city": "张掖市。", "type": "多云！", "temp": "-13.7", "wind": "北风\n3级"}},
              "news": {
                "domestic": [{"title": "标题一！"}, {"title": "U.S. 观察？"}],
                "intl": [{"title": "含换行\n标题"}],
                "finance": [{"title": "正常标题"}]
              },
              "market": {"a_share": {"s_sh000001": {"name": "上证指数。", "price": "3624.2613", "pct": "0.12"}}}
            }
        """.trimIndent()
        val text = MorningBriefComposer.compose(tricky, listOf("提醒一。内部句号！", "提醒二\n换行"), now)
        val sentences = com.openminis.app.speech.SpeechSentenceSplitter
            .extractCompleteSentences(StringBuilder(text), streaming = false)
        assertEquals(7, sentences.size)
        assertTrue(text.contains("3624.26"))
        assertTrue(text.contains("US 观察"))
    }

    @Test
    fun `reminder trailing periods are stripped so no sentence ender appears mid-category`() {
        val text = MorningBriefComposer.compose(null, listOf("交电费：今天截止。", "牙医 09:30。"), now)
        val sentences = com.openminis.app.speech.SpeechSentenceSplitter
            .extractCompleteSentences(StringBuilder(text), streaming = false)
        assertTrue(sentences.contains("今日提醒事项：交电费：今天截止；牙医 09:30。"))
        assertFalse(text.contains("。。"))
        assertFalse(text.contains("。；"))
    }

    @Test
    fun `reminders come before news so the 800 char speech cap keeps them`() {
        val title = "这是一个相当长的新闻标题用于把播报稿撑到八百字以上第"
        val manyNews = (1..6).joinToString(",") { "{\"title\":\"${title}${it}条超过三十字长度测试\"}" }
        val big = """
            {
              "weather": {"data": {"city": "张掖市", "type": "多云", "temp": "-13.7"}},
              "news": {"domestic": [$manyNews], "intl": [$manyNews], "finance": [$manyNews]},
              "market": {"a_share": {"a": {"name": "上证指数", "price": "3624.26", "pct": "0.12"}}}
            }
        """.trimIndent()
        val text = MorningBriefComposer.compose(big, listOf("重要提醒：交电费今天截止"), now)
        assertTrue(text.contains("今日提醒事项"))
        assertTrue(
            "reminders must precede news",
            text.indexOf("今日提醒事项") < text.indexOf("国内新闻"),
        )
        assertTrue(text.take(800).contains("重要提醒：交电费今天截止"))
    }

    @Test
    fun `morning brief volume target is 86 percent and idle music is light music genre`() {
        assertEquals(86, MorningBriefComposer.VOLUME_PERCENT)
        assertEquals("genre" to "轻音乐", MorningBriefComposer.musicRequest(isPlaying = false))
        assertEquals(null, MorningBriefComposer.musicRequest(isPlaying = true))
    }
}
