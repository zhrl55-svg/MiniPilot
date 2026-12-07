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
    )

    override fun handle(request: NativeOffloadRequest): NativeOffloadResult {
        val args = RunArgs.parse(request.argv.drop(1))
            ?: return usage()
        if (!gate(request)) {
            return failure("E_FLOW_PERMISSION_DENIED", "a11y_flow_cli is not allowed", exit = 77)
        }
        if (args.contract != CONTRACT_ID || args.capability != CAPABILITY) {
            return failure("E_FLOW_CONTRACT_MISMATCH", "contract or capability is not pinned", exit = 3)
        }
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

    private data class RunArgs(val contract: String, val capability: String) {
        companion object {
            fun parse(args: List<String>): RunArgs? {
                if (args.firstOrNull() != "run") return null
                var contract: String? = null
                var capability: String? = null
                var index = 1
                while (index < args.size) {
                    when (val key = args[index]) {
                        "--contract" -> contract = args.getOrNull(++index)
                        "--capability" -> capability = args.getOrNull(++index)
                        "--json" -> Unit
                        else -> return null
                    }
                    index++
                }
                return if (contract.isNullOrBlank() || capability.isNullOrBlank()) null
                else RunArgs(contract, capability)
            }
        }
    }

    companion object {
        const val TOOL_NAME = "android-a11y-flow-cli"
        const val TOOL_PERMISSION = "a11y_flow_cli"
        const val CONTRACT_ID = "cn.meituan.waimai.quickapp"
        const val CAPABILITY = "browse_offers"
        const val PACKAGE_NAME = "com.huawei.fastapp"
        const val CONTRACT_ASSET = "contracts/drafts/cn.meituan.waimai.quickapp.json"
        const val CONTRACT_SHA256 = "5212972239b410cb7b39c596543d6d55cdbca13693a6482e35e49a55472d5fb5"
        const val LEDGER_RELATIVE_PATH = "pocket-agent/audit/ledger.jsonl"
        private const val GRANT_TTL_MS = 5 * 60 * 1000L
    }
}
