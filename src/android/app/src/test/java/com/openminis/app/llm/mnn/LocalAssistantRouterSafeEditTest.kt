package com.openminis.app.llm.mnn

import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [m-20270102-003] P0-2：file_edit 提案通过 ProposalValidator 后，isSafe 不得
 * 再用 content 槽把它当 unsafe 打回（file_edit 的参数是 old_string/new_string）。
 */
class LocalAssistantRouterSafeEditTest {

    private val text = "把 hello 改成 world 写到 /tmp/a.txt"

    @Test
    fun `file_edit with old and new strings from the utterance is safe`() {
        val args = JSONObject()
            .put("path", "/tmp/a.txt")
            .put("old_string", "hello")
            .put("new_string", "world")
        assertTrue(LocalAssistantRouter.isSafe("file_edit", args, text))
    }

    @Test
    fun `file_edit deleting old string with empty new string is safe`() {
        val args = JSONObject()
            .put("path", "/tmp/a.txt")
            .put("old_string", "hello")
            .put("new_string", "")
        assertTrue(LocalAssistantRouter.isSafe("file_edit", args, text))
    }

    @Test
    fun `file_edit with invented strings is still rejected`() {
        val invented = JSONObject()
            .put("path", "/tmp/a.txt")
            .put("old_string", "hello")
            .put("new_string", "模型编造的内容")
        assertFalse(LocalAssistantRouter.isSafe("file_edit", invented, text))
        val empty = JSONObject().put("path", "/tmp/a.txt")
        assertFalse(LocalAssistantRouter.isSafe("file_edit", empty, text))
    }

    @Test
    fun `file_write and memory_write still require content derived from the utterance`() {
        assertTrue(
            LocalAssistantRouter.isSafe(
                "file_write",
                JSONObject().put("path", "/tmp/a.txt").put("content", "hello"),
                "把 hello 写入 /tmp/a.txt",
            ),
        )
        assertFalse(
            LocalAssistantRouter.isSafe(
                "memory_write",
                JSONObject().put("content", "模型编造的内容"),
                "记住我喜欢喝咖啡",
            ),
        )
        assertTrue(
            LocalAssistantRouter.isSafe(
                "memory_write",
                JSONObject().put("content", "我喜欢喝咖啡"),
                "记住我喜欢喝咖啡",
            ),
        )
        assertFalse(
            LocalAssistantRouter.isSafe(
                "memory_write",
                JSONObject().put("content", "模型编造的内容"),
                "记住我喜欢喝咖啡",
            ),
        )
    }
}
