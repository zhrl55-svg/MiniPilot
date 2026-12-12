package com.openminis.app.pocketagent

import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit coverage for the generic selector; no Android or contract assets needed. */
class PocketCapabilitySelectorTest {

    private val today: LocalDate = LocalDate.now(ZoneId.of("Asia/Shanghai"))

    private fun capability(
        name: String = "forecast",
        vararg params: Pair<String, JsonObject>,
    ): JsonObject = buildJsonObject {
        put("name", name)
        put("action_type", "read")
        put("params", JsonObject(params.toMap()))
    }

    private fun contract(vararg capabilities: JsonObject): JsonObject = buildJsonObject {
        put("contract_id", "cn.weather.forecast")
        put("capabilities", JsonArray(capabilities.toList()))
    }

    private fun requiredStringParam(): JsonObject = buildJsonObject {
        put("type", "string")
        put("required", true)
    }

    @Test
    fun `contract id grammar rejects traversal uppercase and whitespace`() {
        assertTrue(PocketCapabilitySelector.isValidContractId("cn.douban.top250"))
        assertTrue(PocketCapabilitySelector.isValidContractId("intl-hn.front_page"))
        assertFalse(PocketCapabilitySelector.isValidContractId(""))
        assertFalse(PocketCapabilitySelector.isValidContractId("CN.12306"))
        assertFalse(PocketCapabilitySelector.isValidContractId("../cn.12306"))
        assertFalse(PocketCapabilitySelector.isValidContractId("cn.12306/x"))
        assertFalse(PocketCapabilitySelector.isValidContractId("cn 12306"))
        assertFalse(PocketCapabilitySelector.isValidContractId("a".repeat(65)))
    }

    @Test
    fun `capability name grammar is strict`() {
        assertTrue(PocketCapabilitySelector.isValidCapabilityName("list_top250"))
        assertFalse(PocketCapabilitySelector.isValidCapabilityName("list top250"))
        assertFalse(PocketCapabilitySelector.isValidCapabilityName("list.top250"))
        assertFalse(PocketCapabilitySelector.isValidCapabilityName(""))
    }

    @Test
    fun `unknown or malformed contract ids are refused without a fallback`() {
        for (raw in listOf("../cn.12306", "CN.12306", "cn.12306/../cn.12306", "cn 12306")) {
            val args = """{"tool_title":"t","contract_id":"$raw"}"""
            assertNull("must refuse $raw", PocketCapabilitySelector.parse(args, today))
        }
        assertNull(
            PocketCapabilitySelector.parse("""{"tool_title":"t","params":{}}""", today),
        )
    }

    @Test
    fun `unknown capability name is refused by selectCapability`() {
        val parsed = PocketCapabilitySelector.parse(
            """{"tool_title":"t","contract_id":"cn.weather.forecast","capability":"steal_money"}""",
            today,
        )!!
        assertNull(PocketCapabilitySelector.selectCapability(contract(capability()), parsed.capabilityName))
    }

    @Test
    fun `a contract with multiple readable capabilities needs an explicit name`() {
        val parsed = PocketCapabilitySelector.parse(
            """{"tool_title":"t","contract_id":"cn.douban.top250"}""",
            today,
        )!!
        assertNull(
            PocketCapabilitySelector.selectCapability(
                contract(capability("first"), capability("second")),
                parsed.capabilityName,
            ),
        )
        val selected = PocketCapabilitySelector.selectCapability(
            contract(capability("first"), capability("second")),
            "second",
        )
        assertEquals("second", selected?.get("name")?.jsonPrimitive?.content)
    }

    @Test
    fun `params validation enforces required fields and declared types`() {
        val withParams = capability("forecast", "city_code" to requiredStringParam())
        assertEquals(
            "缺少必填参数 city_code",
            PocketCapabilitySelector.validateParams(withParams, JsonObject(emptyMap())),
        )
        assertEquals(
            "缺少必填参数 city_code",
            PocketCapabilitySelector.validateParams(withParams, buildJsonObject { put("city_code", "") }),
        )
        assertNull(
            PocketCapabilitySelector.validateParams(
                withParams,
                buildJsonObject { put("city_code", "101010100") },
            ),
        )

        val typed = capability(
            "typed",
            "count" to buildJsonObject { put("type", "integer"); put("required", true) },
            "enabled" to buildJsonObject { put("type", "boolean"); put("required", true) },
            "day" to buildJsonObject { put("type", "date"); put("required", true) },
        )
        assertEquals(
            "参数 count 应为数字，收到：abc",
            PocketCapabilitySelector.validateParams(
                typed,
                buildJsonObject {
                    put("count", "abc"); put("enabled", true); put("day", "2026-12-05")
                },
            ),
        )
        assertEquals(
            "参数 enabled 应为布尔值，收到：yes",
            PocketCapabilitySelector.validateParams(
                typed,
                buildJsonObject {
                    put("count", 3); put("enabled", "yes"); put("day", "2026-12-05")
                },
            ),
        )
        assertEquals(
            "参数 day 应为 YYYY-MM-DD，收到：12/05/2026",
            PocketCapabilitySelector.validateParams(
                typed,
                buildJsonObject {
                    put("count", 3); put("enabled", true); put("day", "12/05/2026")
                },
            ),
        )
        assertEquals(
            "能力未声明参数：extra",
            PocketCapabilitySelector.validateParams(
                withParams,
                buildJsonObject { put("city_code", "101010100"); put("extra", "x") },
            ),
        )
    }

