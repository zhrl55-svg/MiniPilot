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
    private const val CONTRACT_ASSET = "contracts/cn.12306.json"
    private const val SURFACE_ASSET = "contracts/.execution-surface.json"
    private const val LEDGER_RELATIVE_PATH = "pocket-agent/audit/ledger.jsonl"
    private const val DEFAULT_SESSION_ID = "local"

    /** Execution-site tuple registered for `cn.12306/query_tickets` (design §5.2). */
    private const val EXECUTION_SITE = "kyfw.12306.cn"

    private const val DEFAULT_MAX_RESULTS = 8
    private const val MAX_RESULTS = 20
    private const val MAX_STATIONS_PER_SIDE = 3
    private const val MAX_SALE_DAYS = 15L

    private val SHANGHAI: ZoneId = ZoneId.of("Asia/Shanghai")

    /** Departure window as the model sends it: `HH:mm-HH:mm`, inclusive. */
    private val TIME_WINDOW: Regex =
        Regex("""^([01]\d|2[0-3]):([0-5]\d)-([01]\d|2[0-3]):([0-5]\d)$""")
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
    ): SurfaceDecision {
        val contractId = contract.string("contract_id")
            ?: return deny("E_CAPABILITY_CONTEXT", "契约缺少 contract_id")
        val contractStatus = contract.string("status")
            ?: return deny("E_CAPABILITY_CONTEXT", "契约缺少 status")
        val site = (contract["domains"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            ?.firstOrNull { it.isNotBlank() }
            ?: return deny("E_CAPABILITY_CONTEXT", "契约缺少 domains")
        val capabilities = (contract["capabilities"] as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            .orEmpty()
        if (capabilities.isEmpty()) {
            return deny("E_CAPABILITY_CONTEXT", "契约缺少 capabilities")
        }

        val evidenceHash = (contract["evidence"] as? JsonObject)?.string("hash")
        val replayEvidenceHash = (contract["replay"] as? JsonObject)?.string("evidence_hash")
        val review = contract["review"] as? JsonObject
        val reviewed = !review?.string("by").isNullOrBlank() &&
            !review?.string("at").isNullOrBlank() &&
            (review["items"] as? JsonArray)?.isNotEmpty() == true
        val contractHash = PocketContractCanonicalizer.sha256(contractJsonCanonical)

        for (capability in capabilities) {
            val capabilityName = capability.string("name")
                ?: return deny("E_CAPABILITY_CONTEXT", "能力缺少 name")
            val actionType = capability.string("action_type")
                ?: return deny("E_CAPABILITY_CONTEXT", "能力缺少 action_type")
            if (actionType != "read" && actionType != "query") {
                return deny("E_CAPABILITY_WRITE_DISABLED", "当前执行面仅开放只读能力")
            }
            val authLevel = capability.string("auth_level")
                ?: return deny("E_CAPABILITY_CONTEXT", "能力缺少 auth_level")

            val decision = registry.check(
                contractId = contractId,
                site = site,
                capability = capabilityName,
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
     * Runs one `pocket_capability` query. The caller supplies the model's raw
     * arguments JSON (`from`/`to` required, `date`/`max_results`/
     * `only_available`/`time_range` optional) and the chat session id for the
     * audit trail.
     */
    suspend fun execute(
        context: Context,
        argsJson: String,
        sessionId: String?,
    ): ToolExecutionResult = runGoverned(argsJson, sessionId) {
        RuntimeEnvironment(
            contractText = readAsset(context, CONTRACT_ASSET),
            surfaceText = readAsset(context, SURFACE_ASSET),
            ledger = ledgerFor(context),
            appContext = context.applicationContext,
        )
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
        if (!mutex.tryLock()) return failure("E_DEVICE_BUSY", toolTitle)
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
                    failure("E_UNEXPECTED", toolTitle)
                }
            }
        } finally {
            mutex.unlock()
        }
    }

    private suspend fun executeGoverned(
        argsJson: String,
        sessionId: String?,
        toolTitle: String,
        environment: RuntimeEnvironment,
    ): ToolExecutionResult {
        // 1. Parameter parse/validation.
        val args = parseArgs(argsJson) ?: return failure("E_CAPABILITY_PARAMS", toolTitle)

        // 2. Contract load + canonical JSON (the hash the surface registered).
        val contractText = environment.contractText
            ?: return failure("E_CONTRACT_INVALID", toolTitle)
        val contract = runCatching { Json.parseToJsonElement(contractText).jsonObject }.getOrNull()
            ?: return failure("E_CONTRACT_INVALID", toolTitle)
        val canonicalContract = PocketContractCanonicalizer.canonicalJson(contract)
        val contractId = contract.string("contract_id")
            ?: return failure("E_CONTRACT_INVALID", toolTitle)
        val capability = primaryCapability(contract)
            ?: return failure("E_CONTRACT_INVALID", toolTitle)
        val capabilityName = capability.string("name")
            ?: return failure("E_CONTRACT_INVALID", toolTitle)
        val paramsDigest = PrivacyFilter.digest(
            PocketContractCanonicalizer.canonicalJson(
                buildJsonObject {
                    put("from", args.from)
                    put("to", args.to)
                    put("date", args.date)
                    put("max_results", args.maxResults)
                    put("only_available", args.onlyAvailable)
                    args.timeRange?.let { put("time_range", it) }
                },
            ),
        )
        val evidenceRef = (contract["evidence"] as? JsonObject)?.string("hash")

        val ledger = environment.ledger

        // 3. Execution-surface precheck. A rejection is audited as a DECISION
        //    and performs zero network calls and zero execution.
        val registry = loadSurfaceRegistry(environment.surfaceText)
        val surface = registry?.let { precheck(it, contract, canonicalContract) }
            ?: deny("E_CAPABILITY_UNREGISTERED", "执行面登记不可读")
        if (!surface.allowed) {
            val code = surface.code ?: "E_CAPABILITY_UNREGISTERED"
            AppLogger.warning(TAG, "surface gate rejected $contractId/$capabilityName: $code ${surface.reason.orEmpty()}")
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
            return failure(code, toolTitle, auditFailure?.let { PocketCapabilityErrors.human("E_AUDIT_WRITE_FAILED") })
        }
        // The precheck only allows a call when the registry loaded.
        val executionSurface = registry
            ?: return failure("E_CAPABILITY_UNREGISTERED", toolTitle)

        // 4. Authorization. A refusal is a governance failure: no station
        //    fetch, no audit execution record, no execution.
        val authorization = authorize(contractId, capabilityName, contract, paramsDigest)
        if (!authorization.allow || authorization.requiresConfirm) {
            AppLogger.warning(TAG, "authorization refused: ${authorization.reasonCode}")
            return failure(authorization.reasonCode, toolTitle)
        }

        // 5. Proxy gate: 12306 traffic must stay on the direct path.
        if (environment.proxyActive()) {
            AppLogger.warning(TAG, "browser proxy is active; refusing to execute")
            return failure("E_PROXY_ACTIVE", toolTitle)
        }

        // 6. Station table (contract-declared URL, after authorization only).
        val stations = try {
            environment.loadStations(contract)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            AppLogger.warning(TAG, "station directory failed: ${error.javaClass.simpleName}: ${error.message}")
            return failure("E_STATION_DIRECTORY", toolTitle)
        }
        val origins = TrainStationDirectory.resolve(stations, args.from).take(MAX_STATIONS_PER_SIDE)
        val destinations = TrainStationDirectory.resolve(stations, args.to).take(MAX_STATIONS_PER_SIDE)
        if (origins.isEmpty() || destinations.isEmpty()) {
            AppLogger.info(
                TAG,
                "station resolution empty: from=${args.from} (${origins.size}), " +
                    "to=${args.to} (${destinations.size})",
            )
            return failure("E_CAPABILITY_PARAMS", toolTitle)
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
                approvalRef = "auth:${authorization.level.name}:${authorization.reasonCode}",
                result = "ok",
                beforeHash = "run:before",
                afterHash = "",
                evidenceRef = evidenceRef,
                scope = authorization.scope,
                taskId = authorization.taskId,
            ),
        )
        if (decisionFailure != null) {
            AppLogger.warning(TAG, "decision audit failed: ${decisionFailure.javaClass.simpleName}: ${decisionFailure.message}")
            return failure("E_AUDIT_WRITE_FAILED", toolTitle)
        }

        // 8. Station-pair loop: at most 3 origins × 3 destinations (design §7.1).
        val pairs = origins.flatMap { origin ->
            destinations.map { destination -> StationPair(origin, destination) }
        }
        val rows = mutableListOf<TicketRow>()
        val queried = mutableListOf<String>()
        var failedPairs = 0
        var pairError: String? = null
        val assertionFailures = mutableListOf<String>()
        val unstableNotes = mutableListOf<String>()
        for (pair in pairs) {
            val outcome = runStationPair(
                pair = pair,
                canonicalContract = canonicalContract,
                capability = capability,
                capabilityName = capabilityName,
                args = args,
                registry = executionSurface,
                environment = environment,
            )
            if (!outcome.executed) {
                // No executor is available on this host (for example a JVM
                // test without an Android context). No network and no
                // execution happened, so no TRACE is written.
                return failure(outcome.code ?: "E_CAPABILITY_EXECUTOR_UNAVAILABLE", toolTitle)
            }

            val pairRows = outcome.rows
            val traceFailure = appendAudit(
                ledger,
                auditDraft(
                    kind = AuditKind.TRACE,
                    sessionId = sessionId,
                    contractId = contractId,
                    paramsDigest = paramsDigest,
                    authLevel = authorization.level,
                    approvalRef = "auth:${authorization.level.name}:${authorization.reasonCode}",
                    result = outcome.traceResult,
                    beforeHash = "trace:before",
                    afterHash = rowsDigest(pairRows.orEmpty(), outcome.code),
                    evidenceRef = evidenceRef,
                    scope = authorization.scope,
                    taskId = authorization.taskId,
                ),
            )
            if (traceFailure != null) {
                AppLogger.warning(TAG, "trace audit failed: ${traceFailure.javaClass.simpleName}: ${traceFailure.message}")
                // The pair already ran; include its data in the failure result.
                if (pairRows != null) rows += pairRows
                return traceAuditFailure(args, rows, toolTitle)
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
                        "assertion audit failed: ${assertionAuditFailure.javaClass.simpleName}: ${assertionAuditFailure.message}",
                    )
                    return failure("E_AUDIT_WRITE_FAILED", toolTitle)
                }
            }
            if (outcome.assertionFailures.isNotEmpty()) {
                assertionFailures += "${pair.from.name}→${pair.to.name}: " +
                    outcome.assertionFailures.joinToString("；") { "${it.kind} ${it.detail}" }
            }
            if (!outcome.settled) {
                unstableNotes += "⚠ 页面未稳定，结果可能不完整（已取 ${outcome.rowsSeen ?: 0} 行，采样：" +
                    outcome.samples.joinToString("→").ifEmpty { "—" } + "）"
            }

            if (pairRows != null) {
                rows += pairRows
                queried += "${pair.from.name}→${pair.to.name}"
            } else {
                failedPairs++
                pairError = outcome.code
            }
        }
        // [T-036] Assertion failures are never downgraded to "no rows": the
        // data exists but does not satisfy the contract, so the tool refuses
        // and names the assertion, the expectation and the actual value. This
        // check runs before the all-pairs-failed check so a broken selector
        // reports the field instead of a generic parse error.
        if (assertionFailures.isNotEmpty()) {
            return failure("E_ASSERTION_FAILED", toolTitle, assertionFailures.joinToString("\n"))
        }

        // All failed → failure. Any successful pair (even with zero rows) is a
        // valid query: an empty result is success, not a governance failure.
        if (failedPairs == pairs.size) {
            return failure(pairError ?: "E_RESULT_PARSE", toolTitle)
        }

        // 9. Format. An empty filtered list is still a valid, successful query.
        val filtered = if (args.onlyAvailable) rows.filter(::hasAvailability) else rows
        // A departure window can only be honoured when every kept row carries
        // the contract's start_time. Missing it is a shape change, not "no
        // trains matched", so refuse instead of silently returning nothing.
        if (args.timeRange != null && filtered.any { it.startTime.isBlank() }) {
            return failure(
                "E_RESULT_PARSE",
                toolTitle,
                "结果缺少发车时刻，无法按 ${args.timeRange} 筛选。",
            )
        }
        val formatted = PocketCapabilityResultFormatter.format(
            rows = filtered,
            from = args.from,
            to = args.to,
            date = args.date,
            maxResults = args.maxResults,
            timeRange = args.timeRange,
            reportedRows = rows.size,
        )
        val stationNote = if (queried.size < pairs.size) {
            "\n实际查询站对：${queried.distinct().joinToString("、")}"
        } else {
            ""
        }
        val unstableNote = if (unstableNotes.isEmpty()) {
            ""
        } else {
            "\n" + unstableNotes.distinct().joinToString("\n")
        }
        return formatted.copy(
            output = formatted.output + stationNote + unstableNote,
            toolTitle = toolTitle,
        )
    }

    // ------------------------------------------------- station-pair runner

    private data class StationPair(val from: Station, val to: Station)

    /** `executed=false` means no BrowserRun happened (nothing to audit). */
    private data class PairOutcome(
        val executed: Boolean,
        val rows: List<TicketRow>? = null,
        val code: String? = null,
        /**
         * TRACE `result`: `ok` / `failed` / `unknown` / `assertion_failed`
         * (design §5.8 + T-036).
         */
        val traceResult: String = if (rows != null) "ok" else "failed",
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
    )

    /**
     * Task 6 execution seam: one station pair gets its own WebView pair and
     * BrowserRun (never shared across pairs), runs the contract capability
     * through `PocketToolFacade.executeCapability`, and parses the
     * `BrowserRunResult` envelope into [TicketRow]s.
     *
     * The returned [PairOutcome] does not write TRACE itself: the loop in
     * [executeGoverned] owns the single TRACE record per executed pair.
     * There is no direct-HTTP fallback; when no browser executor exists the
     * outcome is `executed=false` and the run fails closed.
     */
    private suspend fun runStationPair(
        pair: StationPair,
        canonicalContract: String,
        capability: JsonObject,
        capabilityName: String,
        args: QueryArgs,
        registry: ExecutionSurfaceRegistry,
        environment: RuntimeEnvironment,
    ): PairOutcome {
        val browser = environment.stationPairBrowser
            ?: environment.appContext?.let { AndroidStationPairBrowser(it, registry) }
            ?: return PairOutcome(
                executed = false,
                code = "E_CAPABILITY_EXECUTOR_UNAVAILABLE",
            )

        // Contract capability params (§5.2 step 7): station names/codes + date.
        val params = buildJsonObject {
            put("from_name", pair.from.name)
            put("from_code", pair.from.code)
            put("to_name", pair.to.name)
            put("to_code", pair.to.code)
            put("date", args.date)
        }
        if (environment.stationPairBrowser == null) {
            AppLogger.info(TAG, "station pair ${pair.from.name}→${pair.to.name}: starting BrowserRun")
        }
        return pairOutcome(
            browser.run(canonicalContract, capabilityName, EXECUTION_SITE, params),
            pair,
            capability,
            params,
        )
    }

    private fun pairOutcome(
        execution: PairExecution,
        pair: StationPair,
        capability: JsonObject,
        params: JsonObject,
    ): PairOutcome =
        when (execution) {
            is PairExecution.Completed -> pairOutcome(execution.resultJson, pair, capability, params)

            is PairExecution.Refused -> {
                AppLogger.warning(
                    TAG,
                    "station pair ${pair.from.name}→${pair.to.name} refused: " +
                        "${execution.error.code} ${execution.error.message}",
                )
                PairOutcome(executed = true, code = execution.error.code, traceResult = "failed")
            }

            PairExecution.TimedOut -> {
                AppLogger.warning(TAG, "station pair ${pair.from.name}→${pair.to.name}: callback timeout")
                PairOutcome(executed = true, code = "E_TIMEOUT", traceResult = "unknown")
            }
        }

    private fun pairOutcome(
        resultJson: String,
        pair: StationPair,
        capability: JsonObject,
        params: JsonObject,
    ): PairOutcome {
        val envelope = runCatching { Json.parseToJsonElement(resultJson).jsonObject }.getOrNull()
            ?: return parseFailure(pair, "envelope is not a JSON object", resultJson)
        val status = RunStatus.entries.firstOrNull { it.wire == envelope.string("status") }
            ?: return parseFailure(pair, "status missing or unknown", resultJson)

        return when (status) {
            RunStatus.OK -> {
                val value = envelope["value"] as? JsonObject
                val items = itemsOf(envelope)
                    ?: return parseFailure(pair, "result.value.itemsAll missing or malformed", resultJson)
                // Assertions run before the parse verdict: a broken train_no
                // selector extracts nulls, which drops every row. Reporting
                // E_RESULT_PARSE first would hide which field broke, so the
                // assertion detail must win whenever one failed.
                val rows = parseTicketRows(items)
                val settled = (value?.get("settled") as? JsonPrimitive)?.booleanOrNull ?: true
                val samples = (value?.get("samples") as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.intOrNull }
                    .orEmpty()
                val rowsSeen = (value?.get("rowsSeen") as? JsonPrimitive)?.intOrNull ?: items.size
                val assertions = capability["assertions"] as? JsonArray
                val assertionFailures = ContractResultAssertions.evaluate(assertions, items, params)
                if (rows == null && assertionFailures.isEmpty()) {
                    return parseFailure(pair, "result.value.itemsAll malformed", resultJson)
                }
                val traceResult = when {
                    assertionFailures.isNotEmpty() -> "assertion_failed"
                    !settled -> "unknown"
                    else -> "ok"
                }
                AppLogger.info(
                    TAG,
                    "station pair ${pair.from.name}→${pair.to.name}: ${rows?.size ?: 0} row(s) " +
                        "(settled=$settled rowsSeen=$rowsSeen samples=${samples.joinToString("→")}, " +
                        "assertions=${assertions?.size ?: 0} failed=${assertionFailures.size})",
                )
                PairOutcome(
                    executed = true,
                    rows = rows,
                    code = if (rows == null) "E_RESULT_PARSE" else null,
                    traceResult = traceResult,
                    settled = settled,
                    samples = samples,
                    rowsSeen = rowsSeen,
                    assertionCount = assertions?.size ?: 0,
                    assertionFailures = assertionFailures,
                )
            }

            RunStatus.UNKNOWN -> {
                val code = browserFailureCode(envelope)
                AppLogger.warning(TAG, "station pair ${pair.from.name}→${pair.to.name}: unknown result ($code)")
                PairOutcome(executed = true, code = code, traceResult = "unknown")
            }

            RunStatus.FAILED -> {
                val code = browserFailureCode(envelope)
                AppLogger.warning(TAG, "station pair ${pair.from.name}→${pair.to.name}: failed ($code)")
                PairOutcome(executed = true, code = code, traceResult = "failed")
            }
        }
    }

    private fun parseFailure(pair: StationPair, reason: String, resultJson: String): PairOutcome {
        AppLogger.warning(
            TAG,
            "station pair ${pair.from.name}→${pair.to.name}: result parse failed " +
                "($reason): ${resultJson.take(300)}",
        )
        return PairOutcome(executed = true, code = "E_RESULT_PARSE", traceResult = "failed")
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
    ): AuthorizationDecision {
        val version = contract.string("version").orEmpty()
        // Built-in minimal grant (design §5.7): read-only, global, L0.
        val grants = GrantSet(
            listOf(
                Grant(
                    contracts = setOf(contractId),
                    actions = setOf(ActionType.READ),
                    maxAmount = 0L,
                    contractVersions = mapOf(contractId to version),
                    scope = "global",
                ),
            ),
        )
        val request = ActionRequest(
            contractId = contractId,
            actionType = ActionType.READ,
            paramsDigest = paramsDigest,
            nowEpochMs = System.currentTimeMillis(),
            capabilityKnown = true,
            capability = capabilityName,
            contractVersion = version,
        )
        return Authorizer.check(request, grants, RedlineList.DEFAULT)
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
    ): AuditDraft = AuditDraft(
        ts = System.currentTimeMillis(),
        sessionId = sessionId?.takeIf { it.isNotBlank() } ?: DEFAULT_SESSION_ID,
        contractId = contractId,
        actionType = ActionType.READ,
        paramsDigest = paramsDigest,
        beforeHash = beforeHash,
        afterHash = afterHash,
        authLevel = authLevel,
        approvalRef = approvalRef,
        result = result,
        reversible = false,
        evidenceRef = evidenceRef,
        auditKind = kind,
        scope = scope,
        taskId = taskId,
    )

    /** Deterministic, canonical digest of one pair's result (design §5.8). */
    private fun rowsDigest(rows: List<TicketRow>, code: String?): String {
        val document = buildJsonObject {
            put("rows", buildJsonArray {
                rows.forEach { row ->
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
            code?.let { put("error", it) }
        }
        return PocketContractCanonicalizer.sha256(PocketContractCanonicalizer.canonicalJson(document))
    }

    /** Deterministic digest of one pair's assertion outcome (T-036). */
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
        args: QueryArgs,
        rows: List<TicketRow>,
        toolTitle: String,
    ): ToolExecutionResult {
        val completed = if (rows.isEmpty()) {
            ""
        } else {
            // This is the audit-failure path; formatting is best-effort and
            // must not replace the audit message with an exception.
            runCatching {
                "\n" + PocketCapabilityResultFormatter.format(
                    rows = rows,
                    from = args.from,
                    to = args.to,
                    date = args.date,
                    maxResults = args.maxResults,
                    timeRange = args.timeRange,
                ).output
            }.getOrDefault("")
        }
        return ToolExecutionResult(
            PocketCapabilityErrors.human("E_AUDIT_WRITE_FAILED") +
                "\n查询已完成但审计写入失败。" + completed,
            success = false,
            toolTitle = toolTitle,
        )
    }

    // ------------------------------------------------------------- surfaces

    /**
     * Parses `contracts/.execution-surface.json` with the public
     * [ExecutionSurfaceEntry] constructor. Returns null when the text is
     * unavailable or any entry is invalid, so callers fail closed.
     */
    private fun loadSurfaceRegistry(text: String?): ExecutionSurfaceRegistry? {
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
            ExecutionSurfaceRegistry(initialEntries = entries)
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

    // ---------------------------------------------------------- parameters

    private data class QueryArgs(
        val from: String,
        val to: String,
        val date: String,
        val maxResults: Int,
        val onlyAvailable: Boolean,
        val timeRange: String?,
        val toolTitle: String,
    )

    private fun parseArgs(argsJson: String, today: LocalDate = LocalDate.now(SHANGHAI)): QueryArgs? {
        val root = runCatching { Json.parseToJsonElement(argsJson).jsonObject }.getOrNull()
            ?: return null
        val from = root.string("from")?.trim().orEmpty()
        val to = root.string("to")?.trim().orEmpty()
        if (from.isEmpty() || to.isEmpty()) return null

        val rawDate = root.string("date")?.trim().orEmpty()
        val date = if (rawDate.isEmpty()) {
            today
        } else {
            runCatching { LocalDate.parse(rawDate) }.getOrNull() ?: return null
        }
        if (date.isBefore(today) || date.isAfter(today.plusDays(MAX_SALE_DAYS))) return null

        val maxResults = (root.int("max_results") ?: DEFAULT_MAX_RESULTS).coerceIn(1, MAX_RESULTS)
        val onlyAvailable = root.boolean("only_available") ?: false
        val timeRange = root.string("time_range")?.trim()?.takeIf { it.isNotEmpty() }
        // Validate here so a malformed window is a parameter error the user can
        // fix, not an E_UNEXPECTED from deep inside the formatter.
        if (timeRange != null && !isValidTimeWindow(timeRange)) return null
        return QueryArgs(
            from = from,
            to = to,
            date = date.toString(),
            maxResults = maxResults,
            onlyAvailable = onlyAvailable,
            timeRange = timeRange,
            toolTitle = root.string("tool_title").orEmpty(),
        )
    }

    /** True when [window] is `HH:mm-HH:mm` with start not after end. */
    private fun isValidTimeWindow(window: String): Boolean {
        val match = TIME_WINDOW.matchEntire(window) ?: return false
        val from = match.groupValues[1].toInt() * 60 + match.groupValues[2].toInt()
        val to = match.groupValues[3].toInt() * 60 + match.groupValues[4].toInt()
        return from <= to
    }

    private fun bestEffortToolTitle(argsJson: String): String = runCatching {
        (Json.parseToJsonElement(argsJson) as? JsonObject)?.string("tool_title").orEmpty()
    }.getOrDefault("")

    /** `only_available`: at least one seat class is still on sale. */
    private fun hasAvailability(row: TicketRow): Boolean = row.seats.values.any { seat ->
        when (val left = seat.left.trim()) {
            "", "无", "候补" -> false
            "有", "充足" -> true
            else -> left.toIntOrNull()?.let { it > 0 } ?: true
        }
    }

    // ------------------------------------------------------------- helpers

    private fun primaryCapability(contract: JsonObject): JsonObject? {
        val capabilities = (contract["capabilities"] as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            .orEmpty()
        return capabilities.firstOrNull { it.string("action_type") in setOf("read", "query") }
            ?: capabilities.firstOrNull()
    }

    private fun declaredAuthLevel(capability: JsonObject?): AuthLevel =
        capability?.string("auth_level")
            ?.let { raw -> AuthLevel.entries.firstOrNull { it.name == raw } }
            ?: AuthLevel.L0

    private fun deny(code: String, reason: String) = SurfaceDecision(false, code, reason)

    private fun failure(
        code: String,
        toolTitle: String,
        extra: String? = null,
    ): ToolExecutionResult {
        val message = PocketCapabilityErrors.human(code)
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
                val driverView = WebView(appContext)
                val targetView = WebView(appContext)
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

private const val BROWSER_TAG = "PocketAgentRuntime"

/** In-process loopback token; the tool facade never leaves this process. */
private const val LOCAL_TOOL_TOKEN = "pocket-capability-in-process"

/** Extra wait after BrowserRun's own overall budget before we give up. */
private const val CALLBACK_GRACE_MS = 5_000L