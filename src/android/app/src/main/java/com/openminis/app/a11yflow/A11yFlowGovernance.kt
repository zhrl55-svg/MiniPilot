package com.openminis.app.a11yflow

import com.openminis.app.pocketagent.ContractSignatureVerifier
import com.openminis.app.pocketagent.PocketContractCanonicalizer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.json.JSONObject
import pocketagent.core.contract.ExecutionSurfaceEntry
import pocketagent.core.contract.ExecutionSurfaceRegistry
import pocketagent.core.contract.WritePolicy

/**
 * a11y flow 的治理门（B 阶段收紧）。
 *
 * 规则：**未签署 / 非 deliverable / 未登记执行面的契约一律拒绝，且不换路兜底**。
 * 拒绝时按维度给出可区分的错误码与明细，调用方可以一眼看出是签署、契约状态
 * 还是执行面登记的问题，而不是笼统的权限拒绝或哈希不匹配。
 *
 * 这里只做收紧，不放宽任何既有校验：pin、ContractValidator、授权器都保持原样，
 * 本门判断发生在它们之后、任何页面动作之前。
 */
object A11yFlowGovernance {

    const val E_NOT_DELIVERABLE = "E_FLOW_CONTRACT_NOT_DELIVERABLE"
    const val E_UNSIGNED = "E_FLOW_CONTRACT_UNSIGNED"
    const val E_SIGNATURE_INVALID = "E_FLOW_CONTRACT_SIGNATURE_INVALID"
    const val E_SURFACE_UNAVAILABLE = "E_FLOW_SURFACE_UNAVAILABLE"
    const val E_CONTRACT_INVALID = "E_FLOW_CONTRACT_INVALID"

    private const val SIGNATURE_SCHEME = "canonical-json-sha256"
    private const val SIGNATURE_SCHEME_ED25519 = "ed25519"

    // pocket-agent 的 official Ed25519 公钥（与 contracts/ 的 key_id=pocket-official-2026 对应）。
    // 公钥可公开；私钥只在发布者本机。轮换密钥时同步替换此处与 contracts/。
    private val OFFICIAL_PUBLIC_KEY_PEM = """
        -----BEGIN PUBLIC KEY-----
        MCowBQYDK2VwAyEAGYHNsCzCkPlXX1RDlsJBmDb1HTGBgdFB+UGshSDxNS4=
        -----END PUBLIC KEY-----
    """.trimIndent()

    /**
     * 治理判定结果。[detail] 是附加到错误输出里的可读明细（JSONObject），
     * 永远包含每个维度的结论，便于调用方区分拒绝原因。
     */
    data class Verdict(
        val allowed: Boolean,
        val code: String? = null,
        val message: String = "",
        val detail: JSONObject? = null,
    ) {
        companion object {
            fun allow() = Verdict(allowed = true)
        }
    }

    /**
     * @param contractJson 与 pin 校验一致的契约原始文本
     * @param contractId 请求的契约 id
     * @param capability 请求的能力名
     * @param surfaceText `contracts/.execution-surface.json` 的文本；null 视为
     *   执行面不可读 → 失败关闭
     * @param writePolicy 当前宿主的写开关；未放行的写条目视为未登记（只读条目不受影响）
     */
    fun evaluate(
        contractJson: String,
        contractId: String,
        capability: String,
        surfaceText: String?,
        writePolicy: WritePolicy = WritePolicy.DENY_ALL,
        allowDegradedReadOnly: Boolean = false,
    ): Verdict {
        val root = runCatching { Json.parseToJsonElement(contractJson).jsonObject }.getOrNull()
            ?: return Verdict(false, E_CONTRACT_INVALID, "契约不是合法 JSON", null)
        return evaluate(root, contractId, capability, surfaceText, writePolicy, allowDegradedReadOnly)
    }

