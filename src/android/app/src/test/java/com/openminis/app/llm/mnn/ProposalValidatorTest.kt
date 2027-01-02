package com.openminis.app.llm.mnn

import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.llm.mnn.LocalIntentPlanner.LowConfidenceReason
import com.openminis.app.llm.mnn.LocalIntentPlanner.ParseOutcome
import com.openminis.app.llm.mnn.ProposalValidator.Verdict
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [m-20270102-003] P0-2：提案校验器（ProposalValidator）。
 *
 * 覆盖：云端 plan 校验（白名单 / 必填 / 类型 / 枚举 / NUL / 危险动作单独判定）、
 * 本地抽参校验（填已有值 vs 自由生成文本分开；值来源；危险动作）、hold_repeats
 * 只拦一次、以及旧三类低置信回退的收敛（填已有值 → 规则推导后放行；自由生成
 * 文本 → 唯一一类 free-text-held 回退云端）。
 */
class ProposalValidatorTest {

    private fun param(type: String, enums: List<String>? = null) =
        AgentToolParam(type = type, description = type, enumValues = enums)

    private val fileEditDef = AgentToolDefinition(
        name = "file_edit",
        description = "Edit a file",
        parameters = mapOf(
            "path" to param("string"),
            "old_string" to param("string"),
            "new_string" to param("string"),
        ),
        required = listOf("path", "old_string", "new_string"),
    )

    private val fileWriteDef = AgentToolDefinition(
        name = "file_write",
        description = "Write a file",
        parameters = mapOf("path" to param("string"), "content" to param("string")),
        required = listOf("path", "content"),
    )

    private val shellDef = AgentToolDefinition(
        name = "shell_execute",
        description = "Run shell",
        parameters = mapOf(
            "command" to param("string"),
            "timeout" to param("integer"),
        ),
        required = listOf("command"),
    )

    private val capabilityDef = AgentToolDefinition(
        name = "local_capability",
        description = "Local capability",
        parameters = mapOf(
            "capability" to param("string"),
            "action" to param("string"),
            "arguments" to param("string"),
        ),
        required = listOf("capability", "action"),
    )

    private val tools = listOf(fileEditDef, fileWriteDef, shellDef, capabilityDef)

    // ── 调用点②：云端 plan ─────────────────────────────────────────

    @Test
    fun `cloud rejects a tool name outside the whitelist`() {
        val v = ProposalValidator.validateCloud("not_a_real_tool", JSONObject("{}"), tools)
        assertTrue(v is Verdict.Held)
        assertEquals(ProposalValidator.REASON_TOOL_NOT_ALLOWED, (v as Verdict.Held).reason)
        assertTrue(v.summary().contains("name:FAIL"))
    }

    @Test
    fun `cloud rejects missing required fields`() {
        val v = ProposalValidator.validateCloud("file_edit", JSONObject("""{"path":"/tmp/a"}"""), tools)
        v as Verdict.Held
        assertEquals(ProposalValidator.REASON_MISSING_REQUIRED, v.reason)
        assertTrue(v.detail.contains("old_string"))
        assertTrue(v.detail.contains("new_string"))
        assertTrue(v.summary().contains("required:FAIL"))
    }

    @Test
    fun `cloud rejects a type mismatch and accepts numeric strings as integers`() {
        val bad = ProposalValidator.validateCloud(
            "shell_execute", JSONObject("""{"command":"ls","timeout":"soon"}"""), tools,
        )
        bad as Verdict.Held
        assertEquals(ProposalValidator.REASON_TYPE_MISMATCH, bad.reason)
        assertTrue(bad.detail.contains("timeout"))

        val ok = ProposalValidator.validateCloud(
            "shell_execute", JSONObject("""{"command":"ls","timeout":"30"}"""), tools,
        )
        ok as Verdict.Approved
        assertEquals(30L, ok.args.optLong("timeout"))
        assertTrue(ok.summary().contains("type:ok"))
    }