    @Test
    fun `generic params accept object or JSON string but reject train-only slots`() {
        val parsed = PocketCapabilitySelector.parse(
            """{"tool_title":"t","contract_id":"cn.weather.forecast","params":"{\"city_code\":\"101010100\"}"}""",
            today,
        )!!
        assertEquals("101010100", parsed.params["city_code"]?.jsonPrimitive?.content)
        assertNull(parsed.train)

        assertNull(
            PocketCapabilitySelector.parse(
                """{"tool_title":"t","contract_id":"cn.weather.forecast","params":[1,2]}""",
                today,
            ),
        )
        assertNull(
            PocketCapabilitySelector.parse(
                """{"tool_title":"t","contract_id":"cn.weather.forecast","time_range":"10:00-12:00"}""",
                today,
            ),
        )
    }

    @Test
    fun `legacy train shape still resolves to the 12306 contract`() {
        val parsed = PocketCapabilitySelector.parse(
            """{"tool_title":"查票","from":"北京南","to":"上海虹桥"}""",
            today,
        )!!
        assertEquals(PocketCapabilitySelector.TRAIN_CONTRACT_ID, parsed.contractId)
        assertEquals("北京南", parsed.train?.from)
        assertEquals(today.toString(), parsed.train?.date)
        assertNull(PocketCapabilitySelector.parse("""{"tool_title":"查票","from":"北京南"}""", today))
        assertNull(
            PocketCapabilitySelector.parse(
                """{"tool_title":"查票","contract_id":"cn.12306","from":"北京南","to":"上海虹桥","date":"${today.minusDays(1)}"}""",
                today,
            ),
        )
    }

    @Test
    fun `time windows reject inversion and out of range clocks`() {
        assertTrue(PocketCapabilitySelector.isValidTimeWindow("00:00-23:59"))
        assertFalse(PocketCapabilitySelector.isValidTimeWindow("18:00-09:00"))
        assertFalse(PocketCapabilitySelector.isValidTimeWindow("24:00-25:00"))
        assertFalse(PocketCapabilitySelector.isValidTimeWindow("9:00-12:00"))
    }

    @Test
    fun `advertised capabilities are unique and grammar-valid`() {
        val ids = PocketCapabilitySelector.ADVERTISED.map { it.contractId + "/" + it.capability }
        assertEquals(ids.size, ids.toSet().size)
        PocketCapabilitySelector.ADVERTISED.forEach {
            assertTrue(it.contractId, PocketCapabilitySelector.isValidContractId(it.contractId))
            assertTrue(it.capability, PocketCapabilitySelector.isValidCapabilityName(it.capability))
        }
    }

    @Test
    fun `advertised capabilities cover the whole execution surface`() {
        // 回归：执行面已经有 cn.jd 双能力与两份 intl 契约，但模型可见清单
        // 还停在 11 条——能力能执行却不会被发现。这里直接读真实执行面，
        // 让任何新增 deliverable 都必须同步 ADVERTISED。
        val dir = System.getProperty("pocket.contracts.dir")
            ?: error("pocket.contracts.dir must be set by the Gradle test task")
        val surface = Json.parseToJsonElement(File(dir, ".execution-surface.json").readText(Charsets.UTF_8)).jsonObject
        val entries = surface["entries"] as? JsonArray
            ?: error("execution surface has no entries array")
        val deliverable = entries.mapNotNull { entry ->
            val obj = entry as? JsonObject ?: return@mapNotNull null
            val status = (obj["contract_status"] as? JsonPrimitive)?.content
            if (status != "deliverable") return@mapNotNull null
            val cid = (obj["contract_id"] as? JsonPrimitive)?.content ?: return@mapNotNull null
            val cap = (obj["capability"] as? JsonPrimitive)?.content ?: return@mapNotNull null
            // primitive:* 是流程内部的动作原语，不是模型可见的能力：
            // 广告它们等于把"点一下加减号"这种细节摆到模型面前。
            if (cap.startsWith("primitive:")) return@mapNotNull null
            "$cid/$cap"
        }.toSet()
        val advertised = PocketCapabilitySelector.ADVERTISED
            .map { "${it.contractId}/${it.capability}" }.toSet()
        assertEquals(
            "missing from ADVERTISED: ${deliverable - advertised}",
            emptySet<String>(),
            deliverable - advertised,
        )
    }

    @Test
    fun `advertised params never exceed what the contract accepts`() {
        // 真机撞出来的：广告写着 browse_offers 收 {"keyword":"<搜索词>"}，
        // 契约里 browse_offers 的 params 是 null。模型照着广告传 keyword，
        // 被子句按"能力未声明参数"拒掉 —— 广告把模型引到了一条死路。
        //
        // 上面那条测试只保证"每条能力都出现"，不保证"出现时说的是对的"。
        val dir = System.getProperty("pocket.contracts.dir")
            ?: error("pocket.contracts.dir must be set by the Gradle test task")
        val paramKey = Regex("\"([A-Za-z0-9_]+)\"\\s*:")
        PocketCapabilitySelector.ADVERTISED.forEach { advertised ->
            val file = File(dir, "${advertised.contractId}.json")
            assertTrue("advertised contract missing: ${file.name}", file.exists())
            val contract = Json.parseToJsonElement(file.readText(Charsets.UTF_8)).jsonObject
            val capability = (contract["capabilities"] as? JsonArray)
                ?.mapNotNull { it as? JsonObject }
                ?.firstOrNull { it["name"]?.jsonPrimitive?.content == advertised.capability }
                ?: return@forEach  // 12306 等不在契约里，另有测试覆盖
            val declared = (capability["params"] as? JsonObject)?.keys.orEmpty()
            val shown = paramKey.findAll(advertised.params)
                .map { it.groupValues[1] }.toSet()
            assertEquals(
                "advertises params the contract rejects: " +
                    "${advertised.contractId}/${advertised.capability}",
                emptySet<String>(),
                shown - declared,
            )
        }
    }
}
