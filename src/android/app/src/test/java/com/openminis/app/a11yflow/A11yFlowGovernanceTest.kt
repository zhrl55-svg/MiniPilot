package com.openminis.app.a11yflow

import com.openminis.app.pocketagent.PocketContractCanonicalizer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import pocketagent.core.contract.ExecutionSurfaceRegistry
import pocketagent.core.contract.WritePolicy

/**
 * 治理门单测：未签 / 非 deliverable / 未登记必须被拒绝，且原因可区分。
 * 通过合成契约与执行面文本覆盖各维度，不依赖真机资产。
 */
class A11yFlowGovernanceTest {

    private fun contract(
        status: String = "deliverable",
        authLevel: String = "L0",
        actionType: String = "read",
    ): JsonObject = buildJsonObject {
        put("contract_id", CONTRACT_ID)
        put("version", "1.0.0")
        put("status", status)
        put("maintainer", "author")
        put("domains", buildJsonArray { add("shop.example") })
        put("capabilities", buildJsonArray {
            add(buildJsonObject {
                put("name", CAPABILITY)
                put("action_type", actionType)
                put("auth_level", authLevel)
            })
        })
        put("evidence", buildJsonObject { put("hash", HASH) })
        put("replay", buildJsonObject {
            put("pass", true)
            put("evidence_hash", HASH)
        })
        put("review", buildJsonObject {
            put("by", "reviewer")
            put("at", "2026-12-07T00:00:00+08:00")
            put("items", buildJsonArray { add("step1") })
        })
    }

    /** 按 `canonical-json-sha256`（去掉 signature 字段）签名并序列化。 */
    private fun signed(contract: JsonObject): String {
        val digest = PocketContractCanonicalizer.sha256(
            PocketContractCanonicalizer.canonicalJson(contract),
        )
        val withSignature = JsonObject(
            contract + (
                "signature" to buildJsonObject {
                    put("sha256", digest)
                    put("signed_by", "reviewer")
                    put("signed_at", "2026-12-07T00:00:00+08:00")
                    put("scheme", "canonical-json-sha256")
                }
                ),
        )
        return withSignature.toString()
    }

    private fun surface(
        contractJson: String,
        authLevel: String = "L0",
        actionType: String = "read",
        contractStatus: String = "deliverable",
    ): String = buildJsonObject {
        put("schema_version", 1)
        put("entries", buildJsonArray {
            add(buildJsonObject {
                put("contract_id", CONTRACT_ID)
                put("site", "shop.example")
                put("capability", CAPABILITY)
                put("auth_level", authLevel)
                put("action_type", actionType)
                put("contract_status", contractStatus)
                put("evidence_hash", HASH)
                put("replay_evidence_hash", HASH)
                put("reviewed", true)
                put("duplicate_free", true)
                put("contract_hash", ExecutionSurfaceRegistry.contractHash(contractJson))
            })
        })
    }.toString()

    private fun evaluate(
        contractJson: String,
        surfaceText: String?,
        allowDegradedReadOnly: Boolean = false,
    ) = A11yFlowGovernance.evaluate(
        contractJson, CONTRACT_ID, CAPABILITY, surfaceText,
        WritePolicy.DENY_ALL, allowDegradedReadOnly,
    )

    @Test
    fun `degraded read-only observation is admitted only with the explicit flag`() {
        // 降级暂停的是写，不是看：观察是修契约的唯一入口。
        val contractJson = signed(contract(status = "degraded"))
        val surfaceText = surface(contractJson, contractStatus = "degraded")

        val refused = evaluate(contractJson, surfaceText)
        assertFalse(refused.allowed)
        assertEquals(A11yFlowGovernance.E_NOT_DELIVERABLE, refused.code)

        val allowed = evaluate(contractJson, surfaceText, allowDegradedReadOnly = true)
        assertTrue(
            allowed.code + ":" + allowed.message,
            allowed.allowed,
        )
    }

    @Test
    fun `degraded write stays refused even with the observation flag`() {
        // 开关只放开只读；写能力在降级契约上仍然一律拒绝。
        val contractJson = signed(contract(status = "degraded", actionType = "fill", authLevel = "L2"))
        val surfaceText = surface(
            contractJson, authLevel = "L2", actionType = "fill", contractStatus = "degraded",
        )
        val verdict = evaluate(contractJson, surfaceText, allowDegradedReadOnly = true)
        assertFalse(verdict.allowed)
        assertEquals(A11yFlowGovernance.E_NOT_DELIVERABLE, verdict.code)
    }

    @Test
    fun `draft unsigned contract is rejected as not deliverable and reports every dimension`() {
        val contractJson = contract(status = "draft").toString()
        val verdict = evaluate(contractJson, """{"schema_version":1,"entries":[]}""")

        assertFalse(verdict.allowed)
        assertEquals(A11yFlowGovernance.E_NOT_DELIVERABLE, verdict.code)
        val detail = verdict.detail!!
        assertEquals("draft", detail.getString("status"))
        assertFalse(detail.getBoolean("deliverable"))
        assertFalse(detail.getBoolean("signed"))
        assertFalse(detail.getBoolean("registered"))
        assertEquals("E_CAPABILITY_UNREGISTERED", detail.getString("surface_code"))
        assertTrue(detail.getJSONArray("reasons").length() >= 3)
    }