    @Test
    fun `cloud rejects an invalid enum value and normalises case`() {
        val enumDef = AgentToolDefinition(
            name = "switch_mode", description = "",
            parameters = mapOf("mode" to param("string", listOf("chat", "assistant"))),
            required = listOf("mode"),
        )
        val bad = ProposalValidator.validateCloud("switch_mode", JSONObject("""{"mode":"sleep"}"""), listOf(enumDef))
        assertTrue(bad is Verdict.Held)
        assertEquals(ProposalValidator.REASON_TYPE_MISMATCH, (bad as Verdict.Held).reason)
        assertTrue(bad.detail.contains("not-in-enum"))

        val ok = ProposalValidator.validateCloud("switch_mode", JSONObject("""{"mode":"Chat"}"""), listOf(enumDef))
        ok as Verdict.Approved
        assertEquals("chat", ok.args.optString("mode"))
    }

    @Test
    fun `cloud rejects NUL characters in string arguments`() {
        val v = ProposalValidator.validateCloud(
            "shell_execute", JSONObject().put("command", "ls\u0000-la"), tools,
        )
        v as Verdict.Held
        assertEquals(ProposalValidator.REASON_EMPTY_OR_NUL, v.reason)
        assertTrue(v.summary().contains("empty-or-nul:FAIL"))
    }

    @Test
    fun `cloud approves a well-formed call with a separate danger record`() {
        val v = ProposalValidator.validateCloud(
            "shell_execute", JSONObject("""{"command":"ls -la"}"""), tools,
        )
        v as Verdict.Approved
        assertTrue("danger recorded separately", v.danger.contains("run-command"))
        assertTrue(v.dangerJudged)
        assertTrue(v.summary().contains("danger=[run-command]"))
        assertTrue(v.summary().contains("-> approved"))
    }

    @Test
    fun `danger classification is separate and incomplete danger is held`() {
        val settings = ProposalValidator.validateCloud(
            "local_capability",
            JSONObject("""{"capability":"settings","action":"set","arguments":"{\"target\":\"brightness\",\"value\":\"40\"}"}"""),
            tools,
        )
        settings as Verdict.Approved
        assertTrue(settings.danger.contains("change-system-settings"))
        assertTrue(settings.dangerJudged)

        val destructive = ProposalValidator.validateCloud(
            "shell_execute", JSONObject("""{"command":"rm -rf /tmp/x"}"""), tools,
        )
        destructive as Verdict.Approved
        assertTrue(destructive.danger.contains("destructive-command"))
        assertTrue(destructive.dangerJudged)

        // 危险动作判定不完整（能力不认识 / 命令为空）→ held。
        val unknownCap = ProposalValidator.validateCloud(
            "local_capability", JSONObject("""{"capability":"payment","action":"pay"}"""), tools,
        )
        unknownCap as Verdict.Held
        assertEquals(ProposalValidator.REASON_DANGER_INCOMPLETE, unknownCap.reason)
        assertFalse(unknownCap.dangerJudged)
        assertTrue(unknownCap.summary().contains("dangerJudged=false"))

        val emptyCmd = ProposalValidator.validateCloud("shell_execute", JSONObject("""{"command":"  "}"""), tools)
        emptyCmd as Verdict.Held
        assertEquals(ProposalValidator.REASON_DANGER_INCOMPLETE, emptyCmd.reason)
    }

    // ── 调用点①：本地 0.3B 抽参 ────────────────────────────────────

    @Test
    fun `local approves fill-existing values taken verbatim from the utterance`() {
        val text = "把 /etc/hosts 里的 127.0.0.1 改成 0.0.0.0"
        val args = JSONObject()
            .put("path", "/etc/hosts")
            .put("old_string", "127.0.0.1")
            .put("new_string", "0.0.0.0")
        val v = ProposalValidator.validateLocal("file_edit", args, text, fileEditDef)
        v as Verdict.Approved
        assertTrue(v.summary().contains("ok(fill-existing)"))
        assertTrue(v.danger.contains("overwrite-file"))
        assertTrue(v.summary().contains("-> approved"))
    }

    @Test
    fun `local holds a fill-existing value that is not in the utterance`() {
        val text = "把 /etc/hosts 里的 127.0.0.1 改成 0.0.0.0"
        val args = JSONObject()
            .put("path", "/etc/hosts")
            .put("old_string", "127.0.0.1")
            .put("new_string", "8.8.8.8")
        val v = ProposalValidator.validateLocal("file_edit", args, text, fileEditDef)
        v as Verdict.Held
        assertEquals(ProposalValidator.REASON_FILL_INVALID, v.reason)
        assertEquals("new_string:not-from-utterance", v.detail)
        assertTrue(v.summary().contains("source:new_string:FAIL"))
    }

