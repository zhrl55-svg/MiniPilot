package com.openminis.app.pocketagent

import android.content.Context
import android.webkit.WebView
import com.openminis.app.logging.AppLogger
import com.openminis.app.network.NetworkHub
import com.openminis.app.network.NetworkRoute
import com.openminis.app.network.NetworkScope
import com.openminis.app.network.NetworkSettings
import com.openminis.app.tools.ToolExecutionResult
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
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
import pocketagent.core.contract.ContractValidator
import pocketagent.core.contract.ExecutionSurfaceEntry
import pocketagent.core.contract.ExecutionSurfaceRegistry
import pocketagent.core.contract.SurfaceDecision
import pocketagent.core.tool.CapabilityExecutionContext
import pocketagent.core.tool.CapabilityScriptBuilder
import pocketagent.core.tool.LoopbackToolTransport
import pocketagent.core.tool.PocketToolFacade
import pocketagent.core.tool.ToolError
import pocketagent.core.tool.ToolToken
import pocketagent.engines.webview.BrowserRunOptions
import pocketagent.engines.webview.RunStatus
import pocketagent.engines.webview.android.AndroidBrowserRun

/**
 * One station pair's execution outcome before row parsing (Task 6).
 *
 * [Completed] carries the `BrowserRunResult.toJson()` envelope exactly as the
 * engine callback produced it; [Refused] is a synchronous
 * `PocketToolFacade.executeCapability` refusal (no run started); [TimedOut]
 * means the callback never arrived inside the bounded wait.
 */
internal sealed interface PairExecution {
    class Completed(val resultJson: String) : PairExecution
    class Refused(val error: ToolError) : PairExecution
    data object TimedOut : PairExecution
}

/**
 * Per-station-pair browser executor seam. Production uses
 * [AndroidStationPairBrowser]; JVM tests inject a fake because a real WebView
 * needs an Android main thread. There is no HTTP implementation of this
 * interface on purpose (design §5.9).
 */
internal fun interface StationPairBrowser {
    suspend fun run(
        canonicalContract: String,
        capabilityName: String,
        site: String,
        params: JsonObject,
    ): PairExecution
}

/**
 * [P1-1/P1-2 pocket_capability] Governed runtime for the `pocket_capability`
 * tool (design docs/20-p1-1-pocket-capability-design.md §5.2, §7.2).
 *
 * Every execution walks the same fail-closed pipeline, in this exact order:
 *
 *   parameter parse → contract load/canonicalize → surface precheck →
 *   Authorizer → proxy gate → station table → DECISION audit →
 *   station-pair execution (max 3×3) → TRACE audit → format
 *
 * Governance failures return `success=false` with a human code from
 * [PocketCapabilityErrors]; an empty, valid query result is still success.
 * A rejected surface gate writes a DECISION audit and performs zero network
 * calls and zero execution. There is no alternate data path: when the
 * WebView executor is unavailable the runtime refuses with
 * `E_CAPABILITY_EXECUTOR_UNAVAILABLE` instead of falling back to a direct
 * HTTP implementation (design §5.9).
 *
 * Only one execution may run at a time; a concurrent call fails immediately
 * with `E_DEVICE_BUSY` via [Mutex.tryLock] (design §5.11).
 *
 * Task 6 wires [runStationPair] to a per-pair `AndroidBrowserRun` through
 * `PocketToolFacade.executeCapability`; the gate/audit skeleton and ordering
 * above are final and must not change. Each executed pair returns its
 * `TicketRow`s (or a human error code) and the existing loop writes exactly
 * one TRACE record for it.
 */
object PocketAgentRuntime {

    private const val TAG = "PocketAgentRuntime"
    private const val SURFACE_ASSET = "contracts/.execution-surface.json"
    private const val LEDGER_RELATIVE_PATH = "pocket-agent/audit/ledger.jsonl"
    private const val DEFAULT_SESSION_ID = "local"

    /** Asset path for a contract id; the id grammar is checked before use. */
    private const val CONTRACT_ASSET_TEMPLATE = "contracts/%s.json"

    private const val MAX_STATIONS_PER_SIDE = 3

    private val mutex = Mutex()

    /** One ledger per process (design §5.1); the path is process-stable. */
    @Volatile
    private var ledger: AuditLedger? = null

    @Volatile
    private var ledgerPath: String? = null

    // ------------------------------------------------------------ precheck

