package com.openminis.app.a11yflow

import android.content.Context
import com.openminis.app.accessibility.MinisAccessibilityService
import com.openminis.app.sandbox.NativeOffloadHandler
import com.openminis.app.sandbox.NativeOffloadRequest
import com.openminis.app.sandbox.NativeOffloadResult
import com.openminis.app.sandbox.offload.OffloadGate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.doubleOrNull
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
import pocketagent.auth.PaymentLimits
import pocketagent.auth.RedlineList
import pocketagent.cli.A11yFlowAuthorizer
import pocketagent.core.contract.A11yFlowPlan
import pocketagent.core.contract.A11yFlowStep
import pocketagent.core.contract.A11yFlowPlanParser
import pocketagent.core.contract.A11yFlowPlanParseResult
import pocketagent.core.contract.A11yFlowPolicy
import pocketagent.core.contract.A11yPrimitiveOp
import pocketagent.core.contract.A11yPrimitiveSpec
import pocketagent.core.contract.A11yPrimitivesParseResult
import pocketagent.core.contract.A11yPrimitivesParser
import pocketagent.core.contract.ContractValidator
import pocketagent.engines.a11y.A11yDriver
import pocketagent.engines.a11y.A11yFailureReason
import pocketagent.engines.a11y.A11yFlowResult
import pocketagent.engines.a11y.A11yFlowRunner
import pocketagent.engines.a11y.A11ySnapshot
import pocketagent.engines.a11y.AddedProduct
import pocketagent.engines.a11y.ExtractionResult
import pocketagent.engines.a11y.FlowStepEvent
import pocketagent.engines.a11y.OrderPageParser
import pocketagent.engines.a11y.PageModel
import pocketagent.engines.a11y.PageModelReader
import pocketagent.engines.a11y.PrimitiveResult
import pocketagent.engines.a11y.PrimitiveRunner
import pocketagent.engines.a11y.ProductRef
import pocketagent.engines.a11y.QuickAppPageExtractor
import pocketagent.engines.a11y.ScopeGuard
import pocketagent.engines.a11y.SelectedProduct
import pocketagent.engines.a11y.SensitivePageGuard
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import java.util.UUID

/**
 * B2 只读流程的宿主入口。固定契约 / 能力 / package / 启动 action，
 * 先过工具权限与契约 hash pin，再走任务级只读授权与逐步授权。
 */
