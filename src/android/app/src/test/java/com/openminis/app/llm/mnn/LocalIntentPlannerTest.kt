package com.openminis.app.llm.mnn

import com.openminis.app.llm.mnn.LocalIntentPlanner.LowConfidenceDraft
import com.openminis.app.llm.mnn.LocalIntentPlanner.LowConfidenceReason
import com.openminis.app.llm.mnn.LocalIntentPlanner.ParseOutcome
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [m-20270101-002] 任务 B：低置信三类的区分 + 初稿提示的措辞。
 *
 * 覆盖：
 * - parseArgs 对「输出不是完整 JSON」「参数值不在用户原话里」两类的区分
 *   （第三类「缺必填参数」在 extractArgs 里，需要真模型，见 PC 侧验收）。
 * - lowConfidenceHint：初稿明确标注未校验、不可直接执行，且要求云端按
 *   用户原话重新推导参数、丢弃初稿里的占位值。
 */
class LocalIntentPlannerTest {

    private val planner = LocalIntentPlanner()

    private fun failed(raw: String, slots: List<String>, userText: String): LowConfidenceReason {
        val outcome = planner.parseArgs(raw, slots, userText)
        return (outcome as? ParseOutcome.Failed)?.reason
            ?: error("expected Failed, got $outcome for raw=$raw")
    }

    @Test
    fun `no braces is not json`() {
        assertEquals(
            LowConfidenceReason.NOT_JSON,
            failed("我觉得应该这样", listOf("path"), "读一下 /tmp/notes.md"),
        )
    }

    @Test
    fun `unclosed braces is not json`() {
        assertEquals(
            LowConfidenceReason.NOT_JSON,
            failed("""{"path": "/tmp/a.txt"""", listOf("path"), "读一下 /tmp/a.txt"),
        )
    }

    @Test
    fun `malformed json is not json`() {
        assertEquals(
            LowConfidenceReason.NOT_JSON,
            failed("""{"path": }""", listOf("path"), "读一下 /tmp/a.txt"),
        )
    }

    @Test
    fun `parsed but no requested slot is not json`() {
        assertEquals(
            LowConfidenceReason.NOT_JSON,
            failed("""{"foo": 1}""", listOf("path"), "读一下 /tmp/notes.md"),
        )
    }

    @Test
    fun `verbatim value not in utterance is value-not-in-utterance`() {
        assertEquals(
            LowConfidenceReason.VALUE_NOT_IN_UTTERANCE,
            failed(
                """{"path": "/etc/passwd"}""",
                listOf("path"),
                "读一下 /tmp/notes.md",
            ),
        )
    }

    @Test
    fun `subsequence value not in utterance is value-not-in-utterance`() {
        assertEquals(
            LowConfidenceReason.VALUE_NOT_IN_UTTERANCE,
            failed(
                """{"query": "家乐福"}""",
                listOf("query"),
                "附近有超市吗",
            ),
        )
    }

    @Test
    fun `verbatim value from utterance parses`() {
        val outcome = planner.parseArgs(
            """{"path": "/tmp/notes.md"}""",
            listOf("path"),
            "读一下 /tmp/notes.md",
        )
        val args = (outcome as? ParseOutcome.Ok)?.args
            ?: error("expected Ok, got $outcome")
        assertEquals("/tmp/notes.md", args.optString("path"))
    }

    @Test
    fun `subsequence query from utterance parses`() {
        val outcome = planner.parseArgs(
            """{"query": "超市"}""",
            listOf("query"),
            "附近有超市吗",
        )
        val args = (outcome as? ParseOutcome.Ok)?.args
            ?: error("expected Ok, got $outcome")
        assertEquals("超市", args.optString("query"))
    }

    @Test
    fun `low confidence hint marks draft unverifiable and forbids copying`() {
        val draft = LowConfidenceDraft(
            tool = "file_write",
            draftArgs = JSONObject().put("path", "/tmp/a.txt"),
            reason = LowConfidenceReason.MISSING_REQUIRED,
            missing = listOf("content"),
            raw = """{"path": "/tmp/a.txt"}""",
        )
        val hint = AssistantFastPath.lowConfidenceHint(null, draft, "把 hello 写入 /tmp/a.txt")
        assertTrue("hint names the tool", hint.contains("file_write"))
        assertTrue("hint names the missing slot", hint.contains("content"))
        assertTrue("hint carries the draft", hint.contains("/tmp/a.txt"))
        assertTrue("hint marks the draft unverified", hint.contains("不可直接执行"))
        assertTrue("hint forbids copying draft values", hint.contains("不要直接采用初稿里的参数值"))
        assertTrue("hint demands re-derivation from the utterance", hint.contains("重新推导"))
        assertTrue("hint names placeholders", hint.contains("占位符"))
        assertTrue("hint carries the user utterance", hint.contains("把 hello 写入 /tmp/a.txt"))
    }

    @Test
    fun `fillByRule derives old and new strings from the utterance`() {
        val out = LocalIntentPlanner().fillByRule(
            "把 /etc/hosts 里的 127.0.0.1 改成 0.0.0.0",
            listOf("path", "old_string", "new_string"),
        )
        assertEquals("/etc/hosts", out!!.optString("path"))
        assertEquals("127.0.0.1", out.optString("old_string"))
        assertEquals("0.0.0.0", out.optString("new_string"))
    }

    @Test
    fun `fillByRule does not invent edit strings the utterance lacks`() {
        val out = LocalIntentPlanner().fillByRule(
            "修改 /tmp/a.txt 里的内容", listOf("path", "old_string", "new_string"),
        )
        assertEquals("/tmp/a.txt", out!!.optString("path"))
        assertTrue(out.optString("old_string").isEmpty())
        assertTrue(out.optString("new_string").isEmpty())
    }

    @Test
    fun `low confidence hint appends after the base system prompt`() {
        val draft = LowConfidenceDraft(
            tool = "file_read",
            draftArgs = JSONObject(),
            reason = LowConfidenceReason.NOT_JSON,
            raw = "garbled output without braces",
        )
        val base = "You are a helpful assistant."
        val hint = AssistantFastPath.lowConfidenceHint(base, draft, "读一下 /tmp/notes.md")
        assertTrue("base prompt is the verbatim prefix", hint.startsWith(base))
        assertTrue("draft block follows the base", hint.contains("[本地初稿"))
    }
}