    /**
     * App-side execution-surface precheck with the same inputs
     * `PocketToolFacade.executeCapability` checks (contract id/status/domain/
     * capability/action/auth/evidence/review/hash).
     *
     * No capability name is passed, so the precheck is fail-closed across the
     * whole contract: every declared capability must be allowlisted with the
     * contract's first domain as the execution site. The contract used by this
     * tool (`cn.12306`) declares exactly one capability (`query_tickets`), so
     * this is the facade tuple. [ExecutionSurfaceRegistry] performs the actual
     * comparison, including the canonical-JSON `contract_hash` that catches a
     * tampered contract even when every other field still matches.
     *
     * The library's `ExecutionSurfaceRegistry.load(File)` is unusable here:
     * Android assets are not Files, so [execute] parses
     * `contracts/.execution-surface.json` through the public
     * [ExecutionSurfaceEntry] constructor instead.
     */
    fun precheck(
        registry: ExecutionSurfaceRegistry,
        contract: JsonObject,
        contractJsonCanonical: String,
        /**
         * When set, only this capability is checked (the generic path). Null
         * keeps the historical behaviour: every capability the contract
         * declares must be allowlisted.
         */
        capabilityName: String? = null,
        /**
         * Execution site to check against. The runtime passes the site the
         * execution surface registered for (contract, capability); null falls
         * back to the contract's first domain.
         */
        site: String? = null,
        /**
         * The same per-capability write switch the facade receives. G1 already
         * filters unallowed write entries out of the registry; this check keeps
         * the explicit `E_CAPABILITY_WRITE_DISABLED` wording instead of letting
         * them look simply unregistered.
         */
        writePolicy: pocketagent.core.contract.WritePolicy =
            pocketagent.core.contract.WritePolicy.DENY_ALL,
    ): SurfaceDecision {
        val contractId = contract.string("contract_id")
            ?: return deny("E_CAPABILITY_CONTEXT", "契约缺少 contract_id")
        val contractStatus = contract.string("status")
            ?: return deny("E_CAPABILITY_CONTEXT", "契约缺少 status")
        val domains = (contract["domains"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            ?.filter { it.isNotBlank() }
            .orEmpty()
        if (domains.isEmpty()) return deny("E_CAPABILITY_CONTEXT", "契约缺少 domains")
        val resolvedSite = site?.takeIf { it.isNotBlank() }
            ?: domains.first()
        if (domains.none { it.equals(resolvedSite, ignoreCase = true) }) {
            return deny("E_CAPABILITY_CONTEXT", "执行站点 $resolvedSite 不属于契约声明的 domains")
        }
        val capabilities = (contract["capabilities"] as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            .orEmpty()
        if (capabilities.isEmpty()) {
            return deny("E_CAPABILITY_CONTEXT", "契约缺少 capabilities")
        }
        val selected = if (capabilityName == null) {
            capabilities
        } else {
            val match = capabilities.filter { it.string("name") == capabilityName }
            if (match.isEmpty()) {
                return deny("E_CAPABILITY_UNKNOWN", "契约未声明能力 $capabilityName")
            }
            match
        }

        val evidenceHash = (contract["evidence"] as? JsonObject)?.string("hash")
        val replayEvidenceHash = (contract["replay"] as? JsonObject)?.string("evidence_hash")
        val review = contract["review"] as? JsonObject
        val reviewed = !review?.string("by").isNullOrBlank() &&
            !review?.string("at").isNullOrBlank() &&
            (review["items"] as? JsonArray)?.isNotEmpty() == true
        val contractHash = PocketContractCanonicalizer.sha256(contractJsonCanonical)

        for (capability in selected) {
            val name = capability.string("name")
                ?: return deny("E_CAPABILITY_CONTEXT", "能力缺少 name")
            val actionType = capability.string("action_type")
                ?: return deny("E_CAPABILITY_CONTEXT", "能力缺少 action_type")
            // T-037：写能力由同一个写开关决定，不再在这里硬编码只读。
            // 未放行的写能力仍报 E_CAPABILITY_WRITE_DISABLED；放行后才进入
            // 授权/确认卡，由执行面登记项继续校验契约状态与哈希。
            if (writePolicy.isSwitchable(actionType) &&
                !writePolicy.allows(actionType, name)
            ) {
                return deny("E_CAPABILITY_WRITE_DISABLED", "写能力未在写开关白名单内")
            }
            val authLevel = capability.string("auth_level")
                ?: return deny("E_CAPABILITY_CONTEXT", "能力缺少 auth_level")

            val decision = registry.check(
                contractId = contractId,
                site = resolvedSite,
                capability = name,
                authLevel = authLevel,
                contractStatus = contractStatus,
                actionType = actionType,
                evidenceHash = evidenceHash,
                replayEvidenceHash = replayEvidenceHash,
                reviewed = reviewed,
                contractHash = contractHash,
            )
            if (!decision.allowed) return decision
        }
        return SurfaceDecision(allowed = true)
    }

    // ------------------------------------------------------------- execute

    /**
     * All inputs [executeGoverned] needs, built from Android assets/filesDir
     * in production and injected directly by governance regression tests.
     * `loadStations` and `proxyActive` are seams so unit tests can prove the
     * gates run before any station-table access without creating WebViews.
     */
    internal class RuntimeEnvironment(
        /**
         * Legacy single-contract seam (cn.12306). Tests that predate the
         * generic path inject it; [contractTexts] defaults to serving it for
         * [PocketCapabilitySelector.TRAIN_CONTRACT_ID] only.
         */
        val contractText: String?,
        val surfaceText: String?,
        val ledger: AuditLedger,
        val proxyActive: () -> Boolean = { isProxyActive(NetworkHub.settings.value) },
        val loadStations: suspend (JsonObject) -> List<Station> = { contract ->
            TrainStationDirectory.resolveFromContract(contract)
        },
        /**
         * Android application context for WebView execution. Null on hosts
         * without WebViews (JVM tests): the runtime then fails closed with
         * `E_CAPABILITY_EXECUTOR_UNAVAILABLE`, never via HTTP.
         */
        val appContext: Context? = null,
        /** Test seam replacing [AndroidStationPairBrowser]; production leaves it null. */
        val stationPairBrowser: StationPairBrowser? = null,
        /**
         * Contract text by contract id. Production reads
         * `assets/contracts/<id>.json`; a null result is a refusal, never a
         * fallback to another contract.
         */
        val contractTexts: (String) -> String? = { id ->
            if (id == PocketCapabilitySelector.TRAIN_CONTRACT_ID) contractText else null
        },
        /** Test seam replacing [OkHttpFetcher] for http-engine capabilities. */
        val httpFetcher: HttpFetcher? = null,
        /**
         * Seam replacing the TCP probe used to classify an empty result: when a
         * capability returns no data and its host is unreachable, the failure
         * is a network problem (usually a missing proxy), not contract drift.
         */
        val hostReachable: (String, Int) -> Boolean = { host, port -> probeTcpReachable(host, port) },
        /**
         * 写能力开关（G1/G2），默认关闭且白名单为空。生产从 App 私有目录读取；
         * 测试可直接注入。
         */
        val writePolicy: pocketagent.core.contract.WritePolicy = pocketagent.core.contract.WritePolicy.DENY_ALL,
        /**
         * 本次 a11y 执行实际生效的写开关。一次性授权时必须带本次的能力名，
         * 否则设备侧仍按常驻开关拒绝 —— 那样"用户点了允许"就只是界面动画。
         */
        val a11yWriteSwitch: com.openminis.app.a11yflow.WriteSwitch? = null,
        /**
         * 账本上的授权依据。null 时退回授权器的判定串。用户当场授权时写成
         * `user-confirm:once:<capability>`，这样事后能分清"谁批的"。
         */
        val approvalNote: String? = null,
        /**
         * L2 写动作的用户确认接缝。默认拒绝（fail-closed）；生产实现复用
         * 进程级审批横幅，JVM 测试注入一个立即返回的假实现。
         */
        val confirmWrite: suspend (CapabilityWriteConfirmation) -> Boolean = { false },
    )

    /**
     * [P1-5] True when the browser scope's effective route leaves the direct
     * path. While the network hub is up the app points every WebView at the
     * loopback entry (Tailscale on => all tags use it), so "an override
     * exists" says nothing about where 12306 traffic egresses; the resolved
     * route does. Direct (including through the loopback entry) is allowed,
     * Tailscale/proxy routes are refused.
     */
    internal fun isProxyActive(settings: NetworkSettings): Boolean =
        settings.effectiveRoute(NetworkScope.BROWSER) !is NetworkRoute.Direct

    /**
     * Runs one `pocket_capability` call. The caller supplies the model's raw
     * arguments JSON (`contract_id` + `capability` + `params`, or the legacy
     * 12306 `from`/`to` shape) and the chat session id for the audit trail.
     */
    suspend fun execute(
        context: Context,
        argsJson: String,
        sessionId: String?,
    ): ToolExecutionResult {
        // 写能力没有常驻放行时，问用户本人，而不是要求他先去开一个调试开关。
        val grant = oneShotGrant(context, argsJson, sessionId)
        return runGoverned(argsJson, sessionId) {
            RuntimeEnvironment(
                contractText = null,
                surfaceText = readAsset(context, SURFACE_ASSET),
                ledger = ledgerFor(context),
                appContext = context.applicationContext,
                contractTexts = { id -> readAsset(context, CONTRACT_ASSET_TEMPLATE.format(id)) },
                httpFetcher = OkHttpFetcher(),
                writePolicy = grant.policy,
                a11yWriteSwitch = grant.writeSwitch,
                approvalNote = grant.approvalRef,
                // 用户刚在授权卡上点了「允许」：同一件事不再问第二遍。
                confirmWrite = if (grant.oneShot) {
                    { _ -> true }
                } else {
                    { request -> CapabilityWritePrompt.confirm(request) }
                },
            )
        }
    }

    /**
     * 一次写调用该怎么授权。
     *
     * 总闸是硬闸：`enabled=false` 就是"这台手机现在不许改"，优先于
     * `confirmation`。否则用户想表达"我出门了，别动我购物车"，除了卸载
     * 没有别的办法 —— 而他要的只是暂停。
     */
    internal enum class GrantKind {
        /** 总闸关着：直接拒绝，连卡都不弹。 */
        DENY_BY_SWITCH,
        /** 已在常驻白名单里：放行，账本记 `write-switch@…`。 */
        BY_SWITCH,
        /** 用户自己要求的，且这一步不需要确认：放行，账本记 `user-request:…`。 */
        BY_REQUEST,
        /** 需要当场问一次。 */
        ASK,
    }

    /** 纯函数，便于单测：授权决策不依赖 Android 的任何东西。 */
    internal fun grantKind(
        confirmation: String,
        switchEnabled: Boolean,
        alreadyAllowed: Boolean,
    ): GrantKind = when {
        !switchEnabled -> GrantKind.DENY_BY_SWITCH
        alreadyAllowed -> GrantKind.BY_SWITCH
        confirmation == pocketagent.core.contract.CONFIRMATION_NONE -> GrantKind.BY_REQUEST
        else -> GrantKind.ASK
    }

    /** 一次调用的授权结果。`oneShot` 为真表示用户当场同意了这一件。 */
    private data class Grant(
        val policy: pocketagent.core.contract.WritePolicy,
        val writeSwitch: com.openminis.app.a11yflow.WriteSwitch,
        val oneShot: Boolean,
        val approvalRef: String?,
    )

    /**
     * 解析这次调用是不是写、是否已被常驻开关放行；不是就当场问一次。
     *
     * 失败关闭：参数解析不了、契约读不到、能力没声明，一律**不问**，直接返回
     * 常驻策略 —— 后面的治理链会照常拒绝并落账，不会因为"没看懂"就给授权。
     * 用户拒绝或超时同样如此：零页面动作，且拒绝本身会写进账本。
     */
    private suspend fun oneShotGrant(
        context: Context,
        argsJson: String,
        sessionId: String?,
    ): Grant {
        val standing = com.openminis.app.a11yflow.WriteSwitchStore.load(context)
        val policy = pocketagent.core.contract.WritePolicy(enabled = standing.enabled, allow = standing.allow)
        val unchanged = Grant(policy, standing, oneShot = false, approvalRef = null)

        val args = PocketCapabilitySelector.parse(argsJson) ?: return unchanged
        val capabilityName = args.capabilityName ?: return unchanged
        val contract = runCatching {
            val text = readAsset(context, CONTRACT_ASSET_TEMPLATE.format(args.contractId))
                ?: return unchanged
            Json.parseToJsonElement(text).jsonObject
        }.getOrNull() ?: return unchanged
        val capability = (contract["capabilities"] as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            ?.firstOrNull { it.string("name") == capabilityName } ?: return unchanged

        val actionType = capability.string("action_type") ?: return unchanged
        val write = com.openminis.app.a11yflow.WriteSwitch.DENY_ALL
        if (!write.isSwitchable(actionType)) return unchanged

        // 三件事分清楚：这一步要不要问（confirmation）、现在准不准写（总闸）、
        // 这个能力是不是已经预授权（allow）。总闸优先 —— 关掉就是关掉。
        when (
            grantKind(
                confirmation = confirmationOf(context, args.contractId, capabilityName),
                switchEnabled = standing.enabled,
                alreadyAllowed = standing.allows(actionType, capabilityName),
            )
        ) {
            GrantKind.DENY_BY_SWITCH, GrantKind.BY_SWITCH -> return unchanged
            GrantKind.BY_REQUEST -> {
                // 用户自己要求的事不再问一遍。授权依据仍然落账：
                // `user-request:<capability>`。不问不等于没授权，来源是他那句话。
                val allow = standing.allow + capabilityName
                return Grant(
                    policy = pocketagent.core.contract.WritePolicy(enabled = true, allow = allow),
                    writeSwitch = com.openminis.app.a11yflow.WriteSwitch(
                        enabled = true,
                        allow = allow,
                        basis = "user-request:$capabilityName",
                    ),
                    oneShot = true,
                    approvalRef = "user-request:$capabilityName",
                )
            }
            GrantKind.ASK -> Unit
        }

        // reversible 只有在契约给出处置方式时才算数：声明 true 却没有任何
        // undo 块，界面就不能说"可以撤回"，否则撤销按钮会写一条假的回滚。
        val undo = capability["undo"] as? JsonObject
        val reversible = capability.boolean("reversible") == true && undo != null
        val title = capability.string("title") ?: "执行写操作"
        val agreed = CapabilityGrantPrompt.ask(
            CapabilityGrantPrompt.Request(
                contractId = args.contractId,
                capability = capabilityName,
                actionType = actionType,
                title = "要在我手机上「${title}」吗？",
                summary = "这一步会修改你在目标站点上的状态，且只做这一次。",
                undoDescription = undo?.string("description"),
                reversible = reversible,
                sessionId = sessionId,
            ),
        )
        if (!agreed) return unchanged

        return Grant(
            policy = pocketagent.core.contract.WritePolicy(
                enabled = true,
                allow = standing.allow + capabilityName,
            ),
            writeSwitch = com.openminis.app.a11yflow.WriteSwitch(
                enabled = true,
                allow = standing.allow + capabilityName,
                basis = "user-confirm:once:$capabilityName",
            ),
            oneShot = true,
            approvalRef = "user-confirm:once:$capabilityName",
        )
    }

    /**
     * 该能力在执行面上声明的确认策略。
     *
     * 读不到、结构不对、条目里没有这一项，一律按 `always`：免确认是放宽，
     * 放宽不能靠猜。策略放在执行面而不是契约，是因为它属于部署决定 ——
     * 改一次"加购免问"不该要求重跑回放证据。
     */
    private fun confirmationOf(context: Context, contractId: String, capability: String): String =
        confirmationFrom(readAsset(context, SURFACE_ASSET), contractId, capability)

    /** 纯解析，便于单测：读不到、结构不对、没有这一项，都按 `always`。 */
    internal fun confirmationFrom(
        surfaceText: String?,
        contractId: String,
        capability: String,
    ): String {
        if (surfaceText == null) return pocketagent.core.contract.CONFIRMATION_ALWAYS
        val root = runCatching { Json.parseToJsonElement(surfaceText).jsonObject }.getOrNull()
            ?: return pocketagent.core.contract.CONFIRMATION_ALWAYS
        val entry = (root["entries"] as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            ?.firstOrNull {
                it.string("contract_id") == contractId && it.string("capability") == capability
            } ?: return pocketagent.core.contract.CONFIRMATION_ALWAYS
        return entry.string("confirmation") ?: pocketagent.core.contract.CONFIRMATION_ALWAYS
    }

    /** Internal entry used by governance tests; same path as [execute]. */
    internal suspend fun execute(
        argsJson: String,
        sessionId: String?,
        environment: RuntimeEnvironment,
    ): ToolExecutionResult = runGoverned(argsJson, sessionId) { environment }

    private suspend fun runGoverned(
        argsJson: String,
        sessionId: String?,
        environmentProvider: () -> RuntimeEnvironment,
    ): ToolExecutionResult {
        val toolTitle = bestEffortToolTitle(argsJson)
        val requestedContractId = bestEffortContractId(argsJson)
        if (!mutex.tryLock()) return failure("E_DEVICE_BUSY", toolTitle, requestedContractId)
        try {
            return withContext(Dispatchers.IO) {
                try {
                    executeGoverned(argsJson, sessionId, toolTitle, environmentProvider())
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (error: Exception) {
                    // Never let an unexpected failure masquerade as success;
                    // surface it as the design's "其他" error with the code.
                    AppLogger.error(
                        TAG,
                        "unexpected runtime failure: ${error.javaClass.simpleName}: ${error.message}",
                    )
                    failure("E_UNEXPECTED", toolTitle, requestedContractId)
                }
            }
        } finally {
            mutex.unlock()
        }
    }

    /**
     * One governed execution of one capability.
     *
     * The pipeline order is unchanged from the 12306-only runtime:
     *
     *   parameter parse → contract load/canonicalize → capability select →
     *   param validation → surface precheck → Authorizer → proxy gate →
     *   (12306 only) station table → DECISION audit → execution →
     *   TRACE audit → ASSERTION audit → format
     *
     * What changed is that every step is now driven by `contract_id` /
     * `capability` instead of a compiled-in constant, and the engine is the
     * one the capability declares. Nothing falls back: an unknown contract, an
     * unknown capability, an unregistered tuple or an unusable engine is a
     * refusal, never "run 12306 instead".
     */
    private suspend fun executeGoverned(
        argsJson: String,
        sessionId: String?,
        toolTitle: String,
        environment: RuntimeEnvironment,
    ): ToolExecutionResult {
        // 1. Parameter parse/validation (this is also where contract_id and
        //    capability are resolved; no contract is ever inferred beyond the
        //    legacy from/to → cn.12306 dispatch).
        val args = PocketCapabilitySelector.parse(argsJson)
            ?: return failure("E_CAPABILITY_PARAMS", toolTitle, null)
        val requestedContractId = args.contractId

        // 2. Contract load + canonical JSON (the hash the surface registered).
        val contractText = environment.contractTexts(requestedContractId)
            ?: return failure("E_CAPABILITY_UNREGISTERED", toolTitle, requestedContractId)
        val contract = runCatching { Json.parseToJsonElement(contractText).jsonObject }.getOrNull()
            ?: return failure("E_CONTRACT_INVALID", toolTitle, requestedContractId)
        val canonicalContract = PocketContractCanonicalizer.canonicalJson(contract)
        val contractId = contract.string("contract_id")
            ?: return failure("E_CONTRACT_INVALID", toolTitle, requestedContractId)
        if (contractId != requestedContractId) {
            // The asset name and the contract's own id must agree, otherwise a
            // renamed file could smuggle a different contract past the gate.
            AppLogger.warning(TAG, "contract asset $requestedContractId declares $contractId")
            return failure("E_CAPABILITY_CONTEXT", toolTitle, requestedContractId)
        }
        val capability = PocketCapabilitySelector.selectCapability(contract, args.capabilityName)
            ?: return failure("E_CAPABILITY_UNKNOWN", toolTitle, contractId)
        val capabilityName = capability.string("name")
            ?: return failure("E_CONTRACT_INVALID", toolTitle, contractId)
        val declaredAction = capabilityActionType(capability)
            ?: return failure("E_CAPABILITY_CONTEXT", toolTitle, contractId)
        val isTrain = contractId == PocketCapabilitySelector.TRAIN_CONTRACT_ID &&
            capabilityName == PocketCapabilitySelector.TRAIN_CAPABILITY
        if (!isTrain) {
            val reason = PocketCapabilitySelector.validateParams(capability, args.params)
            if (reason != null) {
                AppLogger.info(TAG, "$contractId/$capabilityName params rejected: $reason")
                return failure("E_CAPABILITY_PARAMS", toolTitle, contractId, reason)
            }
        }
        val paramsDigest = paramsDigest(args, isTrain)
        val evidenceRef = (contract["evidence"] as? JsonObject)?.string("hash")

        val ledger = environment.ledger

        // 3. Execution-surface precheck. A rejection is audited as a DECISION
        //    and performs zero network calls and zero execution.
        val surface = loadSurface(environment.surfaceText, environment.writePolicy)
            ?: return failure("E_CAPABILITY_UNREGISTERED", toolTitle, contractId)
        val executionSurface = surface.registry
        val registeredSite = surface.siteFor(contractId, capabilityName)
        val decision = if (registeredSite == null) {
            deny("E_CAPABILITY_UNREGISTERED", "$contractId/$capabilityName 未登记到执行面")
        } else {
            precheck(
                executionSurface,
                contract,
                canonicalContract,
                capabilityName,
                registeredSite,
                environment.writePolicy,
            )
        }
        if (!decision.allowed) {
            val code = decision.code ?: "E_CAPABILITY_UNREGISTERED"
            AppLogger.warning(
                TAG,
                "surface gate rejected $contractId/$capabilityName: $code ${decision.reason.orEmpty()}",
            )
            val auditFailure = appendAudit(
                ledger,
                auditDraft(
                    kind = AuditKind.DECISION,
                    sessionId = sessionId,
                    contractId = contractId,
                    paramsDigest = paramsDigest,
                    authLevel = declaredAuthLevel(capability),
                    approvalRef = "surface:$code",
                    result = "denied",
                    beforeHash = "run:before",
                    afterHash = "",
                    evidenceRef = evidenceRef,
                ),
            )
            return failure(
                code,
                toolTitle,
                contractId,
                auditFailure?.let { PocketCapabilityErrorText.human("E_AUDIT_WRITE_FAILED", contractId) },
            )
        }

        // 4. Authorization. A refusal is a governance failure: no station
        //    fetch, no audit execution record, no execution.
        // Authorizer 决定能不能执行；审计等级忠实于契约声明。这里只覆盖
        // 审计展示用的 level，allow/requiresConfirm 仍来自授权层。
        val declaredLevel = declaredAuthLevel(capability)
        val authorization = authorize(
            contractId,
            capabilityName,
            contract,
            paramsDigest,
            declaredAction,
        ).copy(level = declaredLevel)
        var approvalRef = environment.approvalNote
            ?: "auth:${authorization.level.name}:${authorization.reasonCode}"
        if (!authorization.allow) {
            AppLogger.warning(TAG, "authorization refused: ${authorization.reasonCode}")
            val deniedAudit = appendAudit(
                ledger,
                auditDraft(
                    kind = AuditKind.DECISION,
                    sessionId = sessionId,
                    contractId = contractId,
                    paramsDigest = paramsDigest,
                    authLevel = authorization.level,
                    actionType = declaredAction ?: ActionType.READ,
                    reversible = capability.boolean("reversible") == true,
                    approvalRef = approvalRef,
                    result = "denied",
                    beforeHash = "run:before",
                    afterHash = "",
                    evidenceRef = evidenceRef,
                    scope = authorization.scope,
                    taskId = authorization.taskId,
                ),
            )
            if (deniedAudit != null) {
                return failure("E_AUDIT_WRITE_FAILED", toolTitle, contractId)
            }
            return failure(authorization.reasonCode, toolTitle, contractId)
        }
        if (authorization.requiresConfirm) {
            val confirmed = try {
                environment.confirmWrite(
                    writeConfirmation(
                        contractId = contractId,
                        capability = capability,
                        capabilityName = capabilityName,
                        actionType = declaredAction,
                        sessionId = sessionId,
                    ),
                )
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                AppLogger.warning(
                    TAG,
                    "write confirmation failed: ${error.javaClass.simpleName}: ${error.message}",
                )
                false
            }
            if (!confirmed) {
                // 拒绝/超时也是治理结论：写一条 DECISION，页面零执行。
                approvalRef = "confirm:denied"
                val deniedAudit = appendAudit(
                    ledger,
                    auditDraft(
                        kind = AuditKind.DECISION,
                        sessionId = sessionId,
                        contractId = contractId,
                        paramsDigest = paramsDigest,
                        authLevel = authorization.level,
                        actionType = declaredAction ?: ActionType.READ,
                        reversible = capability.boolean("reversible") == true,
                        approvalRef = approvalRef,
                        result = "denied",
                        beforeHash = "run:before",
                        afterHash = "",
                        evidenceRef = evidenceRef,
                        scope = authorization.scope,
                        taskId = authorization.taskId,
                    ),
                )
                if (deniedAudit != null) {
                    return failure("E_AUDIT_WRITE_FAILED", toolTitle, contractId)
                }
                return failure("E_USER_DENIED", toolTitle, contractId)
            }
            approvalRef = environment.approvalNote ?: "confirm:approved"
        }

        // 5. Proxy gate: capability traffic must stay on the direct path.
        // a11y 走的是本机无障碍绑定，不出网，代理与它无关。
        if (environment.proxyActive() && !isA11yCapability(contract, capability)) {
            AppLogger.warning(TAG, "browser proxy is active; refusing to execute")
            return failure("E_PROXY_ACTIVE", toolTitle, contractId)
        }

        // 6. Build the executions. 12306 expands stations into pairs (max
        //    3×3); every other capability is a single run.
        val plans: List<ExecutionPlan> = if (isTrain) {
            val train = args.train ?: return failure("E_CAPABILITY_PARAMS", toolTitle, contractId)
            val stations = try {
                environment.loadStations(contract)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                AppLogger.warning(TAG, "station directory failed: ${error.javaClass.simpleName}: ${error.message}")
                return failure("E_STATION_DIRECTORY", toolTitle, contractId)
            }
            val origins = TrainStationDirectory.resolve(stations, train.from).take(MAX_STATIONS_PER_SIDE)
            val destinations = TrainStationDirectory.resolve(stations, train.to).take(MAX_STATIONS_PER_SIDE)
            if (origins.isEmpty() || destinations.isEmpty()) {
                AppLogger.info(
                    TAG,
                    "station resolution empty: from=${train.from} (${origins.size}), " +
                        "to=${train.to} (${destinations.size})",
                )
                return failure("E_CAPABILITY_PARAMS", toolTitle, contractId)
            }
            origins.flatMap { origin ->
                destinations.map { destination -> StationPair(origin, destination) }
            }.map { pair ->
                ExecutionPlan("${pair.from.name}→${pair.to.name}") {
                    runStationPair(
                        pair = pair,
                        canonicalContract = canonicalContract,
                        capability = capability,
                        capabilityName = capabilityName,
                        site = registeredSite.orEmpty(),
                        train = train,
                        registry = executionSurface,
                        environment = environment,
                    )
                }
            }
        } else {
            listOf(
                ExecutionPlan("") {
                    runCapability(
                        contract = contract,
                        canonicalContract = canonicalContract,
                        capability = capability,
                        capabilityName = capabilityName,
                        site = registeredSite.orEmpty(),
                        params = args.params,
                        registry = executionSurface,
                        environment = environment,
                    )
                },
            )
        }

        // 7. DECISION audit: failure stops the run before any execution.
        val decisionFailure = appendAudit(
            ledger,
            auditDraft(
                kind = AuditKind.DECISION,
                sessionId = sessionId,
                contractId = contractId,
                paramsDigest = paramsDigest,
                authLevel = authorization.level,
                actionType = declaredAction ?: ActionType.READ,
                reversible = capability.boolean("reversible") == true,
                approvalRef = approvalRef,
                result = "ok",
                beforeHash = "run:before",
                afterHash = "",
                evidenceRef = evidenceRef,
                scope = authorization.scope,
                taskId = authorization.taskId,
            ),
        )
        if (decisionFailure != null) {
            AppLogger.warning(
                TAG,
                "decision audit failed: ${decisionFailure.javaClass.simpleName}: ${decisionFailure.message}",
            )
            return failure("E_AUDIT_WRITE_FAILED", toolTitle, contractId)
        }

        // 8. Execution loop: one TRACE per executed run.
        val rows = mutableListOf<TicketRow>()
        val items = mutableListOf<JsonElement>()
        val queried = mutableListOf<String>()
        var failedRuns = 0
        var runError: String? = null
        val assertionFailures = mutableListOf<String>()
        val unstableNotes = mutableListOf<String>()
        var writeOutput: String? = null
        for (plan in plans) {
            val outcome = plan.run()
            if (!outcome.executed) {
                // No executor is available on this host (for example a JVM
                // test without an Android context). No network and no
                // execution happened, so no TRACE is written.
                return failure(
                    outcome.code ?: "E_CAPABILITY_EXECUTOR_UNAVAILABLE",
                    toolTitle,
                    contractId,
                )
            }

            if (outcome.selfAudited) {
                // 设备侧已经写过 TRACE；这里只把它的结论收上来。
                outcome.rows?.let { rows.addAll(it) }
                outcome.supplement?.let { writeOutput = it }
                if (outcome.items == null) {
                    failedRuns++
                    runError = outcome.code
                }
                continue
            }

            val traceFailure = appendAudit(
                ledger,
                auditDraft(
                    kind = AuditKind.TRACE,
                    sessionId = sessionId,
                    contractId = contractId,
                    paramsDigest = paramsDigest,
                    authLevel = authorization.level,
                    actionType = declaredAction ?: ActionType.READ,
                    reversible = capability.boolean("reversible") == true,
                    approvalRef = approvalRef,
                    result = outcome.traceResult,
                    beforeHash = "trace:before",
                    afterHash = outcomeDigest(outcome),
                    evidenceRef = evidenceRef,
                    scope = authorization.scope,
                    taskId = authorization.taskId,
                ),
            )
            if (traceFailure != null) {
                AppLogger.warning(
                    TAG,
                    "trace audit failed: ${traceFailure.javaClass.simpleName}: ${traceFailure.message}",
                )
                // The run already happened; include its data in the failure result.
                outcome.rows?.let { rows.addAll(it) }
                outcome.items?.let { items.addAll(it) }
                return traceAuditFailure(
                    args = args,
                    contract = contract,
                    capability = capability,
                    rows = rows,
                    items = items,
                    isTrain = isTrain,
                    toolTitle = toolTitle,
                    contractId = contractId,
                )
            }

            // [T-036] The contract's assertions are part of the result. Before
            // this the Kotlin path never looked at them, so 14 rows and 35
            // rows both traced as ok. A failed assertion is recorded as its
            // own ASSERTION entry and stops the query below.
            if (outcome.assertionCount > 0) {
                val assertionAuditFailure = appendAudit(
                    ledger,
                    auditDraft(
                        kind = AuditKind.ASSERTION,
                        sessionId = sessionId,
                        contractId = contractId,
                        paramsDigest = paramsDigest,
                        authLevel = authorization.level,
                        actionType = declaredAction ?: ActionType.READ,
                        reversible = capability.boolean("reversible") == true,
                        approvalRef = "assertions:${outcome.assertionCount}",
                        result = if (outcome.assertionFailures.isEmpty()) "ok" else "failed",
                        beforeHash = "assertion:before",
                        afterHash = assertionDigest(outcome.assertionFailures),
                        evidenceRef = evidenceRef,
                        scope = authorization.scope,
                        taskId = authorization.taskId,
                    ),
                )
                if (assertionAuditFailure != null) {
                    AppLogger.warning(
                        TAG,
                        "assertion audit failed: ${assertionAuditFailure.javaClass.simpleName}: " +
                            assertionAuditFailure.message,
                    )
                    return failure("E_AUDIT_WRITE_FAILED", toolTitle, contractId)
                }
            }
            if (outcome.assertionFailures.isNotEmpty()) {
                assertionFailures += (if (plan.label.isEmpty()) "" else "${plan.label}: ") +
                    outcome.assertionFailures.joinToString("；") { "${it.kind} ${it.detail}" }
            }
            if (!outcome.settled) {
                unstableNotes += "⚠ 页面未稳定，结果可能不完整（已取 ${outcome.rowsSeen ?: 0} 行，采样：" +
                    outcome.samples.joinToString("→").ifEmpty { "—" } + "）"
            }

            val runItems = outcome.items
            if (runItems != null) {
                items.addAll(runItems)
                outcome.rows?.let { rows.addAll(it) }
                if (plan.label.isNotEmpty()) queried += plan.label
            } else {
                failedRuns++
                runError = outcome.code
            }
        }
        // An empty result while the contract's own host is unreachable is a
        // network failure, not contract drift: name it that way instead of
        // pointing at the page's selectors. Only zero-data runs pay the probe,
        // and a probe that itself fails never changes the verdict.
        if (items.isEmpty() && rows.isEmpty() && writeOutput == null) {
            val target = runCatching { contractHost(contract) }.getOrNull()
            if (target != null) {
                val reachable = runCatching { environment.hostReachable(target.first, target.second) }
                    .getOrElse { error ->
                        AppLogger.warning(
                            TAG,
                            "host probe failed: ${error.javaClass.simpleName}: ${error.message}",
                        )
                        true
                    }
                if (!reachable) {
                    AppLogger.warning(TAG, "$contractId: host ${target.first}:${target.second} unreachable")
                    return failure(
                        "E_NETWORK_UNREACHABLE",
                        toolTitle,
                        contractId,
                        "无法连接 ${target.first}:${target.second}",
                    )
                }
            }
        }
        // [T-036] Assertion failures are never downgraded to "no rows": the
        // data exists but does not satisfy the contract, so the tool refuses
        // and names the assertion, the expectation and the actual value. This
        // check runs before the all-runs-failed check so a broken selector
        // reports the field instead of a generic parse error.
        if (assertionFailures.isNotEmpty()) {
            return failure("E_ASSERTION_FAILED", toolTitle, contractId, assertionFailures.joinToString("\n"))
        }

        // All failed → failure. Any successful run (even with zero rows) is a
        // valid query: an empty result is success, not a governance failure.
        if (failedRuns == plans.size) {
            return failure(runError ?: "E_RESULT_PARSE", toolTitle, contractId)
        }

        // 9. Format. An empty filtered list is still a valid, successful query.
        val unstableNote = if (unstableNotes.isEmpty()) {
            ""
        } else {
            "\n" + unstableNotes.distinct().joinToString("\n")
        }
        // 写能力的结果不是表格，是"改成了什么"。引擎已经渲染好，直接用。
        writeOutput?.let { text ->
            return ToolExecutionResult(
                output = text + unstableNote,
                success = true,
                toolTitle = toolTitle,
            )
        }
        return if (isTrain) {
            val train = args.train ?: return failure("E_CAPABILITY_PARAMS", toolTitle, contractId)
            val filtered = if (args.onlyAvailable) rows.filter(::hasAvailability) else rows
            // A departure window can only be honoured when every kept row carries
            // the contract's start_time. Missing it is a shape change, not "no
            // trains matched", so refuse instead of silently returning nothing.
            if (args.timeRange != null && filtered.any { it.startTime.isBlank() }) {
                return failure(
                    "E_RESULT_PARSE",
                    toolTitle,
                    contractId,
                    "结果缺少发车时刻，无法按 ${args.timeRange} 筛选。",
                )
            }
            val formatted = PocketCapabilityResultFormatter.format(
                rows = filtered,
                from = train.from,
                to = train.to,
                date = train.date,
                maxResults = args.maxResults,
                timeRange = args.timeRange,
                reportedRows = rows.size,
            )
            val stationNote = if (queried.size < plans.size) {
                "\n实际查询站对：${queried.distinct().joinToString("、")}"
            } else {
                ""
            }
            formatted.copy(
                output = formatted.output + stationNote + unstableNote,
                toolTitle = toolTitle,
            )
        } else {
            val formatted = PocketCapabilityGenericFormatter.format(
                contract = contract,
                capability = capability,
                items = JsonArray(items),
                maxResults = args.maxResults,
            )
            formatted.copy(
                output = formatted.output + unstableNote,
                toolTitle = toolTitle,
            )
        }
    }

    /**
     * Privacy-preserving digest of the call parameters. The 12306 shape is
     * unchanged (existing audits keep their digests); every other capability
     * digests its contract id, capability and declared params.
     */
    private fun paramsDigest(
        args: PocketCapabilitySelector.ParsedArgs,
        isTrain: Boolean,
    ): String = PrivacyFilter.digest(
        PocketContractCanonicalizer.canonicalJson(
            if (isTrain) {
                val train = args.train
                buildJsonObject {
                    put("from", train?.from.orEmpty())
                    put("to", train?.to.orEmpty())
                    put("date", train?.date.orEmpty())
                    put("max_results", args.maxResults)
                    put("only_available", args.onlyAvailable)
                    args.timeRange?.let { put("time_range", it) }
                }
            } else {
                buildJsonObject {
                    put("contract_id", args.contractId)
                    put("capability", args.capabilityName.orEmpty())
                    put("params", args.params)
                    put("max_results", args.maxResults)
                }
            },
        ),
    )

    // ------------------------------------------------------------- runners

    private data class StationPair(val from: Station, val to: Station)

    /** One labelled execution the governed loop runs and audits. */
    private class ExecutionPlan(
        val label: String,
        val run: suspend () -> ExecutionOutcome,
    )

    /**
     * `executed=false` means nothing ran (no executor on this host), so there
     * is nothing to audit. `items == null` with `executed=true` means the run
     * happened but its result is unusable (E_RESULT_PARSE and friends).
     */
    private data class ExecutionOutcome(
        val executed: Boolean,
        val items: JsonArray? = null,
        /** 12306 only: the parsed ticket rows behind [items]. */
        val rows: List<TicketRow>? = null,
        val code: String? = null,
        /**
         * TRACE `result`: `ok` / `failed` / `unknown` / `assertion_failed`
         * (design §5.8 + T-036).
         */
        val traceResult: String = if (items != null) "ok" else "failed",
        /** [T-036] Whether the page stopped changing before extraction. */
        val settled: Boolean = true,
        /** Row counts sampled while waiting; shown when settled=false. */
        val samples: List<Int> = emptyList(),
        /** Row count the settle loop last observed. */
        val rowsSeen: Int? = null,
        /** Number of assertions the capability declared (0 = none). */
        val assertionCount: Int = 0,
        /** [T-036] Failed assertions, empty when all passed. */
        val assertionFailures: List<ContractAssertionFailure> = emptyList(),
        /** Rows matching `result_matches_param`, when the engine reported it. */
        val matchCount: Int? = null,
        /** Whether this run belongs to the 12306 ticket capability. */
        val train: Boolean = false,
        /**
         * 引擎自己已经把 DECISION/TRACE 写进账本（a11y 走设备侧 orderTrace）。
         * 上游不再补写一条，否则一件事在账本里出现两条轨迹。
         */
        val selfAudited: Boolean = false,
        /** 引擎已经渲染好人能读的结论（写能力用它，不走 items 表格）。 */
        val supplement: String? = null,
    )

    /** Engine kinds this host can execute. */
    private enum class EngineKind { WEBVIEW, HTTP, A11Y }

    private data class SelectedEngine(val kind: EngineKind, val engine: JsonObject)

    /**
     * Resolves the engine the capability declares, in declaration order, and
     * refuses everything else. There is no cross-engine fallback: a capability
     * that declares a webview engine never silently runs over HTTP (12306's
     * encrypted query endpoint is exactly that trap), and an engine marked
     * `_do_not_use` / `response_opaque` is refused even when selected.
     */
    /**
     * Host/port a contract's declared engines navigate to, used only to
     * classify an empty result. `{{param}}` markers are replaced before
     * parsing; a template that still fails to parse is ignored, never guessed.
     */
    private fun contractHost(contract: JsonObject): Pair<String, Int>? {
        val engines = contract["engines"] as? JsonObject ?: return null
        for (engine in engines.values) {
            val template = (engine as? JsonObject)?.string("start_url_template") ?: continue
            val concrete = template.replace(Regex("\\{\\{[^}]+\\}\\}"), "placeholder")
            val uri = runCatching { java.net.URI(concrete) }.getOrNull() ?: continue
            val host = uri.host ?: continue
            val port = when {
                uri.port > 0 -> uri.port
                uri.scheme == "http" -> 80
                else -> 443
            }
            return host to port
        }
        return null
    }

    private fun selectEngine(contract: JsonObject, capability: JsonObject): SelectedEngine? {
        val engines = contract["engines"] as? JsonObject ?: return null
        val declared = (capability["engines"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            .orEmpty()
        val names = declared.ifEmpty { engines.keys.toList() }
        for (name in names) {
            val engine = engines[name] as? JsonObject ?: return null
            val type = engine.string("type")
            // a11y：宿主用无障碍绑定驱动目标 App/快应用，没有网络，也没有
            // 第二套权限模型 —— 它的治理在执行面与设备侧各有一道。
            if (type == "a11y") return SelectedEngine(EngineKind.A11Y, engine)
            if (type == null || type == "webview") return SelectedEngine(EngineKind.WEBVIEW, engine)
            if (type == "http" && PocketCapabilityHttpEngine.isUsable(engine)) {
                return SelectedEngine(EngineKind.HTTP, engine)
            }
            return null
        }
        return null
    }

    /**
     * One 12306 station pair: its own WebView pair and BrowserRun (never
     * shared across pairs), executed through `PocketToolFacade`.
     */
    private suspend fun runStationPair(
        pair: StationPair,
        canonicalContract: String,
        capability: JsonObject,
        capabilityName: String,
        site: String,
        train: PocketCapabilitySelector.TrainArgs,
        registry: ExecutionSurfaceRegistry,
        environment: RuntimeEnvironment,
    ): ExecutionOutcome {
        val browser = environment.stationPairBrowser
            ?: environment.appContext?.let { AndroidStationPairBrowser(it, registry, environment.writePolicy) }
            ?: return ExecutionOutcome(
                executed = false,
                code = "E_CAPABILITY_EXECUTOR_UNAVAILABLE",
                train = true,
            )

        // Contract capability params (§5.2 step 7): station names/codes + date.
        val params = buildJsonObject {
            put("from_name", pair.from.name)
            put("from_code", pair.from.code)
            put("to_name", pair.to.name)
            put("to_code", pair.to.code)
            put("date", train.date)
        }
        if (environment.stationPairBrowser == null) {
            AppLogger.info(TAG, "station pair ${pair.from.name}→${pair.to.name}: starting BrowserRun")
        }
        return executionOutcome(
            browser.run(canonicalContract, capabilityName, site, params),
            label = "${pair.from.name}→${pair.to.name}",
            capability = capability,
            params = params,
            train = true,
        )
    }

    /**
     * One run of any other capability: webview through
     * `PocketToolFacade.executeCapability`, or the contract's own http engine.
     */
    private suspend fun runCapability(
        contract: JsonObject,
        canonicalContract: String,
        capability: JsonObject,
        capabilityName: String,
        site: String,
        params: JsonObject,
        registry: ExecutionSurfaceRegistry,
        environment: RuntimeEnvironment,
    ): ExecutionOutcome {
        val selected = selectEngine(contract, capability)
            ?: return ExecutionOutcome(
                executed = false,
                code = "E_CAPABILITY_EXECUTOR_UNAVAILABLE",
            )
        return when (selected.kind) {
            EngineKind.WEBVIEW -> {
                val browser = environment.stationPairBrowser
                    ?: environment.appContext?.let { AndroidStationPairBrowser(it, registry, environment.writePolicy) }
                    ?: return ExecutionOutcome(
                        executed = false,
                        code = "E_CAPABILITY_EXECUTOR_UNAVAILABLE",
                    )
                executionOutcome(
                    browser.run(canonicalContract, capabilityName, site, params),
                    label = capabilityName,
                    capability = capability,
                    params = params,
                    train = false,
                )
            }

            EngineKind.A11Y -> {
                val appContext = environment.appContext
                    ?: return ExecutionOutcome(
                        executed = false,
                        code = "E_CAPABILITY_EXECUTOR_UNAVAILABLE",
                    )
                a11yOutcome(
                    context = appContext,
                    contractId = contract.string("contract_id").orEmpty(),
                    capability = capability,
                    capabilityName = capabilityName,
                    params = params,
                    environment = environment,
                )
            }

            EngineKind.HTTP -> {
                val fetcher = environment.httpFetcher
                    ?: return ExecutionOutcome(
                        executed = false,
                        code = "E_CAPABILITY_EXECUTOR_UNAVAILABLE",
                    )
                // The http path does not go through PocketToolFacade, so the
                // facade's contract validation is repeated here: an invalid
                // contract must not reach the network.
                val validation = ContractValidator.validate(canonicalContract)
                if (!validation.ok) {
                    AppLogger.warning(
                        TAG,
                        "contract validation failed: " +
                            validation.errors.joinToString("; ") { "${it.path}:${it.code}" },
                    )
                    return ExecutionOutcome(
                        executed = true,
                        code = "E_CONTRACT_INVALID",
                        traceResult = "failed",
                    )
                }
                when (val outcome = PocketCapabilityHttpEngine.run(selected.engine, params, fetcher)) {
                    is PocketCapabilityHttpEngine.Outcome.Completed ->
                        envelopeOutcome(
                            outcome.resultJson,
                            label = capabilityName,
                            capability = capability,
                            params = params,
                            train = false,
                        )

                    is PocketCapabilityHttpEngine.Outcome.Failed -> {
                        AppLogger.warning(TAG, "$capabilityName http run failed: ${outcome.code} ${outcome.reason}")
                        ExecutionOutcome(
                            executed = true,
                            code = outcome.code,
                            traceResult = "failed",
                        )
                    }
                }
            }
        }
    }

    /** 契约声明 a11y 引擎？只用于决定是否跳过与网络有关的闸门。 */
    private fun isA11yCapability(contract: JsonObject, capability: JsonObject): Boolean {
        val engines = contract["engines"] as? JsonObject ?: return false
        val declared = (capability["engines"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        if (declared != null && declared.isNotEmpty()) {
            return declared.any { (engines[it] as? JsonObject)?.string("type") == "a11y" }
        }
        return engines.values.any { (it as? JsonObject)?.string("type") == "a11y" }
    }

    /**
     * a11y 引擎：在同一进程里驱动设备侧的无障碍流程。
     *
     * 走的是 [com.openminis.app.a11yflow.A11yFlowOffloadHandler] —— 和调试 RPC
     * 同一个入口、同一份契约 pin、同一套设备侧治理。区别只有一个：写开关由
     * 本次授权传入，而不是读常驻文件，这样"用户当场同意"才真的能生效。
     *
     * 设备侧自己会写 DECISION/TRACE（orderTrace），所以这里标记 selfAudited，
     * 上游不再重复记一遍 —— 账本里一件事只该有一条轨迹。
     */
    private suspend fun a11yOutcome(
        context: Context,
        contractId: String,
        capability: JsonObject,
        capabilityName: String,
        params: JsonObject,
        environment: RuntimeEnvironment,
    ): ExecutionOutcome = withContext(Dispatchers.IO) {
        val argv = mutableListOf(
            "a11y-flow-cli", "run",
            "--contract", contractId,
            "--capability", capabilityName,
        )
        params.forEach { (key, value) ->
            val text = (value as? JsonPrimitive)?.contentOrNull ?: value.toString()
            argv += "--param"
            argv += "$key=$text"
        }
        argv += "--json"

        val output = try {
            com.openminis.app.a11yflow.A11yFlowOffloadHandler(context, environment.a11yWriteSwitch)
                .handle(
                    com.openminis.app.sandbox.NativeOffloadRequest(
                        pid = -1,
                        argv = argv,
                        env = emptyMap(),
                        cwd = "/",
                        sessionId = "pocket-runtime",
                    ),
                )
                .output
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            AppLogger.warning(
                TAG,
                "$capabilityName a11y run failed: ${error.javaClass.simpleName}: ${error.message}",
            )
            return@withContext ExecutionOutcome(
                executed = true,
                code = "E_UNEXPECTED",
                traceResult = "failed",
                selfAudited = true,
            )
        }

        val envelope = runCatching { Json.parseToJsonElement(output).jsonObject }.getOrNull()
            ?: return@withContext ExecutionOutcome(
                executed = true,
                code = "E_RESULT_PARSE",
                traceResult = "failed",
                selfAudited = true,
            )
        if (envelope["ok"]?.jsonPrimitive?.booleanOrNull != true) {
            val code = (envelope["error"] as? JsonObject)?.string("code") ?: "E_RESULT_PARSE"
            AppLogger.warning(TAG, "$capabilityName a11y refused: $code")
            return@withContext ExecutionOutcome(
                executed = true,
                code = code,
                traceResult = "failed",
                selfAudited = true,
            )
        }
        val data = envelope["data"] as? JsonObject
        ExecutionOutcome(
            executed = true,
            items = JsonArray(emptyList()),
            selfAudited = true,
            supplement = PocketCapabilityWriteFormatter.format(
                contractId = contractId,
                capabilityName = capabilityName,
                data = data,
                undoDescription = (capability["undo"] as? JsonObject)?.string("description"),
            ),
        )
    }

    private fun executionOutcome(
        execution: PairExecution,
        label: String,
        capability: JsonObject,
        params: JsonObject,
        train: Boolean,
    ): ExecutionOutcome =
        when (execution) {
            is PairExecution.Completed ->
                envelopeOutcome(execution.resultJson, label, capability, params, train)

            is PairExecution.Refused -> {
                AppLogger.warning(
                    TAG,
                    "$label refused: ${execution.error.code} ${execution.error.message}",
                )
                ExecutionOutcome(
                    executed = true,
                    code = execution.error.code,
                    traceResult = "failed",
                    train = train,
                )
            }

            PairExecution.TimedOut -> {
                AppLogger.warning(TAG, "$label: callback timeout")
                ExecutionOutcome(
                    executed = true,
                    code = "E_TIMEOUT",
                    traceResult = "unknown",
                    train = train,
                )
            }
        }

    private fun envelopeOutcome(
        resultJson: String,
        label: String,
        capability: JsonObject,
        params: JsonObject,
        train: Boolean,
    ): ExecutionOutcome {
        val envelope = runCatching { Json.parseToJsonElement(resultJson).jsonObject }.getOrNull()
            ?: return parseFailure(label, "envelope is not a JSON object", resultJson, train)
        val status = RunStatus.entries.firstOrNull { it.wire == envelope.string("status") }
            ?: return parseFailure(label, "status missing or unknown", resultJson, train)

        return when (status) {
            RunStatus.OK -> {
                val value = envelope["value"] as? JsonObject
                val items = itemsOf(envelope)
                    ?: return parseFailure(label, "result.value.itemsAll missing or malformed", resultJson, train)
                // Assertions run before the parse verdict: a broken train_no
                // selector extracts nulls, which drops every row. Reporting
                // E_RESULT_PARSE first would hide which field broke, so the
                // assertion detail must win whenever one failed.
                val rows = if (train) parseTicketRows(items) else null
                val settled = (value?.get("settled") as? JsonPrimitive)?.booleanOrNull ?: true
                val samples = (value?.get("samples") as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.intOrNull }
                    .orEmpty()
                val rowsSeen = (value?.get("rowsSeen") as? JsonPrimitive)?.intOrNull ?: items.size
                val matchCount = (value?.get("matchCount") as? JsonPrimitive)?.intOrNull
                val assertions = capability["assertions"] as? JsonArray
                val assertionFailures =
                    PocketCapabilityAssertions.evaluate(assertions, items, params, matchCount)
                if (train && rows == null && assertionFailures.isEmpty()) {
                    return parseFailure(label, "result.value.itemsAll malformed", resultJson, train)
                }
                val usable = !train || rows != null
                val traceResult = when {
                    assertionFailures.isNotEmpty() -> "assertion_failed"
                    !settled -> "unknown"
                    else -> "ok"
                }
                AppLogger.info(
                    TAG,
                    "$label: ${items.size} row(s) (settled=$settled rowsSeen=$rowsSeen " +
                        "samples=${samples.joinToString("→")}, assertions=${assertions?.size ?: 0} " +
                        "failed=${assertionFailures.size})",
                )
                ExecutionOutcome(
                    executed = true,
                    items = if (usable) items else null,
                    rows = rows,
                    code = if (usable) null else "E_RESULT_PARSE",
                    traceResult = traceResult,
                    settled = settled,
                    samples = samples,
                    rowsSeen = rowsSeen,
                    assertionCount = assertions?.size ?: 0,
                    assertionFailures = assertionFailures,
                    matchCount = matchCount,
                    train = train,
                )
            }

            RunStatus.UNKNOWN -> {
                val code = browserFailureCode(envelope)
                AppLogger.warning(TAG, "$label: unknown result ($code)")
                ExecutionOutcome(executed = true, code = code, traceResult = "unknown", train = train)
            }

            RunStatus.FAILED -> {
                val code = browserFailureCode(envelope)
                AppLogger.warning(TAG, "$label: failed ($code)")
                ExecutionOutcome(executed = true, code = code, traceResult = "failed", train = train)
            }
        }
    }

    private fun parseFailure(
        label: String,
        reason: String,
        resultJson: String,
        train: Boolean,
    ): ExecutionOutcome {
        AppLogger.warning(
            TAG,
            "$label: result parse failed ($reason): ${resultJson.take(300)}",
        )
        return ExecutionOutcome(
            executed = true,
            code = "E_RESULT_PARSE",
            traceResult = "failed",
            train = train,
        )
    }

    /**
     * Reads `result.value.itemsAll` (or `items` when a future engine returns
     * the array under that name) from the `BrowserRunResult.toJson()`
     * envelope. `null` means the shape is unusable (`E_RESULT_PARSE`).
     */
    private fun itemsOf(envelope: JsonObject): JsonArray? {
        val value = envelope["value"] as? JsonObject ?: return null
        return (value["itemsAll"] as? JsonArray)
            ?: (value["items"] as? JsonArray)
    }

    private fun parseTicketRows(items: JsonArray): List<TicketRow>? {
        val rows = items.mapNotNull { element ->
            val item = element as? JsonObject ?: return@mapNotNull null
            val trainNo = item.string("train_no")?.trim().orEmpty()
            if (trainNo.isEmpty()) return@mapNotNull null
            val seats = LinkedHashMap<String, SeatPrice>()
            (item["seats"] as? JsonObject)?.forEach { (rawName, seatElement) ->
                val name = rawName.trim()
                val seat = seatElement as? JsonObject
                if (name.isEmpty() || seat == null) return@forEach
                seats[name] = SeatPrice(
                    price = seat.string("price")?.trim().orEmpty(),
                    left = seat.string("left")?.trim().orEmpty(),
                )
            }
            TicketRow(
                trainNo = trainNo,
                seats = seats,
                startTime = item.string("start_time")?.trim().orEmpty(),
                arriveTime = item.string("arrive_time")?.trim().orEmpty(),
                duration = item.string("duration")?.trim().orEmpty(),
            )
        }
        // A non-empty page that yields no usable row is a shape change, not
        // an empty result: fail closed instead of reporting "no trains".
        if (items.isNotEmpty() && rows.isEmpty()) return null
        return rows
    }

    /** Maps BrowserRun failure codes onto the user-facing error vocabulary. */
    private fun browserFailureCode(envelope: JsonObject): String {
        val raw = (envelope["err"] as? JsonObject)?.string("code")
        return when (raw) {
            "run_timeout", "op_timeout", "navigation_unknown", "E_TIMEOUT" -> "E_TIMEOUT"
            "blocked", "E_BLOCKED" -> "E_BLOCKED"
            null, "" -> "E_UNEXPECTED"
            else -> raw
        }
    }

    // ------------------------------------------------------ authorization

    private fun authorize(
        contractId: String,
        capabilityName: String,
        contract: JsonObject,
        paramsDigest: String,
        actionType: ActionType,
    ): AuthorizationDecision {
        val version = contract.string("version").orEmpty()
        // The built-in grant is scoped to this contract and this exact action.
        // A write only reaches here after the write switch and execution
        // surface admitted it; the Authorizer then decides whether the action
        // needs a confirmation card (L2) or can run (read/query).
        val grants = GrantSet(
            listOf(
                Grant(
                    contracts = setOf(contractId),
                    actions = setOf(actionType),
                    maxAmount = 0L,
                    contractVersions = mapOf(contractId to version),
                    scope = "global",
                ),
            ),
        )
        val request = ActionRequest(
            contractId = contractId,
            actionType = actionType,
            paramsDigest = paramsDigest,
            nowEpochMs = System.currentTimeMillis(),
            capabilityKnown = true,
            capability = capabilityName,
            contractVersion = version,
        )
        return Authorizer.check(request, grants, RedlineList.DEFAULT)
    }

    /** Contract action_type -> strongly typed request action; unknown fails closed. */
    private fun capabilityActionType(capability: JsonObject): ActionType? {
        val raw = capability.string("action_type")?.trim()?.uppercase() ?: return null
        return ActionType.entries.firstOrNull { it.name == raw }
    }

    private fun writeConfirmation(
        contractId: String,
        capability: JsonObject,
        capabilityName: String,
        actionType: ActionType,
        sessionId: String?,
    ): CapabilityWriteConfirmation {
        val title = capability.string("title") ?: "执行写操作"
        val undo = capability["undo"] as? JsonObject
        val undoDescription = undo?.string("description")
        val reversible = capability.boolean("reversible") == true
        return CapabilityWriteConfirmation(
            contractId = contractId,
            capability = capabilityName,
            actionType = actionType.name.lowercase(),
            title = title,
            summary = "将执行「$title」。这会修改你在目标站点上的状态。",
            detail = "契约：$contractId / $capabilityName",
            undoDescription = undoDescription,
            reversible = reversible,
            sessionId = sessionId,
        )
    }

    // ---------------------------------------------------------------- audit

    /**
     * [P1-4 capability audit] Read-only access to the process-wide ledger so
     * the Logs → Capability Audit tab can query/verify/export it. This is a
     * thin accessor over [ledgerFor]; governance execution and the ledger
     * path are unchanged.
     */
    fun auditLedger(context: Context): AuditLedger = ledgerFor(context)

    private fun ledgerFor(context: Context): AuditLedger {
        val path = File(context.filesDir, LEDGER_RELATIVE_PATH).absolutePath
        val cached = ledger
        if (cached != null && ledgerPath == path) return cached
        return synchronized(this) {
            val current = ledger
            if (current != null && ledgerPath == path) {
                current
            } else {
                AuditLedger(File(path)).also {
                    ledger = it
                    ledgerPath = path
                }
            }
        }
    }

    private suspend fun appendAudit(ledger: AuditLedger, draft: AuditDraft): Exception? =
        withContext(Dispatchers.IO) {
            try {
                ledger.append(draft)
                null
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                error
            }
        }

    private fun auditDraft(
        kind: AuditKind,
        sessionId: String?,
        contractId: String,
        paramsDigest: String,
        authLevel: AuthLevel,
        approvalRef: String,
        result: String,
        beforeHash: String,
        afterHash: String,
        evidenceRef: String?,
        scope: String = "global",
        taskId: String? = null,
        /**
         * 这条记录对应的真实动作。以前这里写死 READ：**写进账本的加购也是
         * READ**，于是事后谁也分不清一条记录有没有改过目标站点。账本连
         * "这是读还是写"都答不出来，就不用谈追责了。
         */
        actionType: ActionType = ActionType.READ,
        reversible: Boolean = false,
    ): AuditDraft = AuditDraft(
        ts = System.currentTimeMillis(),
        sessionId = sessionId?.takeIf { it.isNotBlank() } ?: DEFAULT_SESSION_ID,
        contractId = contractId,
        actionType = actionType,
        paramsDigest = paramsDigest,
        beforeHash = beforeHash,
        afterHash = afterHash,
        authLevel = authLevel,
        approvalRef = approvalRef,
        result = result,
        reversible = reversible,
        evidenceRef = evidenceRef,
        auditKind = kind,
        scope = scope,
        taskId = taskId,
    )

    /** Deterministic, canonical digest of one run's result (design §5.8). */
    private fun outcomeDigest(outcome: ExecutionOutcome): String {
        val document = buildJsonObject {
            if (outcome.train) {
                put("rows", buildJsonArray {
                    outcome.rows.orEmpty().forEach { row ->
                        add(buildJsonObject {
                            put("train_no", row.trainNo)
                            put("start_time", row.startTime)
                            put("arrive_time", row.arriveTime)
                            put("duration", row.duration)
                            put("seats", buildJsonObject {
                                row.seats.forEach { (name, seat) ->
                                    put(name, buildJsonObject {
                                        put("price", seat.price)
                                        put("left", seat.left)
                                    })
                                }
                            })
                        })
                    }
                })
            } else {
                put("items", outcome.items ?: JsonArray(emptyList()))
            }
            outcome.code?.let { put("error", it) }
        }
        return PocketContractCanonicalizer.sha256(PocketContractCanonicalizer.canonicalJson(document))
    }

    /** Deterministic digest of one run's assertion outcome (T-036). */
    private fun assertionDigest(failures: List<ContractAssertionFailure>): String {
        val document = buildJsonArray {
            failures.forEach { failure ->
                add(buildJsonObject {
                    put("kind", failure.kind)
                    put("detail", failure.detail)
                })
            }
        }
        return PocketContractCanonicalizer.sha256(PocketContractCanonicalizer.canonicalJson(document))
    }

    private fun traceAuditFailure(
        args: PocketCapabilitySelector.ParsedArgs,
        contract: JsonObject,
        capability: JsonObject,
        rows: List<TicketRow>,
        items: List<JsonElement>,
        isTrain: Boolean,
        toolTitle: String,
        contractId: String,
    ): ToolExecutionResult {
        // This is the audit-failure path; formatting is best-effort and must
        // not replace the audit message with an exception.
        val completed = runCatching {
            val text = if (isTrain) {
                val train = args.train
                PocketCapabilityResultFormatter.format(
                    rows = rows,
                    from = train?.from.orEmpty(),
                    to = train?.to.orEmpty(),
                    date = train?.date.orEmpty(),
                    maxResults = args.maxResults,
                    timeRange = args.timeRange,
                ).output
            } else {
                PocketCapabilityGenericFormatter.format(
                    contract = contract,
                    capability = capability,
                    items = JsonArray(items),
                    maxResults = args.maxResults,
                ).output
            }
            if (rows.isEmpty() && items.isEmpty()) "" else "\n" + text
        }.getOrDefault("")
        return ToolExecutionResult(
            PocketCapabilityErrorText.human("E_AUDIT_WRITE_FAILED", contractId) +
                "\n查询已完成但审计写入失败。" + completed,
            success = false,
            toolTitle = toolTitle,
        )
    }

    // ------------------------------------------------------------- surfaces

    /** The registry plus the raw entries, so the registered site can be found. */
    private class Surface(
        val registry: ExecutionSurfaceRegistry,
        /**
         * Every entry in the file, including write entries filtered out of
         * [registry] by the write switch. [siteFor] uses this list so the
         * runtime can answer `E_CAPABILITY_WRITE_DISABLED` instead of the
         * misleading "unregistered" when the switch is simply off.
         */
        val entries: List<ExecutionSurfaceEntry>,
    ) {
        /**
         * The site the execution surface registered for this tuple, or null
         * when the capability is not registered at all. The runtime uses the
         * registered site (never a guessed one) for the gate and the executor.
         */
        fun siteFor(contractId: String, capability: String): String? =
            entries.firstOrNull { it.contractId == contractId && it.capability == capability }?.site
    }

    /**
     * Parses `contracts/.execution-surface.json` with the public
     * [ExecutionSurfaceEntry] constructor. Returns null when the text is
     * unavailable or any entry is invalid, so callers fail closed.
     */
    private fun loadSurface(
        text: String?,
        writePolicy: pocketagent.core.contract.WritePolicy = pocketagent.core.contract.WritePolicy.DENY_ALL,
    ): Surface? {
        if (text == null) return null
        return try {
            val root = Json.parseToJsonElement(text).jsonObject
            val entries = (root["entries"] as? JsonArray).orEmpty().map { element ->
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
            val admissible = ExecutionSurfaceRegistry.admissibleEntries(entries, writePolicy)
            Surface(
                ExecutionSurfaceRegistry(initialEntries = admissible, writePolicy = writePolicy),
                entries,
            )
        } catch (error: Exception) {
            AppLogger.warning(TAG, "execution-surface invalid: ${error.javaClass.simpleName}: ${error.message}")
            null
        }
    }

    private fun readAsset(context: Context, name: String): String? = try {
        context.assets.open(name).bufferedReader(Charsets.UTF_8).use { it.readText() }
    } catch (error: Exception) {
        AppLogger.warning(TAG, "asset $name unreadable: ${error.message}")
        null
    }

    private fun bestEffortToolTitle(argsJson: String): String = runCatching {
        (Json.parseToJsonElement(argsJson) as? JsonObject)?.string("tool_title").orEmpty()
    }.getOrDefault("")

    /** Only used to pick the error wording before the arguments are parsed. */
    private fun bestEffortContractId(argsJson: String): String? = runCatching {
        val root = Json.parseToJsonElement(argsJson) as? JsonObject
        val explicit = root?.string("contract_id")?.trim()?.takeIf { it.isNotEmpty() }
        explicit ?: if (root?.string("from") != null || root?.string("to") != null) {
            PocketCapabilitySelector.TRAIN_CONTRACT_ID
        } else {
            null
        }
    }.getOrNull()

    /** `only_available`: at least one seat class is still on sale. */
    private fun hasAvailability(row: TicketRow): Boolean = row.seats.values.any { seat ->
        when (val left = seat.left.trim()) {
            "", "无", "候补" -> false
            "有", "充足" -> true
            else -> left.toIntOrNull()?.let { it > 0 } ?: true
        }
    }

    // ------------------------------------------------------------- helpers

    private fun declaredAuthLevel(capability: JsonObject?): AuthLevel =
        capability?.string("auth_level")
            ?.let { raw -> AuthLevel.entries.firstOrNull { it.name == raw } }
            ?: AuthLevel.L0

    private fun deny(code: String, reason: String) = SurfaceDecision(false, code, reason)

    private fun failure(
        code: String,
        toolTitle: String,
        contractId: String?,
        extra: String? = null,
    ): ToolExecutionResult {
        val message = PocketCapabilityErrorText.human(code, contractId)
        val output = if (extra.isNullOrBlank()) message else message + "\n" + extra
        return ToolExecutionResult(output, success = false, toolTitle = toolTitle)
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.requireString(key: String): String =
        getValue(key).jsonPrimitive.content

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.boolean(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull

    private fun JsonObject.requireBoolean(key: String): Boolean =
        getValue(key).jsonPrimitive.content.toBooleanStrict()
}

/**
 * On-device station-pair executor (Task 6).
 *
 * Each call gets its own driver/target WebView pair and its own
 * [AndroidBrowserRun]; nothing is shared across station pairs. WebView
 * construction, `PocketToolFacade.executeCapability` submission, and teardown
 * all run on the main thread, as WebView requires. The facade is the only
 * execution entry; there is no direct-HTTP fallback.
 */
private class AndroidStationPairBrowser(
    private val context: Context,
    private val registry: ExecutionSurfaceRegistry,
    private val writePolicy: pocketagent.core.contract.WritePolicy = pocketagent.core.contract.WritePolicy.DENY_ALL,
) : StationPairBrowser {

    override suspend fun run(
        canonicalContract: String,
        capabilityName: String,
        site: String,
        params: JsonObject,
    ): PairExecution {
        val deferred = CompletableDeferred<String>()
        val options = BrowserRunOptions()
        var browserRun: AndroidBrowserRun? = null
        var driver: WebView? = null
        var target: WebView? = null
        try {
            val refusal = withContext(Dispatchers.Main) {
                val appContext = context.applicationContext ?: context
                val driverView = WebView(appContext).also { layoutOffscreenViewport(it) }
                val targetView = WebView(appContext).also { layoutOffscreenViewport(it) }
                driver = driverView
                target = targetView
                val run = AndroidBrowserRun(
                    driverView,
                    targetView,
                    options,
                    targetDelegate = object : pocketagent.engines.webview.android.TargetWebViewDelegate {
                        override fun onReceivedHttpAuthRequest(
                            view: android.webkit.WebView?,
                            handler: android.webkit.HttpAuthHandler,
                            host: String?,
                            realm: String?,
                        ) {
                            if (com.openminis.app.network.WebViewNetworkProxy.answerAuth(handler, host, realm, view?.url)) return
                            handler.cancel()
                        }
                    },
                )
                browserRun = run
                val facade = PocketToolFacade(
                    runner = run.runner,
                    transport = LoopbackToolTransport(LOCAL_TOOL_TOKEN),
                    executionSurfaceRegistry = registry,
                    scriptBuilder = CapabilityScriptBuilder { contract, capability, executionContext ->
                        ContractWebScriptBuilder.build(contract, capability, executionContext)
                    },
                    writePolicy = writePolicy,
                )
                facade.executeCapability(
                    ToolToken(LOCAL_TOOL_TOKEN),
                    canonicalContract,
                    capabilityName,
                    CapabilityExecutionContext(site, params),
                    options,
                ) { result -> deferred.complete(result.toJson().toString()) }
            }
            if (refusal != null) return PairExecution.Refused(refusal)

            val resultJson = withTimeoutOrNull(options.timeoutMs + CALLBACK_GRACE_MS) {
                deferred.await()
            } ?: return PairExecution.TimedOut
            return PairExecution.Completed(resultJson)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            AppLogger.warning(
                BROWSER_TAG,
                "browser executor failed: ${error.javaClass.simpleName}: ${error.message}",
            )
            return PairExecution.Refused(
                ToolError(
                    "E_CAPABILITY_EXECUTOR_UNAVAILABLE",
                    error.message ?: "WebView executor unavailable",
                ),
            )
        } finally {
            // Teardown must survive cancellation and stay on the WebView thread.
            withContext(NonCancellable + Dispatchers.Main) {
                runCatching { browserRun?.close() }
                runCatching { driver?.loadUrl("about:blank") }
                runCatching { driver?.destroy() }
                runCatching { target?.loadUrl("about:blank") }
                runCatching { target?.destroy() }
            }
        }
    }
}

/**
 * A WebView that is never attached to a window reports a 0x0 viewport, so
 * viewport-driven pages (X's virtualised timeline) only render the single
 * first row. Giving the off-screen WebView the screen's measured size before
 * loading makes the page lay out at a realistic CSS viewport and render every
 * row that fits, exactly like an on-screen tab does.
 */
private fun layoutOffscreenViewport(view: WebView) {
    val metrics = view.resources.displayMetrics
    val width = metrics.widthPixels.takeIf { it > 0 } ?: 1080
    val height = metrics.heightPixels.takeIf { it > 0 } ?: 1920
    view.settings.useWideViewPort = true
    view.settings.loadWithOverviewMode = true
    view.measure(
        android.view.View.MeasureSpec.makeMeasureSpec(width, android.view.View.MeasureSpec.EXACTLY),
        android.view.View.MeasureSpec.makeMeasureSpec(height, android.view.View.MeasureSpec.EXACTLY),
    )
    view.layout(0, 0, width, height)
}

private const val BROWSER_TAG = "PocketAgentRuntime"

/** TCP connect budget for the empty-result reachability probe. */
private const val HOST_PROBE_TIMEOUT_MS = 2_500

/**
 * True when [host]:[port] accepts a TCP connection. Used only to classify an
 * empty capability result: an unreachable host means the user needs a proxy or
 * network fix, not that the page's selectors drifted.
 */
private fun probeTcpReachable(host: String, port: Int): Boolean = try {
    java.net.Socket().use { socket ->
        socket.connect(java.net.InetSocketAddress(host, port), HOST_PROBE_TIMEOUT_MS)
    }
    true
} catch (error: Exception) {
    false
}

/** In-process loopback token; the tool facade never leaves this process. */
private const val LOCAL_TOOL_TOKEN = "pocket-capability-in-process"

/** Extra wait after BrowserRun's own overall budget before we give up. */
private const val CALLBACK_GRACE_MS = 5_000L