    fun evaluate(
        contract: JsonObject,
        contractId: String,
        capability: String,
        surfaceText: String?,
        writePolicy: WritePolicy = WritePolicy.DENY_ALL,
        allowDegradedReadOnly: Boolean = false,
    ): Verdict {
        val reasons = mutableListOf<String>()

        val cap = (contract["capabilities"] as? JsonArray)
            .orEmpty()
            .mapNotNull { it as? JsonObject }
            .firstOrNull { it.string("name") == capability }
        // 0.4.0 原语不是顶层 capability；从 engines.a11y.primitives 解析其
        // action_type/auth_level，仍按同一个执行面条目登记与校验。
        val primitiveSpec = if (cap == null && capability.startsWith("primitive:")) {
            val name = capability.removePrefix("primitive:")
            val primitives = ((contract["engines"] as? JsonObject)
                ?.get("a11y") as? JsonObject)
                ?.get("primitives") as? JsonObject
            primitives?.get(name) as? JsonObject
        } else {
            null
        }
        if (cap == null && primitiveSpec == null) {
            return Verdict(
                allowed = false,
                code = E_CONTRACT_INVALID,
                message = "契约未声明能力 $capability",
                detail = JSONObject()
                    .put("contract_id", contractId)
                    .put("capability", capability),
            )
        }
        val declaredActionType = cap?.string("action_type") ?: primitiveSpec?.string("action_type")
        val declaredAuthLevel = cap?.string("auth_level") ?: primitiveSpec?.string("auth_level")

        val status = contract.string("status").orEmpty()
        val deliverable = status == "deliverable"
        // 降级观察：只读能力在显式开关下可以在 degraded 契约上执行。
        // 降级要暂停的是写，不是看 —— 观察是修契约的唯一入口。
        val readOnlyRequest = declaredActionType?.lowercase() in setOf("read", "query")
        val degradedObservation =
            allowDegradedReadOnly && readOnlyRequest && status == "degraded"
        if (!deliverable && !degradedObservation) {
            reasons += "status=$status（要求 deliverable）"
        }

        val signature = contract["signature"] as? JsonObject
        val signatureProblem = when {
            signature == null -> "missing"
            else -> verifySignature(contract, signature)
        }
        if (signatureProblem != null) {
            reasons += when (signatureProblem) {
                "missing" -> "signature 缺失（契约未签署）"
                else -> "signature 校验失败：$signatureProblem"
            }
        }

        val surface = surfaceText?.let { runCatching { parseSurface(it, writePolicy) }.getOrNull() }
        val surfaceProblem: String = when {
            surfaceText == null -> "执行面资产不可读"
            surface == null -> "执行面解析失败（失败关闭）"
            else -> ""
        }
        var registered = false
        var surfaceCode: String? = null
        var surfaceReason: String? = null
        if (surface == null) {
            reasons += surfaceProblem
        } else {
            val registry = runCatching { ExecutionSurfaceRegistry(initialEntries = surface, writePolicy = writePolicy) }
                .getOrNull()
            if (registry == null) {
                reasons += "执行面包含非法条目（失败关闭）"
            } else {
                val domains = (contract["domains"] as? JsonArray)
                    ?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
                    ?.filter { it.isNotBlank() }
                    .orEmpty()
                val site = domains.firstOrNull()
                if (site == null) {
                    reasons += "契约缺少 domains，无法匹配执行面"
                } else {
                    val actionType = declaredActionType
                    val authLevel = declaredAuthLevel
                    if (actionType == null || authLevel == null) {
                        reasons += "能力缺少 action_type/auth_level，无法匹配执行面"
                    } else {
                        val evidenceHash = (contract["evidence"] as? JsonObject)?.string("hash")
                        val replayHash = (contract["replay"] as? JsonObject)?.string("evidence_hash")
                        val review = contract["review"] as? JsonObject
                        val reviewed = !review?.string("by").isNullOrBlank() &&
                            !review?.string("at").isNullOrBlank() &&
                            (review?.get("items") as? JsonArray)?.isNotEmpty() == true
                        val contractHash = ExecutionSurfaceRegistry.contractHash(contract.toString())
                        val decision = registry.check(
                            contractId = contractId,
                            site = site,
                            capability = capability,
                            authLevel = authLevel,
                            contractStatus = status,
                            actionType = actionType,
                            evidenceHash = evidenceHash,
                            replayEvidenceHash = replayHash,
                            reviewed = reviewed,
                            contractHash = contractHash,
                        )
                        registered = decision.allowed
                        surfaceCode = decision.code
                        surfaceReason = decision.reason
                        if (!decision.allowed) {
                            reasons += "执行面拒绝：${decision.code}（${decision.reason}）"
                        }
                    }
                }
            }
        }

        if (reasons.isEmpty()) return Verdict.allow()

        val code = when {
            !deliverable && !degradedObservation -> E_NOT_DELIVERABLE
            signatureProblem == "missing" -> E_UNSIGNED
            signatureProblem != null -> E_SIGNATURE_INVALID
            surfaceText == null || surface == null -> E_SURFACE_UNAVAILABLE
            !registered -> surfaceCode ?: "E_CAPABILITY_UNREGISTERED"
            else -> E_SURFACE_UNAVAILABLE
        }
        val detail = JSONObject()
            .put("contract_id", contractId)
            .put("capability", capability)
            .put("status", status)
            .put("deliverable", deliverable)
            .put("signed", signatureProblem == null)
            .put("registered", registered)
            .put("reasons", org.json.JSONArray(reasons))
        surfaceCode?.let { detail.put("surface_code", it) }
        surfaceReason?.let { detail.put("surface_reason", it) }
        return Verdict(
            allowed = false,
            code = code,
            message = "契约治理门拒绝：${reasons.joinToString("；")}",
            detail = detail,
        )
    }