    @Test
    fun `deliverable but unsigned contract is rejected as unsigned`() {
        val verdict = evaluate(contract().toString(), surface(contract().toString()))

        assertFalse(verdict.allowed)
        assertEquals(A11yFlowGovernance.E_UNSIGNED, verdict.code)
        assertFalse(verdict.detail!!.getBoolean("signed"))
    }

    @Test
    fun `tampered contract fails signature verification`() {
        val contractJson = signed(contract()).replace("\"1.0.0\"", "\"1.0.1\"")
        val verdict = evaluate(contractJson, surface(contractJson))

        assertFalse(verdict.allowed)
        assertEquals(A11yFlowGovernance.E_SIGNATURE_INVALID, verdict.code)
    }

    @Test
    fun `write surface entry is only admitted when the switch allows it`() {
        val contractJson = signed(contract(authLevel = "L2", actionType = "fill"))
        val surfaceText = surface(contractJson, authLevel = "L2", actionType = "fill")

        // 写开关默认关：表里的写条目等同“未登记”，但不会因构造注册表抛
        // E_SURFACE_WRITE_DISABLED 而把整张表判成不可用（那会让只读能力一起挂）。
        val denied = evaluate(contractJson, surfaceText)
        assertFalse(denied.allowed)
        assertEquals("E_CAPABILITY_UNREGISTERED", denied.code)
        assertEquals("E_CAPABILITY_UNREGISTERED", denied.detail!!.getString("surface_code"))

        // 显式放行后，同一张表通过治理门。
        val allowed = A11yFlowGovernance.evaluate(
            contractJson,
            CONTRACT_ID,
            CAPABILITY,
            surfaceText,
            WritePolicy(enabled = true, allow = setOf(CAPABILITY)),
        )
        assertTrue(allowed.allowed)
    }

    @Test
    fun `signed deliverable but unregistered capability is rejected with the surface code`() {
        val contractJson = signed(contract())
        // 执行面里没有该契约的条目
        val verdict = evaluate(contractJson, """{"schema_version":1,"entries":[]}""")

        assertFalse(verdict.allowed)
        assertEquals("E_CAPABILITY_UNREGISTERED", verdict.code)
        assertFalse(verdict.detail!!.getBoolean("registered"))
    }

    @Test
    fun `registered tuple mismatch is distinguishable from outright absence`() {
        val contractJson = signed(contract(actionType = "query"))
        // 以 read 登记，但契约声明 query → 键命中、上下文不符
        val verdict = evaluate(
            contractJson,
            surface(contractJson, actionType = "read"),
        )

        assertFalse(verdict.allowed)
        assertEquals("E_CAPABILITY_CONTEXT", verdict.code)
    }

    @Test
    fun `signed deliverable registered contract passes`() {
        val contractJson = signed(contract())
        val verdict = evaluate(contractJson, surface(contractJson))

        assertTrue(verdict.allowed)
    }

    @Test
    fun `unreadable or invalid surface fails closed`() {
        val contractJson = signed(contract())

        val missing = evaluate(contractJson, null)
        assertFalse(missing.allowed)
        assertEquals(A11yFlowGovernance.E_SURFACE_UNAVAILABLE, missing.code)

        val garbage = evaluate(contractJson, "not json")
        assertFalse(garbage.allowed)
        assertEquals(A11yFlowGovernance.E_SURFACE_UNAVAILABLE, garbage.code)
    }

    @Test
    fun `governance refusals never use the generic permission code`() {
        listOf(
            evaluate(contract(status = "draft").toString(), null),
            evaluate(contract().toString(), null),
            evaluate(signed(contract()), "{}"),
        ).forEach { verdict ->
            assertFalse(verdict.allowed)
            assertTrue(verdict.code != "E_FLOW_PERMISSION_DENIED")
            assertTrue(verdict.code != "E_FLOW_CONTRACT_MISMATCH")
        }
    }

    @Test
    fun `primitive capability is resolved from the engines primitives block`() {
        val primitiveCap = "primitive:observe"
        val contractJson = signed(
            JsonObject(
                contract().toMutableMap().apply {
                    put("engines", buildJsonObject {
                        put("a11y", buildJsonObject {
                            put("primitives", buildJsonObject {
                                put("observe", buildJsonObject {
                                    put("action_type", "read")
                                    put("auth_level", "L0")
                                })
                            })
                        })
                    })
                },
            ),
        )
        val surfaceText = buildJsonObject {
            put("schema_version", 1)
            put("entries", buildJsonArray {
                add(buildJsonObject {
                    put("contract_id", CONTRACT_ID)
                    put("site", "shop.example")
                    put("capability", primitiveCap)
                    put("auth_level", "L0")
                    put("action_type", "read")
                    put("contract_status", "deliverable")
                    put("evidence_hash", HASH)
                    put("replay_evidence_hash", HASH)
                    put("reviewed", true)
                    put("duplicate_free", true)
                    put("contract_hash", ExecutionSurfaceRegistry.contractHash(contractJson))
                })
            })
        }.toString()

        val verdict = A11yFlowGovernance.evaluate(
            contractJson, CONTRACT_ID, primitiveCap, surfaceText,
        )
        assertTrue(verdict.message, verdict.allowed)
    }

    private companion object {
        const val CONTRACT_ID = "cn.example"
        const val CAPABILITY = "search_goods"
        const val HASH = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
    }
}
