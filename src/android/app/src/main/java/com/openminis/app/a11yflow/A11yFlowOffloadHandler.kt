package com.openminis.app.a11yflow

import android.content.Context
import com.openminis.app.sandbox.NativeOffloadHandler
import com.openminis.app.sandbox.NativeOffloadRequest
import com.openminis.app.sandbox.NativeOffloadResult
import com.openminis.app.sandbox.offload.OffloadGate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.json.JSONArray
import org.json.JSONObject
import pocketagent.auth.ActionRequest
import pocketagent.auth.ActionType
import pocketagent.auth.AuditDraft
import pocketagent.auth.AuditKind
import pocketagent.auth.AuditLedger
import pocketagent.auth.AuthLevel
import pocketagent.auth.AuthorizationDecision
import pocketagent.auth.Authorizer
import pocketagent.auth.Grant
import pocketagent.auth.GrantSet
import pocketagent.auth.PrivacyFilter
import pocketagent.auth.RedlineList
import pocketagent.cli.A11yFlowAuthorizer
import pocketagent.core.contract.A11yFlowPlan
import pocketagent.core.contract.A11yFlowPlanParser
import pocketagent.core.contract.A11yFlowPlanParseResult
import pocketagent.core.contract.A11yFlowPolicy
import pocketagent.core.contract.A11yFlowStep
import pocketagent.core.contract.ContractValidator
import pocketagent.engines.a11y.A11yDriver
import pocketagent.engines.a11y.A11yFlowResult
import pocketagent.engines.a11y.A11yFlowRunner
import pocketagent.engines.a11y.A11ySnapshot
import pocketagent.engines.a11y.ExtractionResult
import pocketagent.engines.a11y.FlowStepEvent
import pocketagent.engines.a11y.OrderPageParser
import pocketagent.engines.a11y.QuickAppPageExtractor
import pocketagent.engines.a11y.ScopeGuard
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/**
 * B2 只读流程的宿主入口。固定契约 / 能力 / package / 启动 action，
 * 先过工具权限与契约 hash pin，再走任务级只读授权与逐步授权。
 */
