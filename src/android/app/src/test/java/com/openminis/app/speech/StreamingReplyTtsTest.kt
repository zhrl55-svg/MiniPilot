package com.openminis.app.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-android-tts-stream-replies] 长回复流式朗读的时序与可打断语义。
 *
 * 真机需求：第一句一生成就开始念，不等整段回复到手。分句器本身已有
 * 数字/代码块回归（见 SpeechSentenceSplitterTest），这里验证的是把
 * SSE delta 逐块喂进 ReadAloudPlayer.appendText 时的**时序**：
 * 每来一块就尝试切句，凑够一句立即交付，不缓冲到流尾。
 */
class StreamingReplyTtsTest {

    /** 模拟 appendText 的缓冲：逐 delta 喂，返回每次新切出的句子。 */
    private fun feed(deltas: List<String>): List<Pair<Int, String>> {
        val buffer = StringBuilder()
        val spoken = mutableListOf<Pair<Int, String>>()
        deltas.forEachIndexed { index, delta ->
            buffer.append(delta)
            for (s in SpeechSentenceSplitter.extractCompleteSentences(buffer)) {
                spoken += (index + 1) to s
            }
        }
        return spoken
    }

    @Test
    fun `first sentence is spoken before the whole reply arrives`() {
        // 模拟 5 句、逐块到达的长回复
        val deltas = listOf(
            "第一句已经生成。",          // delta 1
            "第二句还在后面。",          // delta 2
            "第三句继续生成。",          // delta 3
            "第四句也来了。",            // delta 4
            "第五句收尾。",              // delta 5
        )
        val spoken = feed(deltas)
        // 第一句在第 1 块就切出，远早于整段（第 5 块）完成
        assertEquals(1, spoken.first().first)
        assertEquals("第一句已经生成。", spoken.first().second)
        assertEquals(5, spoken.size)
        assertTrue("最后一句也要在流内切出", spoken.last().first <= 5)
    }

    @Test
    fun `no sentence is spoken before the first terminator arrives`() {
        val spoken = feed(listOf("第一句还没说完", "继续说", "终于完了。"))
        assertEquals(1, spoken.size)
        assertEquals(3, spoken.first().first)
    }

    @Test
    fun `decimal in a streamed delta is not split across chunks`() {
        // 数字保护在流式下同样成立：3.14 跨两块到达不能切成 3. + 14
        val spoken = feed(listOf("价格是 3.", "14 元。"))
        assertEquals(1, spoken.size)
        assertEquals("价格是 3.14 元。", spoken.first().second)
    }

    @Test
    fun `stop drops the buffer so queued sentences do not continue`() {
        // 模拟用户在朗读中途停止：清空缓冲后重新喂，旧句子不再出现
        val buffer = StringBuilder()
        buffer.append("第一句。第二句。")
        val before = SpeechSentenceSplitter.extractCompleteSentences(buffer).toList()
        assertEquals(2, before.size)

        buffer.setLength(0) // stop()
        buffer.append("新的回复。")
        val after = SpeechSentenceSplitter.extractCompleteSentences(buffer).toList()
        assertEquals(listOf("新的回复。"), after)
        assertTrue("旧句不能残留", after.none { it.contains("第二句") })
    }

    @Test
    fun `flush at stream end speaks the untangled tail`() {
        val buffer = StringBuilder("最后一句没有句号")
        val streaming = SpeechSentenceSplitter.extractCompleteSentences(buffer)
        assertTrue("流式下无终结符不切", streaming.isEmpty())
        // 与 ReadAloudPlayer.flush() 一致：先用终止模式抽完整句，剩下的
        // buffer 作为 tail 单独 enqueue。
        val complete = SpeechSentenceSplitter.extractCompleteSentences(buffer, streaming = false)
        val tail = buffer.toString().trim()
        assertTrue("无终结符时完整句为空", complete.isEmpty())
        assertEquals("最后一句没有句号", tail)
    }
}