    @Test
    fun `local free text content passes only when derivable from the utterance`() {
        val text = "把 hello 写入 /tmp/a.txt"
        val good = ProposalValidator.validateLocal(
            "file_write",
            JSONObject().put("path", "/tmp/a.txt").put("content", "hello"),
            text,
            fileWriteDef,
        )
        good as Verdict.Approved
        assertTrue(good.summary().contains("source:content:ok(free-text)"))

        val invented = ProposalValidator.validateLocal(
            "file_write",
            JSONObject().put("path", "/tmp/a.txt").put("content", "一段模型自己编的话"),
            text,
            fileWriteDef,
        )
        invented as Verdict.Held
        assertEquals(ProposalValidator.REASON_FREE_TEXT_HELD, invented.reason)
        assertEquals("content:not-derived", invented.detail)
    }

    @Test
    fun `local free text missing collapses to free-text-held`() {
        val v = ProposalValidator.validateLocal(
            "file_write",
            JSONObject().put("path", "/tmp/a.txt"),
            "把 hello 写入 /tmp/a.txt",
            fileWriteDef,
        )
        v as Verdict.Held
        assertEquals(ProposalValidator.REASON_FREE_TEXT_HELD, v.reason)
        assertEquals("content:missing", v.detail)
        assertTrue(v.summary().contains("-> held reason=free-text-held detail=content:missing"))
    }

    @Test
    fun `local rejects a proposal whose tool does not match the route tool`() {
        val v = ProposalValidator.validateLocal(
            "file_write", JSONObject().put("path", "/tmp/a.txt").put("content", "hello"),
            "把 hello 写入 /tmp/a.txt", fileEditDef,
        )
        v as Verdict.Held
        assertEquals(ProposalValidator.REASON_TOOL_NOT_ALLOWED, v.reason)
    }

    // ── 旧三类低置信回退收窄（D/B/A 的 B） ─────────────────────────

    private val planner = LocalIntentPlanner()
    private val editSlots = listOf("path", "old_string", "new_string")
    private val writeSlots = listOf("path", "content")

    @Test
    fun `old class not-json no longer falls back for fill-existing slots`() {
        val text = "把 /etc/hosts 里的 127.0.0.1 改成 0.0.0.0"
        val parsed = planner.parseArgs("我觉得应该这样", editSlots, text)
        assertTrue(parsed is ParseOutcome.Failed)
        assertEquals(LowConfidenceReason.NOT_JSON, (parsed as ParseOutcome.Failed).reason)
        val ruled = planner.fillByRule(text, editSlots)
        assertNotNull(ruled)
        val v = ProposalValidator.validateLocal("file_edit", ruled!!, text, fileEditDef)
        assertTrue("rule-derived proposal is approved: ${v.summary()}", v is Verdict.Approved)
        assertEquals("127.0.0.1", (v as Verdict.Approved).args.optString("old_string"))
        assertEquals("0.0.0.0", v.args.optString("new_string"))
    }

    @Test
    fun `old class value-not-in-utterance no longer falls back for fill-existing slots`() {
        val text = "把 /etc/hosts 里的 127.0.0.1 改成 0.0.0.0"
        val parsed = planner.parseArgs(
            """{"old_string":"示例值","new_string":"示例值"}""", editSlots, text,
        )
        assertTrue(parsed is ParseOutcome.Failed)
        assertEquals(LowConfidenceReason.VALUE_NOT_IN_UTTERANCE, (parsed as ParseOutcome.Failed).reason)
        val ruled = planner.fillByRule(text, editSlots)
        val v = ProposalValidator.validateLocal("file_edit", ruled!!, text, fileEditDef)
        assertTrue(v is Verdict.Approved)
    }

