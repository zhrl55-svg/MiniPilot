package com.openminis.app.proactive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class MorningDigestTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private fun at(h: Int, m: Int) = ZonedDateTime.of(2026, 12, 22, h, m, 0, 0, zone).toInstant().toEpochMilli()

    @Test
    fun `shouldRun only inside 08 to 11 window and once per day`() {
        assertFalse(MorningDigestPolicy.shouldRun(at(7, 59), zone, null, 0, true, false))
        assertTrue(MorningDigestPolicy.shouldRun(at(8, 0), zone, null, 0, true, false))
        assertTrue(MorningDigestPolicy.shouldRun(at(10, 59), zone, null, 0, true, false))
        assertFalse(MorningDigestPolicy.shouldRun(at(11, 0), zone, null, 0, true, false))
        assertFalse(MorningDigestPolicy.shouldRun(at(9, 0), zone, "2026-12-22", 0, true, false))
        assertTrue(MorningDigestPolicy.shouldRun(at(9, 0), zone, "2026-12-21", 0, true, false))
        assertFalse(MorningDigestPolicy.shouldRun(at(9, 0), zone, null, 3, true, false))
        assertFalse(MorningDigestPolicy.shouldRun(at(9, 0), zone, null, 0, false, false))
        assertFalse(MorningDigestPolicy.shouldRun(at(9, 0), zone, null, 0, true, true))
    }

    @Test
    fun `parser accepts fenced json, empty items, rejects garbage`() {
        val fenced = "```json\n{\"items\":[{\"title\":\"交电费\",\"detail\":\"今天截止\",\"source\":\"sms\"}]}\n```"
        assertEquals(listOf(DigestItem("交电费", "今天截止", "sms", "")), MorningDigestParser.parse(fenced))
        assertEquals(emptyList<DigestItem>(), MorningDigestParser.parse("{\"items\":[]}"))
        assertNull(MorningDigestParser.parse("not json at all"))
        assertNull(MorningDigestParser.parse("{\"other\":1}"))
        val noTitle = MorningDigestParser.parse("{\"items\":[{\"detail\":\"x\"},{\"title\":\"ok\"}]}")
        assertEquals(listOf(DigestItem("ok")), noTitle)
        val nullFields = MorningDigestParser.parse(
            "{\"items\":[{\"title\":null,\"detail\":null,\"source\":null,\"timeHint\":null}," +
                "{\"title\":\"ok\",\"detail\":null,\"source\":\"sms\",\"timeHint\":null}]}",
        )
        assertEquals(listOf(DigestItem("ok", "", "sms", "")), nullFields)
        val many = (1..12).joinToString(",") { "{\"title\":\"t$it\"}" }
        assertEquals(MorningDigestParser.MAX_ITEMS, MorningDigestParser.parse("{\"items\":[$many]}")!!.size)
    }

    @Test
    fun `format renders markdown and partsJson escapes quotes and newlines`() {
        val text = MorningDigestMessage.format(
            "12月22日",
            listOf(
                DigestItem("交电费", "今天截止", "sms"),
                DigestItem("牙医", "", "calendar"),
            ),
        )
        assertEquals(
            "### 早上好，今天值得留意的事（12月22日）\n\n" +
                "- **交电费**：今天截止（来源：短信）\n" +
                "- **牙医**（来源：日程）",
            text,
        )
        val json = MorningDigestMessage.partsJson("说\"你好\"\n第二行")
        assertEquals("""[{"type":"text","value":"说\"你好\"\n第二行"}]""", json)
    }

    @Test
    fun `prompt includes every source section`() {
        val inputs = DailyFeedInputs(
            events = listOf(CalendarEventInput(1, "牙医", at(9, 30), null, false, "诊所")),
            reminders = listOf(ReminderInput("r1", "交电费", null, at(15, 0), ReminderState.PENDING)),
            health = HealthInput(stepsYesterday = 5000, sleepLastNightMinutes = 440),
            topics = listOf(TopicFollowUpInput("t1", "tp1", "AI", "新模型发布", "摘要", null, at(7, 0), at(7, 0), null)),
        )
        val prompt = MorningDigestPrompt.user(
            sms = listOf(SmsInput(1, "10086", "话费余额不足", at(8, 2))),
            inputs = inputs,
            nowMs = at(8, 15),
            zone = zone,
        )
        assertTrue(prompt.contains("话费余额不足"))
        assertTrue(prompt.contains("牙医"))
        assertTrue(prompt.contains("交电费"))
        assertTrue(prompt.contains("5000"))
        assertTrue(prompt.contains("新模型发布"))
        assertTrue(MorningDigestPrompt.system().contains("items"))
        assertNotNull(MorningDigestPrompt.system())
    }
}