class A11yFlowOffloadHandler(
    private val driver: A11yDriver,
    private val gate: (NativeOffloadRequest) -> Boolean,
    private val contractLoader: () -> ByteArray,
    private val addressLoader: () -> String?,
    private val auditWriter: (AuditDraft) -> Unit,
    private val evidenceWriter: (String, String) -> Unit,
    /** 审计账本行读取；用于 checkout 的日累计校验（不可读时按 0 计入并失败关闭）。 */
    private val ledgerLines: () -> List<String> = { emptyList() },
    private val decision: (ActionRequest, GrantSet, RedlineList) -> AuthorizationDecision =
        { request, grants, redlines -> Authorizer.check(request, grants, redlines) },
    private val extractor: (A11ySnapshot, String, String) -> ExtractionResult =
        { snapshot, title, address -> QuickAppPageExtractor.extractOffers(snapshot, title, address) },
    private val clock: () -> Long = System::currentTimeMillis,
) : NativeOffloadHandler {

    constructor(context: Context) : this(
        driver = MinisA11yDriver(context),
        gate = { OffloadGate.allow(TOOL_PERMISSION, TOOL_NAME, it) },
        contractLoader = { context.assets.open(CONTRACT_ASSET).readBytes() },
        addressLoader = { A11yFlowDebugRpc.readAddress(context).getOrNull() },
        auditWriter = {
            AuditLedger(File(context.filesDir, LEDGER_RELATIVE_PATH)).append(it)
        },
        evidenceWriter = { runId, json ->
            File(context.filesDir, "a11y_flow/evidence/$runId.json").apply {
                parentFile?.mkdirs()
                writeText(json, Charsets.UTF_8)
            }
        },
        ledgerLines = {
            File(context.filesDir, LEDGER_RELATIVE_PATH).takeIf { it.isFile }?.readLines().orEmpty()
        },
    )

    override fun handle(request: NativeOffloadRequest): NativeOffloadResult {
        val args = RunArgs.parse(request.argv.drop(1))
            ?: return usage()
        if (!gate(request)) {
            return failure("E_FLOW_PERMISSION_DENIED", "a11y_flow_cli is not allowed", exit = 77)
        }
        if (args.contract != CONTRACT_ID) {
            return failure("E_FLOW_CONTRACT_MISMATCH", "contract is not pinned", exit = 3)
        }
        val capSpec = CAPABILITIES[args.capability]
            ?: return failure("E_FLOW_CONTRACT_MISMATCH", "unknown capability", exit = 3)
        val raw = runCatching { contractLoader() }.getOrElse {
            return failure("E_FLOW_CONTRACT_INVALID", "contract asset is missing", exit = 3)
        }
        val sha = sha256(raw)
        if (!sha.equals(CONTRACT_SHA256, ignoreCase = true)) {
            return failure("E_FLOW_CONTRACT_MISMATCH", "contract hash is not pinned", exit = 3)
        }
        val text = raw.toString(Charsets.UTF_8)
        val root = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrElse {
            return failure("E_FLOW_CONTRACT_INVALID", "contract is not valid json", exit = 3)
        }
        val version = root["version"]?.jsonPrimitive?.content.orEmpty()
        val engine = root["engines"]?.jsonObject?.get("a11y")?.jsonObject
            ?: return failure("E_FLOW_CONTRACT_INVALID", "contract has no a11y engine", exit = 3)
        val report = ContractValidator.validate(text)
        if (!report.ok) {
            return failure("E_FLOW_CONTRACT_INVALID", "contract validation failed", exit = 3)
        }
        if (args.capability != CAPABILITY) {
            return handleOrderCapability(args, capSpec, root, version, sha, request)
        }
        val plan = when (val parsed = A11yFlowPlanParser.parse(engine)) {
            is A11yFlowPlanParseResult.Ok -> parsed.plan
            is A11yFlowPlanParseResult.Failed -> {
                return failure("E_FLOW_CONTRACT_INVALID", "a11y flow parse failed: ${parsed.code}", exit = 3)
            }
        }
        val address = addressLoader()
            ?: return failure("E_FLOW_ADDRESS_MISSING", "address hint is missing", exit = 3)
        val runId = "a11y-" + UUID.randomUUID().toString().take(8)
        val taskId = runId
        val grant = Grant(
            contracts = setOf(CONTRACT_ID),
            actions = setOf(ActionType.READ),
            maxAmount = 0L,
            remainingCount = 1,
            expiresAtEpochMs = clock() + GRANT_TTL_MS,
            scope = "task:$taskId",
        )
        val authorizer = A11yFlowAuthorizer(
            contractId = CONTRACT_ID,
            capability = CAPABILITY,
            policy = A11yFlowPolicy(),
            grants = GrantSet(listOf(grant)),
            taskId = taskId,
            contractVersion = version,
            nowEpochMs = clock,
            authorizer = decision,
        )
        if (!authorizer.authorizeCapability()) {
            return auditedFailure(
                runId = runId,
                code = "E_FLOW_UNAUTHORIZED",
                message = "capability authorization was denied",
                exit = 4,
                events = emptyList(),
                sessionId = request.sessionId,
            )
        }

        val started = System.nanoTime()
        val events = mutableListOf<FlowStepEvent>()
        val flowPlan = plan.withGestureFallbackForTrustedTap()
        val runner = A11yFlowRunner(
            driver = driver,
            scopeGuard = ScopeGuard(setOf(PACKAGE_NAME)),
            stepAuthorizer = authorizer::authorizeStep,
            stepObserver = { events += it },
        )
        val result = runner.run(PACKAGE_NAME, flowPlan)
        val elapsed = (System.nanoTime() - started) / 1_000_000

        val (snapshot, offers, error) = when (result) {
            is A11yFlowResult.Reached -> when (
                val extracted = extractor(
                    result.snapshot,
                    plan.extract?.expectedTitle.orEmpty(),
                    address,
                )
            ) {
                is ExtractionResult.Ok -> Triple(result.snapshot, extracted.result.offers, null)
                is ExtractionResult.Failed -> Triple(
                    result.snapshot,
                    emptyList(),
                    extracted.code to plan.steps.lastIndex,
                )
            }
            is A11yFlowResult.Failed -> Triple(null, emptyList(), result.code to result.stepIndex)
        }

        val transcript = if (error == null) {
            successJson(
                runId = runId,
                sha = sha,
                elapsed = elapsed,
                events = events,
                offers = offers,
                snapshot = snapshot,
            )
        } else {
            failureJson(
                code = error.first.substringBefore(':'),
                message = error.first.substringAfter(':', "").ifBlank { "flow failed" },
                stepIndex = error.second,
            )
        }
        val exit = if (error == null) 0 else 4
        val audited = auditedFailure(
            runId = runId,
            code = error?.first?.substringBefore(':') ?: "OK",
            message = error?.first ?: "ok",
            exit = exit,
            events = events,
            sessionId = request.sessionId,
            output = transcript,
        )
        if (audited.exitCode != 0) return audited
        runCatching { evidenceWriter(runId, transcript) }.getOrElse {
            return NativeOffloadResult(
                5,
                failureJson("E_FLOW_EVIDENCE_WRITE_FAILED", "evidence could not be written", null),
            )
        }
        return NativeOffloadResult(0, transcript)
    }

    /** v0.2 订单能力：参数校验 → 日累计 → 授权 → 流程 → 结果/证据。 */
    private fun handleOrderCapability(
        args: RunArgs,
        spec: CapSpec,
        root: kotlinx.serialization.json.JsonObject,
        version: String,
        sha: String,
        request: NativeOffloadRequest,
    ): NativeOffloadResult {
        val runId = "a11y-" + UUID.randomUUID().toString().take(8)
        val taskId = runId
        val params = args.params.toMutableMap()
        val missing = spec.requiredParams - params.keys
        if (missing.isNotEmpty() ||
            (params["keyword"]?.length ?: 0) > 32 ||
            (params["product_title"]?.length ?: 0) > 64
        ) {
            return failure(
                "E_FLOW_PARAM_INVALID",
                "required params: ${spec.requiredParams.joinToString(",")}",
                exit = 3,
            )
        }
        val declaredParams = capabilityParams(root, args.capability)
        if (!declaredParams.containsAll(params.keys)) {
            return failure("E_FLOW_PARAM_INVALID", "unknown params", exit = 3)
        }
        if (args.capability == "checkout_to_payment") {
            val maxYuan = params["max_amount"]?.toDoubleOrNull()
                ?: return failure("E_FLOW_PARAM_INVALID", "max_amount must be numeric", exit = 3)
            if (maxYuan <= 0 || maxYuan > MAX_SINGLE_YUAN) {
                return failure("E_FLOW_AMOUNT_EXCEEDED", "max_amount must be 0 < x <= 50", exit = 4)
            }
            val remaining = DAILY_LIMIT_CENTS - dailySpentCents()
            if (remaining <= 0) {
                return orderTrace(runId, args.capability, spec, "E_FLOW_DAILY_LIMIT", 4,
                    emptyList(), request.sessionId, failureJson("E_FLOW_DAILY_LIMIT", "daily limit reached", null))
            }
            val effective = minOf((maxYuan * 100).toLong(), remaining)
            params["max_amount"] = "%.2f".format(effective / 100.0)
        }
        val engine = root["engines"]?.jsonObject?.get(spec.engineKey)?.jsonObject
            ?: return failure("E_FLOW_CONTRACT_INVALID", "engine ${spec.engineKey} missing", exit = 3)
        val plan = when (val parsed = A11yFlowPlanParser.parse(engine, declaredParams)) {
            is A11yFlowPlanParseResult.Ok -> parsed.plan
            is A11yFlowPlanParseResult.Failed ->
                return failure("E_FLOW_CONTRACT_INVALID", "a11y flow parse failed: ${parsed.code}", exit = 3)
        }
        val grant = Grant(
            contracts = setOf(CONTRACT_ID),
            actions = setOf(spec.action),
            maxAmount = spec.maxAmountCents,
            remainingCount = 1,
            expiresAtEpochMs = clock() + GRANT_TTL_MS,
            scope = "task:$taskId",
        )
        val authorizer = A11yFlowAuthorizer(
            contractId = CONTRACT_ID,
            capability = args.capability,
            policy = ORDER_POLICY,
            grants = GrantSet(listOf(grant)),
            taskId = taskId,
            contractVersion = version,
            actionType = spec.action,
            requiredLevel = spec.level,
            acceptConfirmation = true,
            params = params,
            nowEpochMs = clock,
            authorizer = decision,
        )
        if (!authorizer.authorizeCapability()) {
            return orderTrace(runId, args.capability, spec, "E_FLOW_UNAUTHORIZED", 4,
                emptyList(), request.sessionId,
                failureJson("E_FLOW_UNAUTHORIZED", "capability authorization was denied", null))
        }

        val events = mutableListOf<FlowStepEvent>()
        val runner = A11yFlowRunner(
            driver = driver,
            scopeGuard = ScopeGuard(setOf(PACKAGE_NAME)),
            stepAuthorizer = authorizer::authorizeStep,
            stepObserver = { events += it },
        )
        val started = System.nanoTime()
        val result = runner.run(PACKAGE_NAME, plan.withGestureFallbackForOrder(), params)
        val elapsed = (System.nanoTime() - started) / 1_000_000
        if (result is A11yFlowResult.Failed) {
            return orderTrace(runId, args.capability, spec, result.code, 4, events, request.sessionId,
                failureJson(result.code, result.reason?.wireName ?: "order flow failed", result.stepIndex))
        }
        val snapshot = (result as A11yFlowResult.Reached).snapshot
        val data = JSONObject()
            .put("run_id", runId)
            .put("contract_id", CONTRACT_ID)
            .put("capability", args.capability)
            .put("contract_sha256", sha)
            .put("device_api", driver.androidApiLevel())
            .put("elapsed_ms", elapsed)
            .put("steps", stepsJson(events))
        var amountCents: Int? = null
        when (args.capability) {
            "add_to_cart" -> {
                val cart = OrderPageParser.cartTotalCents(snapshot)
                    ?: return orderTrace(runId, args.capability, spec, "E_FLOW_CART_UNREADABLE", 4,
                        events, request.sessionId,
                        failureJson("E_FLOW_CART_UNREADABLE", "cart total is unreadable", null))
                data.put("product", params["product_title"])
                data.put("cart_total_cents", cart)
                OrderPageParser.minOrderGapCents(snapshot)?.let { data.put("min_order_gap_cents", it) }
            }
            "checkout_to_payment" -> {
                val amount = OrderPageParser.checkoutAmountCents(snapshot)
                    ?: return orderTrace(runId, args.capability, spec, "E_FLOW_AMOUNT_UNREADABLE", 4,
                        events, request.sessionId,
                        failureJson("E_FLOW_AMOUNT_UNREADABLE", "payment amount is unreadable", null))
                amountCents = amount
                data.put("amount_cents", amount).put("payment_page", true)
                val cancelPlan = parseCancelPlan(root)
                    ?: return orderTrace(runId, args.capability, spec, "E_FLOW_CANCEL_FAILED", 4,
                        events, request.sessionId,
                        failureJson("E_FLOW_CANCEL_FAILED", "cancel flow is missing", null))
                val cancelResult = A11yFlowRunner(
                    driver = driver,
                    scopeGuard = ScopeGuard(setOf(PACKAGE_NAME)),
                    stepAuthorizer = authorizer::authorizeStep,
                    stepObserver = { events += it },
                ).run(PACKAGE_NAME, cancelPlan.withGestureFallbackForOrder(), emptyMap())
                if (cancelResult is A11yFlowResult.Failed) {
                    return orderTrace(runId, args.capability, spec, "E_FLOW_CANCEL_FAILED", 4,
                        events, request.sessionId,
                        failureJson("E_FLOW_CANCEL_FAILED", "cancel failed; human required", null))
                }
                data.put("cancelled", true)
            }
            "cancel_unpaid_order" -> data.put("status", "cancelled")
        }
        data.put("evidence", JSONObject().put("snapshot_sha256", snapshotDigest(snapshot)))
        val transcript = JSONObject().put("ok", true).put("data", data).toString()
        val traceResult = if (amountCents != null) "OK amount=$amountCents" else "OK"
        val audited = orderTrace(runId, args.capability, spec, traceResult, 0, events, request.sessionId, transcript)
        if (audited.exitCode != 0) return audited
        runCatching { evidenceWriter(runId, transcript) }.getOrElse {
            return NativeOffloadResult(
                5,
                failureJson("E_FLOW_EVIDENCE_WRITE_FAILED", "evidence could not be written", null),
            )
        }
        return NativeOffloadResult(0, transcript)
    }

    /** 订单能力的 TRACE 审计：记录真实动作类型/级别与结果（金额编码在 result 中）。 */
    private fun orderTrace(
        runId: String,
        capability: String,
        spec: CapSpec,
        result: String,
        exit: Int,
        events: List<FlowStepEvent>,
        sessionId: String?,
        output: String,
    ): NativeOffloadResult {
        val draft = AuditDraft(
            ts = clock(),
            sessionId = sessionId ?: "a11y-flow",
            contractId = CONTRACT_ID,
            actionType = spec.action,
            paramsDigest = PrivacyFilter.digest(
                buildList {
                    add(CONTRACT_ID)
                    add(capability)
                    events.forEach { add("${it.index}:${it.op}:${it.code ?: "ok"}") }
                    add(result)
                }.joinToString("\u0001"),
            ),
            beforeHash = PrivacyFilter.digest("before:$runId"),
            afterHash = PrivacyFilter.digest("after:$runId:$result"),
            authLevel = spec.level,
            approvalRef = null,
            result = result,
            reversible = false,
            auditKind = AuditKind.TRACE,
            scope = "task",
            taskId = runId,
        )
        val audited = runCatching { auditWriter(draft) }.isSuccess
        if (!audited) {
            return NativeOffloadResult(
                5,
                failureJson("E_AUDIT_WRITE_FAILED", "audit ledger could not be written", null),
            )
        }
        return NativeOffloadResult(exit, output)
    }

    private fun dailySpentCents(): Long {
        val startOfDay = java.time.LocalDate.now()
            .atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val json = Json { ignoreUnknownKeys = true }
        return ledgerLines().sumOf { line ->
            runCatching {
                val obj = json.parseToJsonElement(line).jsonObject
                val ts = obj["ts"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
                val kind = obj["audit_kind"]?.jsonPrimitive?.content
                val contract = obj["contract_id"]?.jsonPrimitive?.content
                val result = obj["result"]?.jsonPrimitive?.content.orEmpty()
                if (ts >= startOfDay && kind == "TRACE" && contract == CONTRACT_ID &&
                    result.startsWith("OK amount=")
                ) {
                    result.removePrefix("OK amount=").toLongOrNull() ?: 0L
                } else {
                    0L
                }
            }.getOrDefault(0L)
        }
    }

    private fun capabilityParams(
        root: kotlinx.serialization.json.JsonObject,
        capability: String,
    ): Set<String> {
        val caps = root["capabilities"] as? kotlinx.serialization.json.JsonArray ?: return emptySet()
        val cap = caps.mapNotNull { it as? kotlinx.serialization.json.JsonObject }
            .firstOrNull { it["name"]?.jsonPrimitive?.content == capability }
            ?: return emptySet()
        return (cap["params"] as? kotlinx.serialization.json.JsonObject)?.keys ?: emptySet()
    }

    private fun parseCancelPlan(root: kotlinx.serialization.json.JsonObject): A11yFlowPlan? {
        val engine = root["engines"]?.jsonObject?.get("a11y_cancel")?.jsonObject ?: return null
        return (A11yFlowPlanParser.parse(engine, capabilityParams(root, "cancel_unpaid_order"))
            as? A11yFlowPlanParseResult.Ok)?.plan
    }

    private fun stepsJson(events: List<FlowStepEvent>): JSONArray {
        val steps = JSONArray()
        events.forEach {
            steps.put(
                JSONObject()
                    .put("index", it.index)
                    .put("op", it.op)
                    .put("status", it.status)
                    .put("elapsed_ms", it.elapsedMs)
                    .apply { it.code?.let { code -> put("code", code) } },
            )
        }
        return steps
    }

    private fun A11yFlowPlan.withGestureFallbackForOrder(): A11yFlowPlan = copy(
        steps = steps.map { step ->
            when (step) {
                is A11yFlowStep.TapText -> step.copy(allowGestureFallback = true)
                is A11yFlowStep.TapTextParam -> step.copy(allowGestureFallback = true)
                else -> step
            }
        },
    )

    private fun auditedFailure(
        runId: String,
        code: String,
        message: String,
        exit: Int,
        events: List<FlowStepEvent>,
        sessionId: String?,
        output: String? = null,
    ): NativeOffloadResult {
        val draft = AuditDraft(
            ts = clock(),
            sessionId = sessionId ?: "a11y-flow",
            contractId = CONTRACT_ID,
            actionType = ActionType.READ,
            paramsDigest = PrivacyFilter.digest(
                buildList {
                    add(CONTRACT_ID)
                    add(CAPABILITY)
                    events.forEach { add("${it.index}:${it.op}:${it.code ?: "ok"}") }
                    add(code)
                }.joinToString("\u0001"),
            ),
            beforeHash = PrivacyFilter.digest("before:$runId"),
            afterHash = PrivacyFilter.digest("after:$runId:$code"),
            authLevel = AuthLevel.L0,
            approvalRef = null,
            result = code,
            reversible = true,
            auditKind = AuditKind.TRACE,
            scope = "task",
            taskId = runId,
        )
        val audited = runCatching { auditWriter(draft) }.isSuccess
        if (!audited) {
            return NativeOffloadResult(
                5,
                failureJson("E_AUDIT_WRITE_FAILED", "audit ledger could not be written", null),
            )
        }
        return NativeOffloadResult(exit, output ?: failureJson(code, message, null))
    }

    private fun successJson(
        runId: String,
        sha: String,
        elapsed: Long,
        events: List<FlowStepEvent>,
        offers: List<pocketagent.engines.a11y.QuickAppOffer>,
        snapshot: A11ySnapshot?,
    ): String {
        val steps = JSONArray()
        events.forEach {
            steps.put(
                JSONObject()
                    .put("index", it.index)
                    .put("op", it.op)
                    .put("status", it.status)
                    .put("elapsed_ms", it.elapsedMs)
                    .apply { it.code?.let { code -> put("code", code) } },
            )
        }
        val offerArray = JSONArray()
        offers.forEach {
            offerArray.put(JSONObject().put("shop", it.shop).put("title", it.title).put("price", it.price))
        }
        val data = JSONObject()
            .put("run_id", runId)
            .put("contract_id", CONTRACT_ID)
            .put("capability", CAPABILITY)
            .put("contract_sha256", sha)
            .put("device_api", driver.androidApiLevel())
            .put("elapsed_ms", elapsed)
            .put("steps", steps)
            .put("offers", offerArray)
            .put(
                "evidence",
                JSONObject()
                    .put("snapshot_sha256", snapshotDigest(snapshot))
                    .put("address_present", true)
                    .put("login_wall", false),
            )
        return JSONObject().put("ok", true).put("data", data).toString()
    }

    private fun snapshotDigest(snapshot: A11ySnapshot?): String {
        if (snapshot == null) return PrivacyFilter.digest("no-snapshot")
        return PrivacyFilter.digest(
            snapshot.nodes.joinToString("|") {
                listOf(it.id, it.text, it.description, it.resourceId, it.bounds).joinToString("\u0001")
            },
        )
    }

    private fun failureJson(code: String, message: String, stepIndex: Int?): String {
        val error = JSONObject().put("code", code).put("message", message)
        stepIndex?.let { error.put("step_index", it) }
        return JSONObject().put("ok", false).put("error", error).toString()
    }

    private fun failure(code: String, message: String, exit: Int): NativeOffloadResult =
        NativeOffloadResult(exit, failureJson(code, message, null))

    private fun usage(): NativeOffloadResult =
        NativeOffloadResult(2, "usage: android-a11y-flow-cli run --contract <id> --capability browse_offers --json\n")

    private fun A11yFlowPlan.withGestureFallbackForTrustedTap(): A11yFlowPlan = copy(
        steps = steps.map { step ->
            if (step is A11yFlowStep.TapText) step.copy(allowGestureFallback = true) else step
        },
    )

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private data class RunArgs(
        val contract: String,
        val capability: String,
        val params: Map<String, String>,
    ) {
        companion object {
            fun parse(args: List<String>): RunArgs? {
                if (args.firstOrNull() != "run") return null
                var contract: String? = null
                var capability: String? = null
                val params = linkedMapOf<String, String>()
                var index = 1
                while (index < args.size) {
                    when (val key = args[index]) {
                        "--contract" -> contract = args.getOrNull(++index)
                        "--capability" -> capability = args.getOrNull(++index)
                        "--param" -> {
                            val pair = args.getOrNull(++index) ?: return null
                            val sep = pair.indexOf('=')
                            if (sep <= 0) return null
                            params[pair.substring(0, sep)] = pair.substring(sep + 1)
                        }
                        "--json" -> Unit
                        else -> return null
                    }
                    index++
                }
                return if (contract.isNullOrBlank() || capability.isNullOrBlank()) null
                else RunArgs(contract, capability, params)
            }
        }
    }

    private data class CapSpec(
        val engineKey: String,
        val action: ActionType,
        val level: AuthLevel,
        val requiredParams: Set<String>,
        val maxAmountCents: Long = 0L,
    )

    companion object {
        const val TOOL_NAME = "android-a11y-flow-cli"
        const val TOOL_PERMISSION = "a11y_flow_cli"
        const val CONTRACT_ID = "cn.meituan.waimai.quickapp"
        const val CAPABILITY = "browse_offers"
        const val PACKAGE_NAME = "com.huawei.fastapp"
        const val CONTRACT_ASSET = "contracts/drafts/cn.meituan.waimai.quickapp.json"
        const val CONTRACT_SHA256 = "6161a8383f89276c5bcf8f47cc39bf792243ba99de21e9f9aad68a0381ae70d9"
        const val LEDGER_RELATIVE_PATH = "pocket-agent/audit/ledger.jsonl"
        private const val GRANT_TTL_MS = 5 * 60 * 1000L
        private const val MAX_SINGLE_YUAN = 50.0
        private const val DAILY_LIMIT_CENTS = 10_000L

        /** 订单能力 → 契约引擎/动作/级别/必填参数；参数上限由 handler 校验。 */
        private val CAPABILITIES: Map<String, CapSpec> = mapOf(
            "browse_offers" to CapSpec("a11y", ActionType.READ, AuthLevel.L0, emptySet()),
            "add_to_cart" to CapSpec(
                "a11y_add_cart", ActionType.FILL, AuthLevel.L2,
                setOf("keyword", "product_title"),
            ),
            "checkout_to_payment" to CapSpec(
                "a11y_checkout", ActionType.SUBMIT, AuthLevel.L2,
                setOf("keyword", "product_title", "max_amount"), maxAmountCents = 5000L,
            ),
            "cancel_unpaid_order" to CapSpec(
                "a11y_cancel", ActionType.SUBMIT, AuthLevel.L2, emptySet(),
            ),
        )

        val ORDER_POLICY = A11yFlowPolicy(
            allowedTapTexts = setOf(
                "美团外卖", "请输入商家或商品名称", "搜索", "更多", "重新进入",
                "去结算", "提交订单", "取消订单", "关闭",
            ),
        )
    }
}