    @Test
    fun `old class missing-required no longer falls back for fill-existing slots`() {
        val text = "把 /etc/hosts 里的 127.0.0.1 改成 0.0.0.0"
        val parsed = planner.parseArgs("""{"path":"/etc/hosts"}""", editSlots, text)
        assertTrue(parsed is ParseOutcome.Ok)
        val args = JSONObject((parsed as ParseOutcome.Ok).args.toString())
        planner.fillByRule(text, editSlots, args)
        val v = ProposalValidator.validateLocal("file_edit", args, text, fileEditDef)
        assertTrue(v is Verdict.Approved)
    }

    @Test
    fun `free-text intents from all three old classes collapse into one fallback class`() {
        val text = "把 hello 写入 /tmp/a.txt"
        // not-json
        val p1 = planner.parseArgs("我觉得应该这样", writeSlots, text)
        assertEquals(LowConfidenceReason.NOT_JSON, (p1 as ParseOutcome.Failed).reason)
        val r1 = planner.fillByRule(text, writeSlots)
        val v1 = ProposalValidator.validateLocal("file_write", r1!!, text, fileWriteDef)
        assertEquals(ProposalValidator.REASON_FREE_TEXT_HELD, (v1 as Verdict.Held).reason)
        // value-not-in-utterance
        val p2 = planner.parseArgs("""{"content":"你好"}""", writeSlots, "写文件 /tmp/x.txt 内容为 模型输出")
        assertTrue(p2 is ParseOutcome.Ok) // content 不在逐词槽位集合里，解析保留、由提案校验判定来源
        val v2 = ProposalValidator.validateLocal(
            "file_write",
            JSONObject().put("path", "/tmp/x.txt").put("content", "你好"),
            "写文件 /tmp/x.txt 内容为 模型输出",
            fileWriteDef,
        )
        assertEquals(ProposalValidator.REASON_FREE_TEXT_HELD, (v2 as Verdict.Held).reason)
        // missing-required
        val p3 = planner.parseArgs("""{"path":"/tmp/a.txt"}""", writeSlots, text)
        assertTrue(p3 is ParseOutcome.Ok)
        val args3 = JSONObject((p3 as ParseOutcome.Ok).args.toString())
        planner.fillByRule(text, writeSlots, args3)
        val v3 = ProposalValidator.validateLocal("file_write", args3, text, fileWriteDef)
        assertEquals(ProposalValidator.REASON_FREE_TEXT_HELD, (v3 as Verdict.Held).reason)
    }

    // ── hold_repeats ───────────────────────────────────────────────

    @Test
    fun `repeat guard holds an identical retry exactly once`() {
        val guard = ProposalValidator.RepeatGuard()
        val key = ProposalValidator.callKey("shell_execute", JSONObject("""{"command":"false","timeout":5}"""))
        guard.recordFailure(key, "exit code 1: permission denied")
        assertEquals("exit code 1: permission denied", guard.check(key))
        assertNull("second retry is allowed through", guard.check(key))
        // The allowed retry fails again → the next identical retry is held again.
        guard.recordFailure(key, "exit code 1: permission denied")
        assertNotNull(guard.check(key))
        // A success clears the cache.
        guard.recordSuccess(key)
        assertNull(guard.check(key))
    }

    @Test
    fun `repeat guard key ignores key order but differs on changed arguments`() {
        val a = ProposalValidator.callKey("shell_execute", JSONObject("""{"command":"ls","timeout":5}"""))
        val b = ProposalValidator.callKey("shell_execute", JSONObject("""{"timeout":5,"command":"ls"}"""))
        val c = ProposalValidator.callKey("shell_execute", JSONObject("""{"command":"ls","timeout":6}"""))
        assertEquals(a, b)
        assertFalse(a == c)
        val guard = ProposalValidator.RepeatGuard()
        guard.recordFailure(a, "boom")
        assertNull("changed args are not held", guard.check(c))
        assertNotNull("identical args are held", guard.check(b))
    }

    // ── integer 参数归一回归（m-20270102-006：Int as Long 必崩） ─────

    private fun validateTimeout(value: Any?): Verdict {
        val args = JSONObject().put("command", "echo ok")
        if (value != null) args.put("timeout", value)
        return ProposalValidator.validateCloud("shell_execute", args, tools)
    }