    /** 返回 null 表示签名有效，否则返回问题描述。 */
    private fun verifySignature(contract: JsonObject, signature: JsonObject): String? {
        val scheme = signature.string("scheme")
        val signedBy = signature.string("signed_by")
        if (signedBy.isNullOrBlank()) return "signed_by 缺失"
        return when (scheme) {
            SIGNATURE_SCHEME_ED25519 -> {
                val check = ContractSignatureVerifier.verify(contract, OFFICIAL_PUBLIC_KEY_PEM)
                if (check.ok) null else "ed25519 ${check.reason}"
            }
            SIGNATURE_SCHEME -> {
                // 旧 scheme 只能防篡改、不防伪造；保留以兼容未迁移契约，新契约一律 ed25519。
                val expected = signature.string("sha256")
                if (expected.isNullOrBlank()) return "sha256 缺失"
                val unsigned = JsonObject(contract.filterKeys { it != "signature" })
                val actual = PocketContractCanonicalizer.sha256(PocketContractCanonicalizer.canonicalJson(unsigned))
                if (!actual.equals(expected, ignoreCase = true)) "内容哈希与签名不一致" else null
            }
            else -> "scheme=${scheme ?: "missing"}"
        }
    }

    /**
     * 用公开的 [ExecutionSurfaceEntry] 构造器解析执行面（Android 资产不是 File，
     * `ExecutionSurfaceRegistry.load(File)` 不可用）。任何条目非法即抛异常，
     * 由调用方按失败关闭处理。
     *
     * 写开关未放行的写条目在这里被丢弃（等同于未登记）：注册表构造器会对被
     * 拒绝的写条目抛 `E_SURFACE_WRITE_DISABLED`，若不丢弃，一条写条目就会让
     * 整张执行面（包括只读条目）失败关闭。
     */
    private fun parseSurface(
        text: String,
        writePolicy: WritePolicy,
    ): List<ExecutionSurfaceEntry> {
        val root = Json.parseToJsonElement(text).jsonObject
        val rows = root["entries"]?.jsonArray ?: JsonArray(emptyList())
        val entries = rows.map { element ->
            val obj = element as? JsonObject
                ?: throw IllegalArgumentException("execution-surface entry is not an object")
            ExecutionSurfaceEntry(
                contractId = obj.requireString("contract_id"),
                site = obj.requireString("site"),
                capability = obj.requireString("capability"),
                authLevel = obj.requireString("auth_level"),
                actionType = obj.requireString("action_type"),
                contractStatus = obj.requireString("contract_status"),
                evidenceHash = obj.string("evidence_hash"),
                replayEvidenceHash = obj.string("replay_evidence_hash"),
                reviewed = obj.requireBoolean("reviewed"),
                duplicateFree = obj.requireBoolean("duplicate_free"),
                contractHash = obj.string("contract_hash"),
            )
        }
        return ExecutionSurfaceRegistry.admissibleEntries(entries, writePolicy)
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.content


    private fun JsonObject.requireString(key: String): String =
        string(key)?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("execution-surface $key is missing")

    private fun JsonObject.requireBoolean(key: String): Boolean =
        string(key)?.toBooleanStrictOrNull()
            ?: throw IllegalArgumentException("execution-surface $key is not a boolean")
}
