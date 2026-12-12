package com.openminis.app.pocketagent

import android.content.Context
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * [P1-1/P1-2 pocket_capability] The tool entry point.
 *
 * Three things must hold after the generic runtime landed:
 *  - the schema the model sees advertises `contract_id` / `capability` /
 *    `params`, keeps 12306's legacy top-level slots, and requires only
 *    `tool_title`;
 *  - every advertised capability is backed by the selector's own table, so
 *    the description cannot drift from what the runtime accepts;
 *  - `execute` is a thin delegation into the governed runtime, so the only
 *    wording a caller can get back is the error table's.
 */
@RunWith(RobolectricTestRunner::class)
class PocketCapabilityToolTest {

    @Test
    fun `definition advertises generic capability slots and keeps legacy train slots`() {
        val definition = PocketCapabilityTool.definition()

        assertEquals("pocket_capability", definition.name)
        assertEquals(
            listOf(
                "tool_title", "contract_id", "capability", "params",
                "from", "to", "date", "max_results", "only_available", "time_range",
            ),
            definition.propertyOrdering,
        )
        assertEquals(
            setOf(
                "tool_title", "contract_id", "capability", "params",
                "from", "to", "date", "max_results", "only_available", "time_range",
            ),
            definition.parameters.keys,
        )
        assertEquals(listOf("tool_title"), definition.required)
        assertEquals("string", definition.parameters.getValue("contract_id").type)
        assertEquals("string", definition.parameters.getValue("capability").type)
        assertEquals("object", definition.parameters.getValue("params").type)

        val timeRange = definition.parameters.getValue("time_range")
        assertEquals("string", timeRange.type)
        assertTrue(timeRange.description, timeRange.description.contains("start_time"))
        // 描述不再自称"只读"：写能力也在表里，靠执行前的确认卡兜住，
        // 所以断言改成"说清了读直接跑、写要确认"。
        assertTrue(definition.description.contains("are writes"))
        assertTrue(definition.description.contains("confirmation"))
        assertTrue(
            "must tell the model not to browse to verify: ${definition.description}",
            definition.description.contains("Do not re-query a capability's page with browser_use"),
        )
        assertTrue(
            "must advertise the new time fields: ${definition.description}",
            definition.description.contains("departure/arrival times and duration"),
        )
    }

    @Test
    fun `description lists every advertised capability with its params`() {
        val description = PocketCapabilityTool.definition().description
        // 数量不再写死：写死的那次刚好挡住了新增能力（美团三条）的广告。
        assertTrue(PocketCapabilitySelector.ADVERTISED.size >= 16)
        PocketCapabilitySelector.ADVERTISED.forEach { advertised ->
            assertTrue(
                "description must advertise ${advertised.contractId}/${advertised.capability}",
                description.contains("${advertised.contractId}/${advertised.capability}"),
            )
            assertTrue(
                "description must explain params for ${advertised.contractId}",
                // 模板已经写了 "Params: "，表里的 "params=" 前缀会被去掉后再拼，
                // 否则模型读到的是 "Params: params={...}"。
                description.contains(advertised.params.removePrefix("params=")),
            )
        }
        assertTrue(description.contains(advertisedTrain().contractId))
    }

    private fun advertisedTrain() = PocketCapabilitySelector.ADVERTISED
        .first { it.contractId == PocketCapabilitySelector.TRAIN_CONTRACT_ID }

    @Test
    fun `legacy alias is dispatch only and differs from the advertised name`() {
        assertEquals("train_12306", PocketCapabilityTool.LEGACY_ALIAS)
        assertFalse(PocketCapabilityTool.NAME == PocketCapabilityTool.LEGACY_ALIAS)
    }

    @Test
    fun `description groups capabilities by area`() {
        val description = PocketCapabilityTool.definition().description

        listOf("交通:", "购物:", "内容:", "数据:").forEach {
            assertTrue("missing area header: $it", description.contains(it))
        }
        // 每条能力都必须落在某个分组下：分组漏了，等于这条广告没发出去。
        PocketCapabilitySelector.ADVERTISED.forEach {
            assertTrue(
                "not advertised: ${it.contractId}/${it.capability}",
                description.contains("${it.contractId}/${it.capability}"),
            )
        }
    }

    @Test
    fun `description never ships a concrete entity as a sample value`() {
        val description = PocketCapabilityTool.definition().description

        // 这些值真的写进过广告表。模型会把示例当答案抄，于是"参数全对"
        // 是自己造出来的命中率 —— 换一个商品就露馅。示例只能是形状。
        listOf("百事可乐", "1292052", "101010100", "100325791293").forEach {
            assertFalse("leaked sample value: $it", description.contains(it))
        }
        assertTrue(description.contains("<品牌+规格>"))
        assertTrue(description.contains("never reuse a sample"))
    }

    @Test
    fun `execute delegates to the governed runtime`() = runTest {
        val context: Context = RuntimeEnvironment.getApplication()

        // `to` is missing, so the runtime rejects at step 1 (parameter parse)
        // before any asset read, audit write or network access.
        val result = PocketCapabilityTool.execute(
            context,
            """{"tool_title":"查车票","from":"北京南"}""",
            "session-a",
        )

        assertFalse(result.success)
        assertEquals(PocketCapabilityErrorText.human("E_CAPABILITY_PARAMS", null), result.output)
        assertEquals("查车票", result.toolTitle)
    }
}