    @Test
    fun `integer param accepts Int and normalises to Long without ClassCastException`() {
        // 云端 JSON 解析整数实参的常态：org.json 产出 java.lang.Integer。
        val fromJson = ProposalValidator.validateCloud(
            "shell_execute", JSONObject("""{"command":"echo ok","timeout":30}"""), tools,
        )
        fromJson as Verdict.Approved
        assertEquals(30L, fromJson.args.get("timeout") as Long)
        assertTrue(fromJson.summary().contains("type:ok"))

        val fromPut = validateTimeout(45)
        fromPut as Verdict.Approved
        assertEquals(45L, fromPut.args.get("timeout") as Long)
        assertEquals(-7L, (validateTimeout(-7) as Verdict.Approved).args.get("timeout") as Long)
    }

    @Test
    fun `integer param accepts Long Short Byte and BigInteger`() {
        assertEquals(50L, (validateTimeout(50L) as Verdict.Approved).args.get("timeout") as Long)
        assertEquals(20L, (validateTimeout(20.toShort()) as Verdict.Approved).args.get("timeout") as Long)
        assertEquals(10L, (validateTimeout(10.toByte()) as Verdict.Approved).args.get("timeout") as Long)
        assertEquals(
            123456789012345L,
            (validateTimeout(java.math.BigInteger("123456789012345")) as Verdict.Approved).args.get("timeout") as Long,
        )
        // 超出 Long 表示范围的 BigInteger：返回结构化 Bad（held）而不是溢出或抛异常。
        val tooBig = validateTimeout(java.math.BigInteger("999999999999999999999999"))
        assertTrue(tooBig is Verdict.Held)
        assertEquals(ProposalValidator.REASON_TYPE_MISMATCH, (tooBig as Verdict.Held).reason)
    }

    @Test
    fun `integer param handles integral and fractional Double and Float`() {
        assertEquals(30L, (validateTimeout(30.0) as Verdict.Approved).args.get("timeout") as Long)
        assertEquals(15L, (validateTimeout(15.0f) as Verdict.Approved).args.get("timeout") as Long)
        // org.json 的 JSONObject.put 本身拒绝非有限 Double（抛 JSONException），这里测有限非整数。
        for (badVal in listOf(30.5, 15.25f)) {
            val v = validateTimeout(badVal)
            assertTrue("$badVal must be held: $v", v is Verdict.Held)
            assertEquals(ProposalValidator.REASON_TYPE_MISMATCH, (v as Verdict.Held).reason)
        }
    }

    @Test
    fun `integer param handles integer string decimal string non-numeric string and null`() {
        assertEquals(30L, (validateTimeout("30") as Verdict.Approved).args.get("timeout") as Long)
        assertEquals(-12L, (validateTimeout("  -12  ") as Verdict.Approved).args.get("timeout") as Long)
        // 带小数字符串与非数字字符串 → type-mismatch held，不抛异常。
        for (s in listOf("30.5", "soon", "", "NaN", "Infinity")) {
            val v = validateTimeout(s)
            assertTrue("string '$s' must be held: $v", v is Verdict.Held)
            assertEquals(ProposalValidator.REASON_TYPE_MISMATCH, (v as Verdict.Held).reason)
        }
        // 可选 integer 参数为 null（JSONObject.NULL 或 Kotlin null 不 put）：跳过校验、不写入归一结果。
        val explicitNull = validateTimeout(JSONObject.NULL)
        assertTrue("explicit null on optional param approved: $explicitNull", explicitNull is Verdict.Approved)
        assertFalse((explicitNull as Verdict.Approved).args.has("timeout"))
        assertTrue(validateTimeout(null) is Verdict.Approved)

        // 必填 integer 参数为 null → missing-required（不崩溃）。
        val reqIntDef = AgentToolDefinition(
            name = "shell_execute", description = "Run shell",
            parameters = mapOf("command" to param("string"), "timeout" to param("integer")),
            required = listOf("command", "timeout"),
        )
        val reqNull = ProposalValidator.validateCloud(
            "shell_execute", JSONObject().put("command", "ls").put("timeout", JSONObject.NULL), listOf(reqIntDef),
        )
        assertTrue(reqNull is Verdict.Held)
        assertEquals(ProposalValidator.REASON_MISSING_REQUIRED, (reqNull as Verdict.Held).reason)
    }
}
