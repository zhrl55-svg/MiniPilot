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
        val text = MorningBriefComposer.compose(null, listOf("牙医 09:30"), now, beforePrefetch = true)
        assertTrue(text.contains("12月22日 星期二"))
        assertTrue(text.contains("晨报资料还没准备好"))
        assertTrue(text.contains("07:30"))
        assertTrue(text.contains("牙医 09:30"))
        val broken = MorningBriefComposer.compose("{not json", emptyList(), now)
        assertTrue(broken.contains("晨报资料还没准备好"))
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
}