class A11yFlowOffloadHandler(
    private val driver: A11yDriver,
    private val gate: (NativeOffloadRequest) -> Boolean,
    /** 按契约 id 加载资产。不再只认某一个站点；id 的合法性在 handle 里单独校验。 */
    private val contractLoader: (String) -> ByteArray?,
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
    /**
     * 执行面文本（`contracts/.execution-surface.json`）。默认从 assets 读取；
     * 读取失败返回 null，治理门按失败关闭拒绝。测试可注入。
     */
    private val surfaceLoader: () -> String? = { null },
    /** 治理判定；默认 [A11yFlowGovernance.evaluate]（未签/未登记一律拒绝）。 */
    private val governance: (String, String, String, String?, pocketagent.core.contract.WritePolicy, Boolean) -> A11yFlowGovernance.Verdict =
        { contractJson, contractId, capability, surfaceText, policy, allowDegradedReadOnly ->
            A11yFlowGovernance.evaluate(
                contractJson, contractId, capability, surfaceText, policy, allowDegradedReadOnly,
            )
        },
    /**
     * 写能力开关（G1 的宿主前置闸）。默认关闭、白名单为空；判断发生在治理门
     * 之前、任何页面动作之前。默认从 App 私有目录读取，测试可注入。
     */
    // 普通写能力不再有"用户开关"这一层：能走到这里的调用，授权已经在
    // 运行时决定过了（用户要求，或用户当场确认）。治理门只回答"这次调用
    // 有没有被批准"，不再回答"用户有没有打开某个后台开关"。
    private val writeSwitchLoader: () -> WriteSwitch = { WriteSwitch.PERMIT_ALL },
    /**
     * 支付渠道免密单笔限额（分）。null 表示本次动作不经过免密支付（例如
     * checkout_to_confirm 只到确认页）。宿主暂未接入真实渠道读取，保留 seam；
     * 真正支付的渠道约束仍由 [pocketagent.auth.PaymentGate] 四条件判定。
     */
    private val channelLimitCents: () -> Long? = { null },
    /**
     * 跨入口共享的设备屏幕锁。默认使用进程级单例；调用方若已持有
     * [DeviceExecutionLock]（如 PocketAgentRuntime），必须传入 [NoOpScreenLock]
     * 避免自锁。
     */
    private val deviceLock: ScreenLock = DeviceExecutionLock,
    /**
     * [JR-05] 会话守卫注入点。生产默认组合触摸 epoch、显式取消标志与会话 TTL；
     * 测试可直接注入，无需真实 AccessibilityService。
     */
    private val sessionGuard: (() -> A11yFailureReason?)? = null,
) : NativeOffloadHandler {

    /**
     * 当前请求的契约 id。所有账本/交接都用它，不再写死某一份契约。
     * handle 加锁串行执行，offload 调用本来就是单条命令一次进程内执行。
     */
    @Volatile
    private var activeContractId: String = CONTRACT_ID

    @Volatile
    private var activeCapability: String = CAPABILITY

    /** [JR-05] 当前会话守卫，在 handle 拿到设备锁后初始化，执行路径只读。 */
    @Volatile
    private var activeSessionGuard: () -> A11yFailureReason? = { null }

    /**
     * @param writeSwitch 本次调用的写开关。为 null 时读常驻开关（调试 RPC 的
     * 老路径）。治理运行时会把「用户当场点的那一下」作为一次性授权传进来，
     * 这样一次写不再依赖一个后台常驻开关先被谁打开。
     */
    constructor(
        context: Context,
        writeSwitch: WriteSwitch? = null,
        deviceLock: ScreenLock = DeviceExecutionLock,
    ) : this(
        driver = MinisA11yDriver(context),
        gate = { OffloadGate.allow(TOOL_PERMISSION, TOOL_NAME, it) },
        contractLoader = { id -> loadContractAsset(context, id) },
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
        surfaceLoader = { readSurfaceAsset(context) },
        writeSwitchLoader = { writeSwitch ?: WriteSwitch.PERMIT_ALL },
        deviceLock = deviceLock,
    )

    /**
     * 设备屏幕锁保护整个 handle 执行：拿不到锁立即返回 E_DEVICE_BUSY，
     * 不触碰 driver；成功则在 finally 中释放。
     *
     * [JR-09] 点击位置叠加层也在这里统一兜底：所有调用方（NativeOffloadServer、
     * 调试 RPC、PocketAgentRuntime.a11yOutcome）无论成功/失败都会清理；
     * AgentPointerOverlay.hide() 幂等，各入口自己的 finally 可以保留。
     */
    override fun handle(request: NativeOffloadRequest): NativeOffloadResult {
        val token = deviceLock.tryAcquireOwned("a11yflow")
            ?: return failure("E_DEVICE_BUSY", "another screen task is running", exit = 75)
        try {
            activeSessionGuard = sessionGuard ?: defaultSessionGuard()
            return handleLocked(request)
        } finally {
            deviceLock.release(token)
            A11yInterruptPrompt.hideIfShowing()
            AgentPointerOverlay.hide()
        }
    }

    /**
     * [JR-05] 默认会话守卫：触摸代数变化时弹窗询问是否停止，选择继续则
     * 吸收触摸后继续；显式取消与 TTL 超时仍直接终止。
     * startTouchEpoch 与 deadline 在持锁后采样，避免排队等待期间被误判。
     */
    private fun defaultSessionGuard(): () -> A11yFailureReason? {
        val guard = A11ySessionGuard(
            touchEpoch = { MinisAccessibilityService.getInstance()?.touchEpoch() ?: 0L },
            cancelRequested = { DeviceExecutionLock.isCancelRequested() },
            clock = clock,
            deadlineMs = clock() + FLOW_TTL_MS,
            askUser = { timeoutMs -> A11yInterruptPrompt.ask(timeoutMs) },
        )
        return { guard.evaluate() }
    }

    /**
     * [JR-05] 所有流程 runner 的统一构造点：确保每一步的 GuardedA11yEngine
     * 都带同一个会话守卫，不会因新增入口而遗漏。
     */
    private fun newRunner(
        stepAuthorizer: (Int, pocketagent.core.contract.A11yFlowStep, pocketagent.engines.a11y.A11yIntent) -> Boolean,
        events: MutableList<FlowStepEvent>,
    ): A11yFlowRunner = A11yFlowRunner(
        driver = driver,
        scopeGuard = ScopeGuard(setOf(PACKAGE_NAME)),
        stepAuthorizer = stepAuthorizer,
        stepObserver = { events += it },
        sessionGuard = activeSessionGuard,
    )

    private fun handleLocked(request: NativeOffloadRequest): NativeOffloadResult {
        if (!gate(request)) {
            return failure("E_FLOW_PERMISSION_DENIED", "a11y_flow_cli is not allowed", exit = 77)
        }
        if (request.argv.drop(1).firstOrNull() == "primitive") {
            return handlePrimitive(request)
        }
        val args = RunArgs.parse(request.argv.drop(1))
            ?: return usage()
        if (!CONTRACT_ID_PATTERN.matches(args.contract)) {
            return failure("E_FLOW_CONTRACT_INVALID", "invalid contract id", exit = 3)
        }
        activeContractId = args.contract
        activeCapability = args.capability
        val raw = contractLoader(args.contract)
            ?: return failure("E_FLOW_CONTRACT_INVALID", "contract asset is missing", exit = 3)
        val sha = sha256(raw)
        // 历史单契约 pin 只对美团保留；其他契约的可信度由 Ed25519 签名 +
        // 执行面登记的 contract_hash 在治理门里逐项核对，不在这里写死 hash。
        if (args.contract == CONTRACT_ID && !sha.equals(CONTRACT_SHA256, ignoreCase = true)) {
            return failure("E_FLOW_CONTRACT_MISMATCH", "contract hash is not pinned", exit = 3)
        }
        val text = raw.toString(Charsets.UTF_8)
        val root = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrElse {
            return failure("E_FLOW_CONTRACT_INVALID", "contract is not valid json", exit = 3)
        }
        val capSpec = capSpecFromContract(root, args.capability)
            ?: return failure("E_FLOW_CONTRACT_MISMATCH", "unknown capability", exit = 3)
        val version = root["version"]?.jsonPrimitive?.content.orEmpty()
        val engine = root["engines"]?.jsonObject?.get(capSpec.engineKey)?.jsonObject
            ?: return failure("E_FLOW_CONTRACT_INVALID", "contract has no ${capSpec.engineKey} engine", exit = 3)
        val report = ContractValidator.validate(text)
        if (!report.ok) {
            return failure("E_FLOW_CONTRACT_INVALID", "contract validation failed", exit = 3)
        }
        // 写开关（docs/22 §3 G1 的宿主前置闸）：默认关 + 逐能力白名单。
        // 放在治理门之前、任何页面动作之前；拒绝时写 DECISION 审计并零执行。
        // 放行后仍未登记执行面的能力依旧由下一道治理门报 E_CAPABILITY_UNREGISTERED。
        val actionType = capSpec.action.name.lowercase()
        val writeSwitch = writeSwitchLoader()
        if (!writeSwitch.allows(actionType, args.capability)) {
            return switchFailure(args.capability, capSpec, actionType, request.sessionId)
        }
        // 治理门（B 阶段收紧）：未签署 / 非 deliverable / 未登记执行面一律拒绝，
        // 判断在 pin、契约校验之后，任何页面动作之前；拒绝原因按维度可区分。
        // 治理门读到的是同一个写开关：未放行的写条目视为未登记，只读条目不受影响。
        val verdict = if (args.devNoGovernance && com.openminis.app.BuildConfig.DEV_TOOLS) {
            // DEV_TOOLS 专用：让 station-triage 在真机上为一份未签署草稿取回放证据。
            // release/perf 以外的构建没有这个入口，正式回放仍走下面同一道治理门。
            A11yFlowGovernance.Verdict.allow()
        } else {
            governance(
                text, args.contract, args.capability, surfaceLoader(), writeSwitch.toPolicy(),
                args.allowDegradedReadOnly,
            )
        }
        if (!verdict.allowed) {
            return governanceFailure(verdict, request.sessionId, sha)
        }
        if (capSpec.action != ActionType.READ) {
            return handleOrderCapability(args, capSpec, root, version, sha, request, writeSwitch)
        }
        val plan = when (val parsed = A11yFlowPlanParser.parse(engine)) {
            is A11yFlowPlanParseResult.Ok -> parsed.plan
            is A11yFlowPlanParseResult.Failed -> {
                return failure("E_FLOW_CONTRACT_INVALID", "a11y flow parse failed: ${parsed.code}", exit = 3)
            }
        }
        val expectedTitle = plan.extract?.expectedTitle.orEmpty()
        // 地址提示是站点特定的：契约声明不需要时不能把它当成硬前置。
        val address = if (plan.extract?.addressNodeRequired == true) {
            addressLoader()
                ?: return failure("E_FLOW_ADDRESS_MISSING", "address hint is missing", exit = 3)
        } else {
            null
        }
        val runId = "a11y-" + UUID.randomUUID().toString().take(8)
        val taskId = runId
        val grant = Grant(
            contracts = setOf(activeContractId),
            actions = setOf(ActionType.READ),
            maxAmount = 0L,
            remainingCount = 1,
            expiresAtEpochMs = clock() + GRANT_TTL_MS,
            scope = "task:$taskId",
        )
        val flowTapTexts = plan.steps
            .filterIsInstance<A11yFlowStep.TapText>()
            .map { it.text }
            .toSet()
        val authorizer = A11yFlowAuthorizer(
            contractId = activeContractId,
            capability = args.capability,
            policy = A11yFlowPolicy(allowedTapTexts = ORDER_POLICY.allowedTapTexts + flowTapTexts),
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
        val runner = newRunner(authorizer::authorizeStep, events)
        val result = runner.run(PACKAGE_NAME, flowPlan)
        val elapsed = (System.nanoTime() - started) / 1_000_000

        val extractMode = engine["a11y_flow"]?.jsonObject?.get("extract")?.jsonObject
            ?.get("mode")?.jsonPrimitive?.content
        val (snapshot, offers, error) = when (result) {
            is A11yFlowResult.Reached -> if (extractMode == "generic_texts") {
                // 生成器不知道站点字段语义：generic_texts 只把屏内可见文本当作行，
                // 不冒充商品价格。需要商品结构的站点必须显式声明 quickapp_offers。
                val texts = result.snapshot.nodes
                    .map { it.text.trim() }
                    .filter { it.isNotEmpty() && it.length <= 24 }
                    .distinct()
                    .take(30)
                Triple(
                    result.snapshot,
                    texts.map { pocketagent.engines.a11y.QuickAppOffer(expectedTitle, it, "0") },
                    null,
                )
            } else when (
                val extracted = extractor(
                    result.snapshot,
                    expectedTitle,
                    address ?: expectedTitle,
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
        writeSwitch: WriteSwitch,
    ): NativeOffloadResult {
        val pending = args.resume?.let { token ->
            val found = PENDING_HANDOFFS[token]
            when {
                found == null ->
                    return failure("E_FLOW_HANDOFF_NOT_FOUND", "handoff token is unknown", exit = 4)
                clock() > found.expiresAtEpochMs -> {
                    PENDING_HANDOFFS.remove(token)
                    return failure("E_FLOW_HANDOFF_EXPIRED", "handoff token has expired", exit = 4)
                }
                found.capability != args.capability ->
                    return failure("E_FLOW_HANDOFF_MISMATCH", "handoff belongs to another capability", exit = 4)
                !found.contractSha256.equals(sha, ignoreCase = true) ->
                    return failure("E_FLOW_HANDOFF_MISMATCH", "handoff contract no longer matches", exit = 4)
            }
            found
        }
        val runId = pending?.runId ?: ("a11y-" + UUID.randomUUID().toString().take(8))
        val taskId = runId
        val declaredParams = capabilityParams(root, args.capability)
        val params = (pending?.params ?: args.params).toMutableMap()
        if (pending == null) {
            val missing = spec.requiredParams - params.keys
            if (missing.isNotEmpty() ||
                (params["keyword"]?.length ?: 0) > 32 ||
                (params["product_query"]?.length ?: 0) > 64
            ) {
                return failure(
                    "E_FLOW_PARAM_INVALID",
                    "required params: ${spec.requiredParams.joinToString(",")}",
                    exit = 3,
                )
            }
            if (!declaredParams.containsAll(params.keys)) {
                return failure("E_FLOW_PARAM_INVALID", "unknown params", exit = 3)
            }
        } else if (args.params.isNotEmpty()) {
            // 续跑只接受票据里保存的参数；额外 --param 会绕过原授权上下文。
            return failure("E_FLOW_PARAM_INVALID", "resume does not accept params", exit = 3)
        }
        if (pending == null && args.selection != null) {
            return failure("E_FLOW_PARAM_INVALID", "selection is only valid with --resume", exit = 3)
        }
        var effectiveMaxCents: Long? = pending?.effectiveMaxCents
        if (args.capability == "checkout_to_confirm" && pending == null) {
            val maxYuan = params["max_amount"]?.toDoubleOrNull()
                ?: return failure("E_FLOW_PARAM_INVALID", "max_amount must be numeric", exit = 3)
            val requestedCents = (maxYuan * 100).roundToInt().toLong()
            if (requestedCents <= 0L) {
                return failure("E_FLOW_AMOUNT_EXCEEDED", "max_amount must be > 0", exit = 4)
            }
            // 宿主侧真正生效的上限 = min(任务选择, 契约声明, 渠道免密限额)。
            // checkout_to_confirm 只结算到确认页、不触发免密支付，渠道限额未知
            // （null）不参与取小；真正支付的渠道约束由 PaymentGate 四条件把关。
            val cap = PaymentLimits.effectiveMaxCents(
                requestedCents = requestedCents,
                contractMaxCents = CONTRACT_MAX_CENTS,
                channelLimitCents = channelLimitCents(),
            )
            if (cap <= 0L) {
                return failure("E_FLOW_AMOUNT_EXCEEDED", "no effective max_amount", exit = 4)
            }
            effectiveMaxCents = cap
            // A11yFlowRunner 的 extract_checkout_amount 按 max_amount 参数校验
            // 确认页实付金额，必须写回“取小后”的值，否则任务选择 ¥100 会越过
            // 契约的 ¥50。
            params["max_amount"] = formatYuan(cap)
        }
        val engine = root["engines"]?.jsonObject?.get(spec.engineKey)?.jsonObject
            ?: return failure("E_FLOW_CONTRACT_INVALID", "engine ${spec.engineKey} missing", exit = 3)
        val plan = when (val parsed = A11yFlowPlanParser.parse(engine, declaredParams)) {
            is A11yFlowPlanParseResult.Ok -> parsed.plan
            is A11yFlowPlanParseResult.Failed ->
                return failure("E_FLOW_CONTRACT_INVALID", "a11y flow parse failed: ${parsed.code}", exit = 3)
        }
        val resumeFrom = pending?.nextStepIndex
        if (pending != null && (resumeFrom == null || resumeFrom !in plan.steps.indices)) {
            return failure("E_FLOW_HANDOFF_INVALID", "handoff has no remaining step", exit = 4)
        }
        val initialSelection = if (pending == null) null else {
            val parsedRef = args.selection?.let {
                ProductRef.parse(it)
                    ?: return failure(
                        "E_FLOW_PARAM_INVALID",
                        "selection must be store|title|unit_price_cents",
                        exit = 3,
                    )
            }
            when {
                parsedRef != null -> SelectedProduct(
                    title = parsedRef.title,
                    unitPriceCents = parsedRef.unitPriceCents,
                    quantity = (params["quantity"]?.toIntOrNull() ?: 1).coerceIn(1, 20),
                    storeName = parsedRef.store,
                    freeDelivery = pending.selection?.freeDelivery,
                    reasons = listOf("交接后由 agent 完成加购"),
                    cartTotalBeforeCents = pending.selection?.cartTotalBeforeCents
                        ?: pending.pageCartCents,
                )
                pending.selection != null -> pending.selection
                else -> return failure(
                    "E_FLOW_HANDOFF_SELECTION_REQUIRED",
                    "resume requires --selection store|title|unit_price_cents",
                    exit = 4,
                )
            }
        }
        val grantMax = effectiveMaxCents ?: spec.maxAmountCents
        val grant = Grant(
            contracts = setOf(activeContractId),
            actions = setOf(spec.action),
            maxAmount = grantMax,
            remainingCount = 1,
            expiresAtEpochMs = clock() + GRANT_TTL_MS,
            scope = "task:$taskId",
        )
        val authorizer = A11yFlowAuthorizer(
            contractId = activeContractId,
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
        // 授权依据先落账，再动页面。写开关是执行前快照（运行中收紧不会停
        // 已经出发的流程），所以"进入时的开关状态"必须记下来，否则事后看
        // 到一条成功的写，无法解释它凭什么被放行。
        val reversible = contractCapabilityReversible(root, args.capability)
        orderDecision(
            runId = runId,
            capability = args.capability,
            spec = spec,
            reversible = reversible,
            switchSnapshot = writeSwitch,
            contractSha256 = sha,
            sessionId = request.sessionId,
        )?.let { return it }

        val events = mutableListOf<FlowStepEvent>()
        val runner = newRunner(authorizer::authorizeStep, events)
        // 票据在真正开始页面动作前消费，防止同一 token 被并发重放。
        pending?.let { PENDING_HANDOFFS.remove(it.token) }
        val started = System.nanoTime()
        val result = runner.run(
            PACKAGE_NAME,
            plan.withGestureFallbackForOrder(),
            params,
            startIndex = resumeFrom ?: 0,
            initialSelection = initialSelection,
            initialCheckoutExpectedCents = pending?.checkoutExpectedCents,
        )
        val elapsed = (System.nanoTime() - started) / 1_000_000
        if (result is A11yFlowResult.Failed) {
            val handoff = if (plan.advisory && handoffEligible(result) &&
                result.stepIndex + 1 < plan.steps.size
            ) {
                buildHandoff(
                    runId = runId,
                    capability = args.capability,
                    sha = sha,
                    plan = plan,
                    params = params,
                    failed = result,
                    events = events,
                    effectiveMaxCents = effectiveMaxCents,
                    carriedSelection = initialSelection ?: result.selection,
                    carriedCheckoutCents = pending?.checkoutExpectedCents,
                    carriedCartCents = pending?.pageCartCents,
                )
            } else {
                null
            }
            if (handoff != null) {
                val audited = orderTrace(
                    runId, args.capability, spec, "HANDOFF ${result.code}", 0,
                    events, request.sessionId, handoff,
                )
                if (audited.exitCode != 0) return audited
                return NativeOffloadResult(0, handoff)
            }
            return orderTrace(runId, args.capability, spec, result.code, 4, events, request.sessionId,
                failureJson(
                    result.code,
                    result.reason?.wireName ?: "order flow failed",
                    result.stepIndex,
                    stepsJson(events),
                ))
        }
        val reached = result as A11yFlowResult.Reached
        val selection = reached.selection
            ?: return orderTrace(runId, args.capability, spec, "E_FLOW_SELECTION_MISSING", 4,
                events, request.sessionId,
                failureJson("E_FLOW_SELECTION_MISSING", "flow reached the goal without a selection", null))
        val snapshot = reached.snapshot
        val data = JSONObject()
            .put("run_id", runId)
            .put("contract_id", activeContractId)
            .put("capability", args.capability)
            .put("contract_sha256", sha)
            .put("device_api", driver.androidApiLevel())
            .put("elapsed_ms", elapsed)
            .put("steps", stepsJson(events))
            .put("selected", selectionJson(selection))
        var amountCents: Int? = null
        when (args.capability) {
            "add_to_cart" -> {
                val cart = selection.cartTotalAfterCents ?: OrderPageParser.cartTotalCents(snapshot)
                    ?: return orderTrace(runId, args.capability, spec, "E_FLOW_CART_UNREADABLE", 4,
                        events, request.sessionId,
                        failureJson("E_FLOW_CART_UNREADABLE", "cart total is unreadable", null))
                data.put("product", selection.title)
                data.put("cart_total_cents", cart)
                selection.cartTotalBeforeCents?.let { data.put("cart_total_before_cents", it) }
                selection.cartDeltaCents?.let { data.put("cart_delta_cents", it) }
                OrderPageParser.minOrderGapCents(snapshot)?.let { data.put("min_order_gap_cents", it) }
            }
            "checkout_to_confirm" -> {
                val amount = OrderPageParser.checkoutAmountCents(snapshot)
                    ?: return orderTrace(runId, args.capability, spec, "E_FLOW_AMOUNT_UNREADABLE", 4,
                        events, request.sessionId,
                        failureJson("E_FLOW_AMOUNT_UNREADABLE", "checkout amount is unreadable", null))
                amountCents = amount
                data.put("product", selection.title)
                data.put("amount_cents", amount)
                    .put("confirm_page", true)
                    .put("effective_max_cents", effectiveMaxCents ?: 0L)
            }
        }
        data.put("evidence", JSONObject().put("snapshot_sha256", snapshotDigest(snapshot)))
        val transcript = JSONObject().put("ok", true).put("data", data).toString()
        val traceResult = if (amountCents != null) {
            "OK selected=${selection.title} x${selection.quantity} amount=$amountCents"
        } else {
            "OK selected=${selection.title} x${selection.quantity} delta=${selection.cartDeltaCents}"
        }
        val audited = orderTrace(
            runId, args.capability, spec, traceResult, 0, events, request.sessionId, transcript,
            reversible = reversible,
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

    /**
     * advisory 流程的步骤失败是否允许交还 agent。
     *
     * 敏感页、越权、金额闸门、参数错误和写后回读失败必须保持终止：
     * 把它们变成“接手”会绕过安全边界，或让 agent 再次输入不确定的编辑。
     * 其余步骤级失败（找不到/多规格/价格不可读/超时等）都可以在保留现场的前提下交还。
     */
    private fun handoffEligible(failed: A11yFlowResult.Failed): Boolean {
        if (failed.requiresHuman) return false
        if (failed.reason == A11yFailureReason.SENSITIVE_BLOCKED ||
            failed.reason == A11yFailureReason.UNAUTHORIZED
        ) {
            return false
        }
        return failed.code !in TERMINAL_FAILURE_CODES
    }

    /**
     * 生成交接响应：页面标识、可见文本、可交互元素、候选、失败步和续跑票据。
     * 读不到安全快照时返回 null，由调用方退回原来的终止性失败。
     */
    private fun buildHandoff(
        runId: String,
        capability: String,
        sha: String,
        plan: A11yFlowPlan,
        params: Map<String, String>,
        failed: A11yFlowResult.Failed,
        events: List<FlowStepEvent>,
        effectiveMaxCents: Long?,
        carriedSelection: SelectedProduct?,
        carriedCheckoutCents: Int?,
        carriedCartCents: Int?,
    ): String? {
        val snapshot = runCatching { driver.snapshot() }.getOrNull() ?: return null
        if (snapshot.packageName != PACKAGE_NAME) return null
        if (SensitivePageGuard.containsBlockedText(snapshot)) return null
        val model = PageModelReader.read(snapshot)
        if (model.sensitive) return null
        val candidates = PageModelReader.candidates(snapshot, includeUnpriced = true)
        val selection = carriedSelection ?: inferHandoffSelection(
            step = plan.steps.getOrNull(failed.stepIndex),
            params = params,
            candidates = candidates,
            pageCartCents = carriedCartCents ?: model.cart?.totalCents,
        )
        val token = runId + "-" + UUID.randomUUID().toString().take(8)
        pruneExpiredHandoffs()
        PENDING_HANDOFFS[token] = PendingHandoff(
            token = token,
            runId = runId,
            capability = capability,
            contractSha256 = sha,
            params = params.toMap(),
            nextStepIndex = failed.stepIndex + 1,
            effectiveMaxCents = effectiveMaxCents,
            selection = selection,
            checkoutExpectedCents = carriedCheckoutCents ?: model.checkout?.amountCents,
            pageCartCents = model.cart?.totalCents,
            expiresAtEpochMs = clock() + HANDOFF_TTL_MS,
        )

        val failure = JSONObject()
            .put("step_index", failed.stepIndex)
            .put("op", plan.steps.getOrNull(failed.stepIndex)?.wireName ?: "unknown")
            .put("code", failed.code)
            .put("message", handoffMessage(failed.code, failed.reason))
            .apply {
                failed.reason?.let { put("reason", it.wireName) }
                if (failed.details.isNotEmpty()) {
                    put("details", JSONObject().apply {
                        failed.details.forEach { (key, value) -> put(key, value) }
                    })
                }
            }
        val page = pageJson(snapshot, model, candidates)
        val resume = JSONObject()
            .put("token", token)
            .put("selection_format", "store|title|unit_price_cents")
            .put("argv", resumeArgv(capability, token, selection = null))
            .put("argv_with_selection", resumeArgv(capability, token, selection = "<store>|<title>|<unit_price_cents>"))
        val data = JSONObject()
            .put("status", "handoff")
            .put("requires_action", true)
            .put("run_id", runId)
            .put("contract_id", activeContractId)
            .put("capability", capability)
            .put("contract_sha256", sha)
            .put("failure", failure)
            .put("steps", stepsJson(events))
            .put("page", page)
            .put("remaining_steps", JSONArray(plan.steps
                .drop(failed.stepIndex + 1)
                .map { it.wireName }))
            .put("resume", resume)
            .put(
                "instructions",
                "契约流程在第 ${failed.stepIndex} 步（${plan.steps.getOrNull(failed.stepIndex)?.wireName}）失败，" +
                    "控制权交还给你。请根据 page 里的页面/窗口、可见文本、可交互元素和候选，用现有工具完成剩余动作；" +
                    "完成后调用 resume.argv 续跑。若你实际加购的商品与自动推断不同，使用 argv_with_selection，" +
                    "把占位符替换为真实的「店铺|标题|单价分」。敏感页、越权与金额闸门失败不会交接。",
            )
        return JSONObject().put("ok", true).put("data", data).toString()
    }

    private fun handoffMessage(code: String, reason: A11yFailureReason?): String = when (code) {
        "E_FLOW_MULTI_SPEC_UNSUPPORTED" -> "商品需要选择规格，契约未内置规格选择"
        "E_FLOW_PRICE_UNREADABLE" -> "匹配到候选商品，但价格不可读"
        "E_FLOW_SELECTION_NO_MATCH" -> "没有匹配到可加购的商品"
        "E_FLOW_TARGET_EXHAUSTED" -> "候选商品连续操作失败"
        "E_FLOW_ADD_CART_FAILED" -> "加购动作失败"
        "E_FLOW_TIMEOUT" -> "等待页面或操作超时"
        "E_FLOW_CART_UNREADABLE" -> "购物车总额不可读"
        else -> reason?.wireName ?: "step failed"
    }

    private fun resumeArgv(capability: String, token: String, selection: String?): JSONArray = JSONArray().apply {
        put("run")
        put("--contract"); put(activeContractId)
        put("--capability"); put(capability)
        put("--resume"); put(token)
        if (selection != null) {
            put("--selection"); put(selection)
        }
        put("--json")
    }

    /**
     * 只做“无歧义”的自动选品：唯一一个带价格的候选且标题包含查询词。
     * 多候选或价格不可读时不猜，留给 agent 通过 --selection 明确指定。
     */
    private fun inferHandoffSelection(
        step: A11yFlowStep?,
        params: Map<String, String>,
        candidates: List<pocketagent.engines.a11y.CandidateFact>,
        pageCartCents: Int?,
    ): SelectedProduct? {
        val select = step as? A11yFlowStep.SelectProduct ?: return null
        val query = params[select.queryParam]?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val tokens = query.split(Regex("\\s+")).filter { it.isNotBlank() }
        val matches = candidates.filter { candidate ->
            candidate.unitPriceCents > 0 && tokens.all { token ->
                candidate.title.contains(token, ignoreCase = true)
            }
        }
        if (matches.size != 1) return null
        val candidate = matches.single()
        val quantity = (params[select.quantityParam]?.toIntOrNull() ?: 1).coerceIn(1, 20)
        return SelectedProduct(
            title = candidate.title,
            unitPriceCents = candidate.unitPriceCents,
            quantity = quantity,
            storeName = candidate.storeName,
            freeDelivery = candidate.freeDelivery,
            reasons = listOf("交接现场唯一匹配"),
            cartTotalBeforeCents = pageCartCents,
        )
    }

    /** 现场只给判断下一步所需的摘要；节点数与文本都截断，避免把整棵树塞给模型。 */
    private fun pageJson(
        snapshot: A11ySnapshot,
        model: PageModel,
        candidates: List<pocketagent.engines.a11y.CandidateFact>,
    ): JSONObject {
        val visible = linkedSetOf<String>()
        for (node in snapshot.nodes) {
            if (node.sensitive != false) continue
            node.text.trim().takeIf { it.isNotEmpty() }?.let { visible += it }
            node.description.trim().takeIf { it.isNotEmpty() }?.let { visible += it }
            if (visible.size >= MAX_HANDOFF_TEXTS) break
        }
        val interactive = JSONArray()
        // RPK WebView 的文本/「选规格」常暴露为 clickable=false；只收 clickable
        // 会让 agent 看得到文字却拿不到坐标。这里收所有可命名节点并显式标注
        // clickable，同时给出 bounds 与中心点，agent 可自己决定语义点击还是坐标点击。
        snapshot.nodes.asSequence()
            .filter { node ->
                node.sensitive == false && (
                    node.clickable || node.text.isNotBlank() ||
                        node.description.isNotBlank() || node.resourceId.isNotBlank()
                    )
            }
            .take(MAX_HANDOFF_INTERACTIVE)
            .forEach { node ->
                val item = JSONObject()
                    .put("id", node.id)
                    .put("text", node.text)
                    .put("description", node.description)
                    .put("resource_id", node.resourceId)
                    .put("bounds", node.bounds)
                    .put("clickable", node.clickable)
                OrderPageParser.parseBounds(node.bounds)?.let { bounds ->
                    item.put(
                        "center",
                        JSONObject()
                            .put("x", (bounds[0] + bounds[2]) / 2)
                            .put("y", (bounds[1] + bounds[3]) / 2),
                    )
                }
                interactive.put(item)
            }
        val candidateArray = JSONArray()
        candidates.take(MAX_HANDOFF_CANDIDATES).forEach { candidate ->
            val node = snapshot.nodes.getOrNull(candidate.nodeIndex)
            val item = JSONObject()
                .put("ref", candidate.ref.wire())
                .put("title", candidate.title)
                .put("unit_price_cents", candidate.unitPriceCents)
                .put("store_name", candidate.storeName)
                .put("on_screen", candidate.onScreen)
                .put("free_delivery", candidate.freeDelivery ?: JSONObject.NULL)
                .put("delivery_fee_cents", candidate.deliveryFeeCents ?: JSONObject.NULL)
                .put("min_order_cents", candidate.minOrderCents ?: JSONObject.NULL)
            node?.let {
                item.put("bounds", it.bounds).put("clickable", it.clickable)
                OrderPageParser.parseBounds(it.bounds)?.let { bounds ->
                    item.put(
                        "center",
                        JSONObject()
                            .put("x", (bounds[0] + bounds[2]) / 2)
                            .put("y", (bounds[1] + bounds[3]) / 2),
                    )
                }
            }
            candidateArray.put(item)
        }
        val page = JSONObject()
            .put("package", snapshot.packageName)
            .put("window", snapshot.window)
            .put("screen", model.screen)
            .put("node_count", snapshot.nodes.size)
            .put("visible_texts", JSONArray(visible.toList()))
            .put("interactive", interactive)
            .put("candidates", candidateArray)
        model.cart?.let {
            page.put(
                "cart",
                JSONObject()
                    .put("total_cents", it.totalCents)
                    .put("min_order_gap_cents", it.minOrderGapCents ?: JSONObject.NULL),
            )
        }
        model.checkout?.let {
            page.put(
                "checkout",
                JSONObject()
                    .put("amount_cents", it.amountCents ?: JSONObject.NULL)
                    .put("sensitive", it.sensitive),
            )
        }
        return page
    }

    private fun pruneExpiredHandoffs() {
        val now = clock()
        PENDING_HANDOFFS.entries.removeIf { it.value.expiresAtEpochMs < now }
    }

    private data class PendingHandoff(
        val token: String,
        val runId: String,
        val capability: String,
        val contractSha256: String,
        val params: Map<String, String>,
        val nextStepIndex: Int,
        val effectiveMaxCents: Long?,
        val selection: SelectedProduct?,
        val checkoutExpectedCents: Int?,
        val pageCartCents: Int?,
        val expiresAtEpochMs: Long,
    )

    /** 0.4.0 原语入口：一次调用一个语义动作；observe 只读，其余逐动作授权。 */
    private fun handlePrimitive(request: NativeOffloadRequest): NativeOffloadResult {
        val args = PrimitiveArgs.parse(request.argv.drop(1)) ?: return usage()
        if (!CONTRACT_ID_PATTERN.matches(args.contract)) {
            return failure("E_FLOW_CONTRACT_INVALID", "invalid contract id", exit = 3)
        }
        activeContractId = args.contract
        activeCapability = args.op
        val raw = contractLoader(args.contract)
            ?: return failure("E_FLOW_CONTRACT_INVALID", "contract asset is missing", exit = 3)
        val sha = sha256(raw)
        if (args.contract == CONTRACT_ID && !sha.equals(CONTRACT_SHA256, ignoreCase = true)) {
            return failure("E_FLOW_CONTRACT_MISMATCH", "contract hash is not pinned", exit = 3)
        }
        val text = raw.toString(Charsets.UTF_8)
        val root = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrElse {
            return failure("E_FLOW_CONTRACT_INVALID", "contract is not valid json", exit = 3)
        }
        val version = root["version"]?.jsonPrimitive?.content.orEmpty()
        val engine = root["engines"]?.jsonObject?.get("a11y")?.jsonObject
            ?: return failure("E_FLOW_CONTRACT_INVALID", "contract has no a11y engine", exit = 3)
        if (!ContractValidator.validate(text).ok) {
            return failure("E_FLOW_CONTRACT_INVALID", "contract validation failed", exit = 3)
        }
        val op = A11yPrimitiveOp.fromWire(args.op)
            ?: return failure("E_FLOW_PARAM_INVALID", "unknown primitive op", exit = 3)
        val primitives = when (val parsed = A11yPrimitivesParser.parse(engine)) {
            is A11yPrimitivesParseResult.Ok -> parsed.spec
            is A11yPrimitivesParseResult.Failed ->
                return failure("E_FLOW_CONTRACT_INVALID", "primitives parse failed", exit = 3)
        }
        val spec = primitives.spec(op)
            ?: return failure("E_FLOW_CONTRACT_INVALID", "primitive is not declared", exit = 3)
        val params = args.params.toMutableMap()
        val allowedParams = when (op) {
            A11yPrimitiveOp.SEARCH -> setOf("keyword")
            A11yPrimitiveOp.SCROLL -> setOf("direction")
            A11yPrimitiveOp.ADD -> setOf("product_ref", "quantity")
            A11yPrimitiveOp.CHECKOUT -> setOf("max_amount")
            else -> emptySet()
        }
        if (!allowedParams.containsAll(params.keys)) {
            return failure("E_FLOW_PARAM_INVALID", "unknown params", exit = 3)
        }
        var effectiveMaxCents: Long? = null
        when (op) {
            A11yPrimitiveOp.SEARCH -> {
                val keyword = params["keyword"].orEmpty()
                if (keyword.isBlank() || keyword.length > 32) {
                    return failure("E_FLOW_PARAM_INVALID", "keyword is invalid", exit = 3)
                }
            }
            A11yPrimitiveOp.SCROLL -> {
                if (params["direction"] !in setOf("down", "up")) {
                    return failure("E_FLOW_PARAM_INVALID", "direction must be down or up", exit = 3)
                }
            }
            A11yPrimitiveOp.ADD -> {
                if (ProductRef.parse(params["product_ref"].orEmpty()) == null) {
                    return failure("E_FLOW_PARAM_INVALID", "product_ref is invalid", exit = 3)
                }
                val quantity = params["quantity"]?.toIntOrNull() ?: 1
                if (quantity !in 1..20) {
                    return failure("E_FLOW_PARAM_INVALID", "quantity must be 1..20", exit = 3)
                }
                params["quantity"] = quantity.toString()
            }
            A11yPrimitiveOp.CHECKOUT -> {
                val maxYuan = params["max_amount"]?.toDoubleOrNull()
                    ?: return failure("E_FLOW_PARAM_INVALID", "max_amount must be numeric", exit = 3)
                val requested = (maxYuan * 100).roundToInt().toLong()
                if (requested <= 0L) {
                    return failure("E_FLOW_AMOUNT_EXCEEDED", "max_amount must be > 0", exit = 4)
                }
                val cap = PaymentLimits.effectiveMaxCents(
                    requestedCents = requested,
                    contractMaxCents = CONTRACT_MAX_CENTS,
                    channelLimitCents = channelLimitCents(),
                )
                if (cap <= 0L) {
                    return failure("E_FLOW_AMOUNT_EXCEEDED", "no effective max_amount", exit = 4)
                }
                effectiveMaxCents = cap
                params["max_amount"] = formatYuan(cap)
            }
            else -> Unit
        }
        val action = if (spec.actionType == "read") ActionType.READ else ActionType.FILL
        val level = if (spec.authLevel == "L0") AuthLevel.L0 else AuthLevel.L2
        val capability = "primitive:${op.wireName}"
        val capSpec = CapSpec(
            engineKey = "a11y",
            action = action,
            level = level,
            requiredParams = emptySet(),
            maxAmountCents = effectiveMaxCents ?: 0L,
        )
        val writeSwitch = writeSwitchLoader()
        if (op != A11yPrimitiveOp.OBSERVE &&
            !writeSwitch.allows(spec.actionType, capability)
        ) {
            return switchFailure(capability, capSpec, spec.actionType, request.sessionId)
        }
        val verdict = governance(
            text, args.contract, capability, surfaceLoader(), writeSwitch.toPolicy(),
            args.allowDegradedReadOnly,
        )
        if (!verdict.allowed) return governanceFailure(verdict, request.sessionId, sha)

        val runId = "a11y-" + UUID.randomUUID().toString().take(8)
        val grant = Grant(
            contracts = setOf(activeContractId),
            actions = setOf(action),
            maxAmount = effectiveMaxCents ?: 0L,
            remainingCount = 1,
            expiresAtEpochMs = clock() + GRANT_TTL_MS,
            scope = "task:$runId",
        )
        val authorizer = A11yFlowAuthorizer(
            contractId = activeContractId,
            capability = capability,
            policy = ORDER_POLICY,
            grants = GrantSet(listOf(grant)),
            taskId = runId,
            contractVersion = version,
            actionType = action,
            requiredLevel = level,
            acceptConfirmation = true,
            params = params,
            nowEpochMs = clock,
            authorizer = decision,
        )
        if (!authorizer.authorizeCapability()) {
            return orderTrace(runId, capability, capSpec, "E_FLOW_UNAUTHORIZED", 4,
                emptyList(), request.sessionId,
                failureJson("E_FLOW_UNAUTHORIZED", "capability authorization was denied", null))
        }
        val runner = PrimitiveRunner(
            driver = driver,
            scopeGuard = ScopeGuard(setOf(PACKAGE_NAME)),
            authorize = { primitiveOp, intent, bound ->
                authorizer.authorizePrimitive(primitiveOp, spec, intent, bound)
            },
            sessionGuard = activeSessionGuard,
        )
        val primitive = runner.run(PACKAGE_NAME, op, params)
        val output: String
        val exit: Int
        when (primitive) {
            is PrimitiveResult.Ok -> {
                val modelJson = pageModelJson(primitive.model)
                val data = JSONObject()
                    .put("run_id", runId)
                    .put("contract_id", activeContractId)
                    .put("contract_sha256", sha)
                    .put("op", op.wireName)
                    .put("model", modelJson)
                modelJson.keys().forEach { key -> data.put(key, modelJson.get(key)) }
                primitive.added?.let { data.put("added", addedJson(it)) }
                primitive.amountCents?.let { data.put("amount_cents", it) }
                data.put("confirm_page", primitive.confirmPage)
                output = JSONObject().put("ok", true).put("data", data).toString()
                exit = 0
            }
            is PrimitiveResult.Failed -> {
                val error = JSONObject().put("code", primitive.code).put("message", primitive.message)
                primitive.model?.let {
                    error.put("data", JSONObject().put("model", pageModelJson(it)))
                }
                output = JSONObject().put("ok", false).put("error", error).toString()
                exit = 4
            }
        }
        val trace = if (primitive is PrimitiveResult.Ok) {
            "OK ${op.wireName}" + (primitive.amountCents?.let { " amount=$it" } ?: "")
        } else {
            (primitive as PrimitiveResult.Failed).code
        }
        val audited = orderTrace(runId, capability, capSpec, trace, exit, emptyList(),
            request.sessionId, output)
        if (audited.exitCode != 0) return audited
        if (exit == 0) {
            runCatching { evidenceWriter(runId, output) }.getOrElse {
                return NativeOffloadResult(
                    5,
                    failureJson("E_FLOW_EVIDENCE_WRITE_FAILED", "evidence could not be written", null),
                )
            }
        }
        return NativeOffloadResult(exit, output)
    }

    private fun pageModelJson(model: PageModel): JSONObject {
        val candidates = JSONArray()
        model.candidates.forEach { candidate ->
            candidates.put(
                JSONObject()
                    .put("ref", candidate.ref.wire())
                    .put("title", candidate.title)
                    .put("unit_price_cents", candidate.unitPriceCents)
                    .put("store_name", candidate.storeName)
                    .put("on_screen", candidate.onScreen)
                    .put("free_delivery", candidate.freeDelivery ?: JSONObject.NULL)
                    .put("delivery_fee_cents", candidate.deliveryFeeCents ?: JSONObject.NULL)
                    .put("min_order_cents", candidate.minOrderCents ?: JSONObject.NULL),
            )
        }
        val data = JSONObject()
            .put("screen", model.screen)
            .put("sensitive", model.sensitive)
            .put("candidates", candidates)
        model.cart?.let {
            data.put(
                "cart",
                JSONObject()
                    .put("total_cents", it.totalCents)
                    .put("min_order_gap_cents", it.minOrderGapCents ?: JSONObject.NULL),
            )
        }
        model.checkout?.let {
            data.put(
                "checkout",
                JSONObject()
                    .put("amount_cents", it.amountCents ?: JSONObject.NULL)
                    .put("sensitive", it.sensitive),
            )
        }
        return data
    }

    private fun addedJson(added: AddedProduct): JSONObject = JSONObject()
        .put("ref", added.ref.wire())
        .put("quantity", added.quantity)
        .put("cart_before_cents", added.cartBeforeCents)
        .put("cart_after_cents", added.cartAfterCents)
        .put("delta_cents", added.deltaCents)

    /** 写开关拒绝：写一条 DECISION 审计并返回，零页面动作。 */
    private fun switchFailure(
        capability: String,
        spec: CapSpec,
        actionType: String,
        sessionId: String?,
    ): NativeOffloadResult {
        val code = "E_CAPABILITY_WRITE_DISABLED"
        val runId = "a11y-" + UUID.randomUUID().toString().take(8)
        val draft = AuditDraft(
            ts = clock(),
            sessionId = sessionId ?: "a11y-flow",
            contractId = activeContractId,
            actionType = spec.action,
            paramsDigest = PrivacyFilter.digest(
                listOf(activeContractId, capability, actionType, code).joinToString("\u0001"),
            ),
            beforeHash = PrivacyFilter.digest("before:$runId"),
            afterHash = PrivacyFilter.digest("after:$runId:$code"),
            authLevel = spec.level,
            approvalRef = null,
            result = code,
            reversible = false,
            auditKind = AuditKind.DECISION,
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
        val error = JSONObject()
            .put("code", code)
            .put("message", "写能力未在写开关白名单内，已拒绝执行")
            .put(
                "governance",
                JSONObject()
                    .put("capability", capability)
                    .put("action_type", actionType)
                    .put("switch", "disabled")
                    .put("zero_page_actions", true),
            )
        return NativeOffloadResult(4, JSONObject().put("ok", false).put("error", error).toString())
    }

    /** 治理门拒绝：写一条 DECISION 审计并返回可区分的错误码，零页面动作。 */
    private fun governanceFailure(
        verdict: A11yFlowGovernance.Verdict,
        sessionId: String?,
        contractSha256: String,
    ): NativeOffloadResult {
        val code = verdict.code ?: "E_FLOW_GOVERNANCE_DENIED"
        val runId = "a11y-" + UUID.randomUUID().toString().take(8)
        val draft = AuditDraft(
            ts = clock(),
            sessionId = sessionId ?: "a11y-flow",
            contractId = activeContractId,
            actionType = ActionType.READ,
            paramsDigest = PrivacyFilter.digest(
                listOf(activeContractId, code, verdict.message).joinToString("\u0001"),
            ),
            beforeHash = PrivacyFilter.digest("before:$runId"),
            afterHash = PrivacyFilter.digest("after:$runId:$code"),
            authLevel = AuthLevel.L0,
            approvalRef = null,
            result = code,
            reversible = true,
            auditKind = AuditKind.DECISION,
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
        val error = JSONObject().put("code", code).put("message", verdict.message)
        verdict.detail?.let {
            // 设备自报的契约原始字节哈希：随拒绝一起返回，便于三方（构建资产 /
            // 代码 pin / 设备）对齐核对。
            it.put("contract_sha256", contractSha256)
            error.put("governance", it)
        }
        return NativeOffloadResult(3, JSONObject().put("ok", false).put("error", error).toString())
    }

    /** 订单能力的 TRACE 审计：记录真实动作类型/级别与结果（金额编码在 result 中）。 */
    /**
     * 写动作的授权依据：在页面动作之前落一条 DECISION。
     *
     * 之前成功的写只留 TRACE，账本能证明"谁被拒过"，却回答不了"这次写凭
     * 什么被批准"。依据来自两处：对话入口传进来的 user-request:<cap>，或
     * 直连 CLI 的 cli-request@<cap>。审计写不进去就直接拒绝执行 —— 宁可
     * 不动，也不留一次无法解释的写入。
     */
    private fun orderDecision(
        runId: String,
        capability: String,
        spec: CapSpec,
        reversible: Boolean,
        switchSnapshot: WriteSwitch,
        contractSha256: String,
        sessionId: String?,
    ): NativeOffloadResult? {
        // 对话入口会把用户当场的一句话作为 basis 传进来（user-request:<cap>）。
        // 直连 CLI / 调试入口没有那张卡：依据是操作者显式发起了这条 capability
        // 调用，写 cli-request@<cap>。绝不回退到 write-switch@ —— 写开关已删除，
        // 账本里出现它等于声称一个不存在的批准来源。
        val basis = switchSnapshot.basis ?: ("cli-request@" + capability)
        val draft = AuditDraft(
            ts = clock(),
            sessionId = sessionId ?: "a11y-flow",
            contractId = activeContractId,
            actionType = spec.action,
            paramsDigest = PrivacyFilter.digest(
                listOf(activeContractId, capability, contractSha256, basis).joinToString("\u0001"),
            ),
            beforeHash = PrivacyFilter.digest("before:$runId"),
            afterHash = PrivacyFilter.digest("after:$runId:DECISION"),
            authLevel = spec.level,
            approvalRef = basis,
            result = "OK",
            reversible = reversible,
            auditKind = AuditKind.DECISION,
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
        return null
    }

    private fun orderTrace(
        runId: String,
        capability: String,
        spec: CapSpec,
        result: String,
        exit: Int,
        events: List<FlowStepEvent>,
        sessionId: String?,
        output: String,
        reversible: Boolean = false,
    ): NativeOffloadResult {
        val draft = AuditDraft(
            ts = clock(),
            sessionId = sessionId ?: "a11y-flow",
            contractId = activeContractId,
            actionType = spec.action,
            paramsDigest = PrivacyFilter.digest(
                buildList {
                    add(activeContractId)
                    add(capability)
                    events.forEach { add("${it.index}:${it.op}:${it.code ?: "ok"}") }
                    add(result)
                }.joinToString("\u0001"),
            ),
            beforeHash = PrivacyFilter.digest("before:$runId"),
            afterHash = PrivacyFilter.digest("after:$runId:$result"),
            authLevel = spec.level,
            approvalRef = "decision:$runId",
            result = result,
            reversible = reversible,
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


    private fun selectionJson(selection: pocketagent.engines.a11y.SelectedProduct): JSONObject {
        val reasons = JSONArray()
        selection.reasons.forEach { reasons.put(it) }
        return JSONObject()
            .put("product_title", selection.title)
            .put("unit_price_cents", selection.unitPriceCents)
            .put("quantity", selection.quantity)
            .put("store_name", selection.storeName)
            .put("free_delivery", selection.freeDelivery ?: JSONObject.NULL)
            .put("reasons", reasons)
            .put("cart_total_before_cents", selection.cartTotalBeforeCents ?: JSONObject.NULL)
            .put("cart_total_after_cents", selection.cartTotalAfterCents ?: JSONObject.NULL)
            .put("cart_delta_cents", selection.cartDeltaCents ?: JSONObject.NULL)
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
                    .apply {
                        it.code?.let { code -> put("code", code) }
                        if (it.details.isNotEmpty()) {
                            put("details", JSONObject().apply {
                                it.details.forEach { (key, value) -> put(key, value) }
                            })
                        }
                    },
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
            contractId = activeContractId,
            actionType = ActionType.READ,
            paramsDigest = PrivacyFilter.digest(
                buildList {
                    add(activeContractId)
                    add(activeCapability)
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
            .put("contract_id", activeContractId)
            .put("capability", activeCapability)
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

    private fun failureJson(
        code: String,
        message: String,
        stepIndex: Int?,
        steps: JSONArray? = null,
    ): String {
        val error = JSONObject().put("code", code).put("message", message)
        stepIndex?.let { error.put("step_index", it) }
        steps?.let { error.put("steps", it) }
        return JSONObject().put("ok", false).put("error", error).toString()
    }

    private fun failure(code: String, message: String, exit: Int): NativeOffloadResult =
        NativeOffloadResult(exit, failureJson(code, message, null))

    private fun usage(): NativeOffloadResult =
        NativeOffloadResult(
            2,
            "usage: android-a11y-flow-cli run --contract <id> --capability <name> [--param k=v] --json\n" +
                "       android-a11y-flow-cli run --contract <id> --capability <name> --resume <token> " +
                "[--selection store|title|unit_price_cents] --json\n" +
                "       android-a11y-flow-cli primitive --contract <id> --op <op> [--param k=v] --json\n",
        )

    private fun A11yFlowPlan.withGestureFallbackForTrustedTap(): A11yFlowPlan = copy(
        steps = steps.map { step ->
            if (step is A11yFlowStep.TapText) step.copy(allowGestureFallback = true) else step
        },
    )

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    /** 分 → 元的参数文本；整元不带小数点，避免下游解析差异。 */
    private fun formatYuan(cents: Long): String =
        if (cents % 100L == 0L) (cents / 100L).toString()
        else String.format(java.util.Locale.US, "%.2f", cents / 100.0)

    private data class RunArgs(
        val contract: String,
        val capability: String,
        val params: Map<String, String>,
        val resume: String? = null,
        val selection: String? = null,
        /** degraded 契约上的只读观察；写能力一律不受此开关影响。 */
        val allowDegradedReadOnly: Boolean = false,
        /** 仅供 DEV_TOOLS 构建做真机回放取证；release 构建里这个标记不存在。 */
        val devNoGovernance: Boolean = false,
    ) {
        companion object {
            fun parse(args: List<String>): RunArgs? {
                if (args.firstOrNull() != "run") return null
                var contract: String? = null
                var capability: String? = null
                var resume: String? = null
                var selection: String? = null
                var allowDegradedReadOnly = false
                var devNoGovernance = false
                val params = linkedMapOf<String, String>()
                var index = 1
                while (index < args.size) {
                    when (val key = args[index]) {
                        "--contract" -> contract = args.getOrNull(++index)
                        "--capability" -> capability = args.getOrNull(++index)
                        "--resume" -> resume = args.getOrNull(++index)
                        "--selection" -> selection = args.getOrNull(++index)
                        "--allow-degraded-readonly" -> allowDegradedReadOnly = true
                        "--dev-no-governance" -> devNoGovernance = true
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
                if (contract.isNullOrBlank() || capability.isNullOrBlank()) return null
                if (resume != null && resume.isBlank()) return null
                if (selection != null && selection.isBlank()) return null
                return RunArgs(contract, capability, params, resume, selection,
                    allowDegradedReadOnly, devNoGovernance)
            }
        }
    }

    private data class PrimitiveArgs(
        val contract: String,
        val op: String,
        val params: Map<String, String>,
        /** degraded 契约上的只读观察；写原语一律不受此开关影响。 */
        val allowDegradedReadOnly: Boolean = false,
    ) {
        companion object {
            fun parse(args: List<String>): PrimitiveArgs? {
                if (args.firstOrNull() != "primitive") return null
                var contract: String? = null
                var op: String? = null
                var allowDegradedReadOnly = false
                val params = linkedMapOf<String, String>()
                var index = 1
                while (index < args.size) {
                    when (val key = args[index]) {
                        "--contract" -> contract = args.getOrNull(++index)
                        "--op" -> op = args.getOrNull(++index)
                        "--allow-degraded-readonly" -> allowDegradedReadOnly = true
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
                return if (contract.isNullOrBlank() || op.isNullOrBlank()) null
                else PrimitiveArgs(contract, op, params, allowDegradedReadOnly)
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

    /**
     * 能力表来自契约本身：动作/级别/引擎/必填参数都读声明，
     * 单笔金额上限取 credential_requirements.max_amount（元）→ 分。
     * 不再用一份写死的 Map 把某个站点支持哪些能力钉在代码里。
     */
    private fun capSpecFromContract(
        root: kotlinx.serialization.json.JsonObject, name: String,
    ): CapSpec? {
        val cap = (root["capabilities"] as? kotlinx.serialization.json.JsonArray)
            ?.mapNotNull { it as? kotlinx.serialization.json.JsonObject }
            ?.firstOrNull { it["name"]?.jsonPrimitive?.content == name }
            ?: return null
        val action = ActionType.entries.firstOrNull {
            it.name == cap["action_type"]?.jsonPrimitive?.content?.uppercase()
        } ?: return null
        val level = AuthLevel.entries.firstOrNull {
            it.name == cap["auth_level"]?.jsonPrimitive?.content?.uppercase()
        } ?: return null
        val engineKey = (cap["engines"] as? kotlinx.serialization.json.JsonArray)
            ?.firstOrNull()?.jsonPrimitive?.content ?: "a11y"
        val required = (cap["params"] as? kotlinx.serialization.json.JsonObject)?.entries
            ?.filter { (_, value) ->
                (value as? kotlinx.serialization.json.JsonObject)?.get("required")?.jsonPrimitive?.booleanOrNull == true
            }
            ?.map { it.key }?.toSet().orEmpty()
        val yuan = (root["credential_requirements"] as? kotlinx.serialization.json.JsonArray)
            ?.mapNotNull { it as? kotlinx.serialization.json.JsonObject }
            ?.firstOrNull { item ->
                (item as? kotlinx.serialization.json.JsonObject)?.get("for")?.jsonPrimitive?.content == name
            }
            ?.get("max_amount")?.jsonPrimitive?.doubleOrNull ?: 0.0
        return CapSpec(engineKey, action, level, required, (yuan * 100).roundToLong())
    }

    companion object {
        const val TOOL_NAME = "android-a11y-flow-cli"
        val CONTRACT_ID_PATTERN = Regex("^[a-z0-9]+(?:[._-][a-z0-9]+)*$")
        const val TOOL_PERMISSION = "a11y_flow_cli"
        const val CONTRACT_ID = "cn.meituan.waimai.quickapp"
        const val CAPABILITY = "browse_offers"
        const val PACKAGE_NAME = "com.huawei.fastapp"
        const val CONTRACT_ASSET = "contracts/cn.meituan.waimai.quickapp.json"
        const val SURFACE_ASSET = "contracts/.execution-surface.json"
        // 2026-12-11: pocket-agent T-018 将本契约重签为 Ed25519（signature 块变化），
        // 原始字节由 14007B/f5226822 变为 14234B/4944a239。契约的 a11y_flow 与能力未改。
        const val CONTRACT_SHA256 = "cc7ef39a2caeccc5b3f5fb0e91e2354920022fa733c13aa6ad03c738a8609668"
        const val LEDGER_RELATIVE_PATH = "pocket-agent/audit/ledger.jsonl"
        private const val GRANT_TTL_MS = 5 * 60 * 1000L
        /** [JR-05] 会话硬超时：超时后每一步 guard 返回 SESSION_TIMEOUT，不再下发动作。 */
        const val FLOW_TTL_MS = 180_000L

        /** [JR-05] 纯判定：触摸变化 > 显式取消 > TTL 超时；都未命中返回 null。 */
        @JvmStatic
        fun evaluateSessionGuard(
            startTouchEpoch: Long,
            touchEpoch: Long,
            cancelRequested: Boolean,
            nowMs: Long,
            deadlineMs: Long,
        ): A11yFailureReason? = when {
            touchEpoch != startTouchEpoch -> A11yFailureReason.USER_INTERRUPTED
            cancelRequested -> A11yFailureReason.USER_INTERRUPTED
            nowMs >= deadlineMs -> A11yFailureReason.SESSION_TIMEOUT
            else -> null
        }
        /** 交接票据只在一次真实接手窗口内有效，避免跨会话重放。 */
        private const val HANDOFF_TTL_MS = 5 * 60 * 1000L
        private const val MAX_HANDOFF_TEXTS = 60
        private const val MAX_HANDOFF_INTERACTIVE = 50
        private const val MAX_HANDOFF_CANDIDATES = 30

        /**
         * advisory 流程失败后的短期交接票据。进程内共享，保证生产单例与调试 RPC
         * 新建的 handler 看到同一张票据；带 TTL 且单次使用。
         */
        private val PENDING_HANDOFFS = ConcurrentHashMap<String, PendingHandoff>()

        /**
         * 这些失败必须保持终止：敏感页/越权/金额闸门/参数错误不能变成
         * “agent 接手”来绕过原有安全边界。写后回读不一致同样终止：
         * 交给 agent 接手会导致它再次输入，把不确定的编辑变成重复提交。
         */
        private val TERMINAL_FAILURE_CODES = setOf(
            "E_FLOW_SENSITIVE_BLOCKED",
            "E_FLOW_UNAUTHORIZED",
            "E_FLOW_STEP_UNAUTHORIZED",
            "E_FLOW_AMOUNT_EXCEEDED",
            "E_FLOW_AMOUNT_MISMATCH",
            "E_FLOW_PARAM_INVALID",
            "E_FLOW_INPUT_NOT_VERIFIED",
            "E_FLOW_USER_INTERRUPTED",
            "E_FLOW_SESSION_TIMEOUT",
        )

        /**
         * 契约 `checkout_to_confirm.max_amount` 声明的单笔上限（分）：契约描述为
         * “≤50”。它是三层上限的一层，**不是**唯一上限——真正生效值由
         * [PaymentLimits.effectiveMaxCents] 对任务选择 / 契约 / 渠道取最小。
         */
        private const val CONTRACT_MAX_CENTS = 5_000L
        private const val DAILY_LIMIT_CENTS = 10_000L

        /** 订单能力 → 契约引擎/动作/级别/必填参数；参数上限由 handler 校验。 */
        private val CAPABILITIES: Map<String, CapSpec> = mapOf(
            "browse_offers" to CapSpec("a11y", ActionType.READ, AuthLevel.L0, emptySet()),
            "add_to_cart" to CapSpec(
                "a11y_add_cart", ActionType.FILL, AuthLevel.L2,
                setOf("keyword", "product_query"),
            ),
            "checkout_to_confirm" to CapSpec(
                "a11y_checkout_confirm", ActionType.FILL, AuthLevel.L2,
                setOf("keyword", "product_query", "max_amount"), maxAmountCents = CONTRACT_MAX_CENTS,
            ),
        )

        val ORDER_POLICY = A11yFlowPolicy(
            allowedTapTexts = setOf(
                "美团外卖", "请输入商家或商品名称", "搜索", "更多", "重新进入", "去结算",
            ),
        )
    }
}

/**
 * 读取打包的执行面清单；任何失败返回 null，调用方按失败关闭拒绝。
 * 放在类外是为了避免在次要构造器委托里引用实例作用域。
 */
/** 严格 id 白名单 → assets/contracts/<id>.json；拒绝任何路径穿越。 */
private fun loadContractAsset(context: Context, id: String): ByteArray? {
    if (!A11yFlowOffloadHandler.CONTRACT_ID_PATTERN.matches(id)) return null
    return runCatching { context.assets.open("contracts/$id.json").readBytes() }.getOrNull()
}

private fun readSurfaceAsset(context: Context): String? = runCatching {
    context.assets.open(A11yFlowOffloadHandler.SURFACE_ASSET)
        .bufferedReader(Charsets.UTF_8)
        .use { it.readText() }
}.getOrNull()

/**
 * 契约里该能力声明的可逆性。读不到、类型不对或能力不存在都按不可逆处理：
 * 账本宁可少给一次撤销许可，也不能凭空给。
 */
internal fun contractCapabilityReversible(
    root: kotlinx.serialization.json.JsonObject,
    capability: String,
): Boolean {
    val caps = root["capabilities"] as? kotlinx.serialization.json.JsonArray ?: return false
    val cap = caps.mapNotNull { it as? kotlinx.serialization.json.JsonObject }
        .firstOrNull { it["name"]?.jsonPrimitive?.content == capability } ?: return false
    return cap["reversible"]?.jsonPrimitive?.booleanOrNull == true
}
