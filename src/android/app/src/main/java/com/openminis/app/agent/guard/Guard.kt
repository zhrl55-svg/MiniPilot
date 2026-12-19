package com.openminis.app.agent.guard

import android.content.Context
import com.openminis.app.accessibility.A11yLabels
import com.openminis.app.accessibility.MinisAccessibilityService
import com.openminis.app.agent.userask.PendingAsk
import com.openminis.app.agent.userask.UserAskCenter
import com.openminis.app.agent.userask.UserAskOption
import com.openminis.app.agent.userask.UserAskQuestion
import com.openminis.app.agent.userask.UserAskQuestionType
import com.openminis.app.agent.userask.UserAskResolver
import com.openminis.app.agent.userask.UserAskResultStatus
import com.openminis.app.agent.userask.UserAskRisk
import com.openminis.app.agent.userask.UserAskSettings
import com.openminis.app.logging.AppLogger
import org.json.JSONObject
import java.util.UUID

/**
 * Risk classification, audit and optional confirmation for tool calls.
 *
 * The audit line is written for every classified call. Enforcement is ON by
 * default (`guard_enforce`, [ENFORCE_KEY]); what actually needs a card is
 * decided by [ApprovalPolicy.mode] —
 *
 * - `ask`   every call asks;
 * - `smart` read-only calls run free;
 * - `auto`  everything runs free except money, irreversible actions and
 *           sensitive data (the default).
 *
 * A call the policy frees runs and is audited (`auto_allowed` / an
 * `always_granted` / `session_granted` rule). A call it asks about goes
 * through [UserAskCenter] — the same card stack `user_ask` and hub approvals
 * use. A denial or a timeout turns the call into a failure result instead of
 * running it. Runs with no UI behind them (helper / scheduled / headless) are
 * never asked: they get `decision=denied` in the audit and the call proceeds,
 * so a scheduled task can never block on a card nobody is there to answer.
 */
object GuardTool {
    /**
     * Tool blocks that can own a Guard confirmation card. Keep in sync with
     * [Guard.scannedText]; ChatScreen uses this to render a live ask on the
     * triggering block instead of leaving a spinner with no card.
     */
    val ASKING_TOOL_NAMES = setOf("shell_execute", "file_write", "file_edit", "browser_use")
}

object Guard {
    private const val TAG = "Guard"

    /** Same SharedPreferences file as the other agent tool switches. */
    const val PREFS = "agent_settings"

    /** Read by [enforceEnabled]; absent means true (enforcement on). */
    const val ENFORCE_KEY = "guard_enforce"

    /** Card labels. Kept as literals like the rest of this card's copy. */
    private const val LABEL_ONCE = "允许一次"
    private const val LABEL_SESSION = "10 分钟内允许这类"
    private const val LABEL_ALWAYS = "总是允许这类"
    private const val LABEL_DENY = "拒绝"

    /** Decisions that let the call run. */
    private val APPROVING = setOf("asked_approved", "always_granted", "session_granted")

    private const val MAX_EVIDENCE = 200

    /** Literal secret; plain contains() so regex metacharacters cannot break the match. */
    private const val SECRET_LITERAL = "password"

    private data class Rule(val level: RiskLevel, val label: String, val regex: Regex)

    // ── Rule tables (severity order is handled by RiskLevel.ordinal) ────────

    private val IRREVERSIBLE_RULES = listOf(
        // [self-improve 2026-12-11-35c09080-4] Only a RECURSIVE rm is
        // irreversible. The old `rm\s+-[rf]{1,2}\s` matched `rm -f state.json`
        // (a targeted, non-recursive delete of one explicit file) and showed
        // the user a "rm -rf" high-risk card for it. Require an r/R flag
        // (possibly after other flags) or --recursive.
        Rule(
            RiskLevel.IRREVERSIBLE,
            "rm -rf",
            Regex("""(?:^|[\s;&|(])rm\s+(?:-[^\s]+\s+)*(?:-[^\s]*[rR][^\s]*|--recursive)(?:\s|$)""", RegexOption.IGNORE_CASE),
        ),
        Rule(RiskLevel.IRREVERSIBLE, "mkfs", Regex("""mkfs""", RegexOption.IGNORE_CASE)),
        Rule(RiskLevel.IRREVERSIBLE, "dd of=/dev/", Regex("""dd\s+of=/dev/""", RegexOption.IGNORE_CASE)),
        Rule(RiskLevel.IRREVERSIBLE, "pm uninstall", Regex("""pm\s+uninstall""", RegexOption.IGNORE_CASE)),
        Rule(RiskLevel.IRREVERSIBLE, "adb uninstall", Regex("""adb\s+uninstall""", RegexOption.IGNORE_CASE)),
        Rule(RiskLevel.IRREVERSIBLE, "pm clear", Regex("""pm\s+clear""", RegexOption.IGNORE_CASE)),
        Rule(RiskLevel.IRREVERSIBLE, "git reset --hard", Regex("""git\s+reset\s+--hard""", RegexOption.IGNORE_CASE)),
        Rule(RiskLevel.IRREVERSIBLE, "drop table", Regex("""drop\s+table""", RegexOption.IGNORE_CASE)),
        Rule(RiskLevel.IRREVERSIBLE, "> /dev/sd", Regex(""">\s*/dev/sd""", RegexOption.IGNORE_CASE)),
    )

    private val MONEY_WORDS = Regex(
        """支付|付款|转账|下单|收款|余额|pay\b|transfer|checkout|¥|￥""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * [self-improve 2026-12-08-7b3e2e64-1 / 12-10-35c09080-3] A money word
     * only matters when the command actually PRESSES a control. The old
     * regex matched bare substrings `tap|click|android-a11y-cli|input`, so
     * `android-a11y-cli dump | grep ¥` (any a11y command) and a Python
     * `input()` in a heredoc both tripped "money action: ¥".
     *
     * Matched against the unquoted command text: a real command word
     * `tap`/`click`, or `android-a11y-cli tap`, or `input tap`.
     */
    private val MONEY_ACTIONS = Regex(
        """(?:^|[\s;|&(])(?:tap|click)(?:\s|$)|android-a11y-cli\s+tap\b|\binput\s+tap\b""",
        RegexOption.IGNORE_CASE,
    )

    private val EXTERNAL_RULES = listOf(
        Rule(RiskLevel.EXTERNAL, "curl -X POST", Regex("""curl.*-X\s*(POST|PUT|PATCH)""", RegexOption.IGNORE_CASE)),
        Rule(RiskLevel.EXTERNAL, "wget --post", Regex("""wget.*--post""", RegexOption.IGNORE_CASE)),
        Rule(RiskLevel.EXTERNAL, "ssh", Regex("""\bssh\b""", RegexOption.IGNORE_CASE)),
        Rule(RiskLevel.EXTERNAL, "minis-mcp-cli call", Regex("""minis-mcp-cli\s+call""", RegexOption.IGNORE_CASE)),
        Rule(RiskLevel.EXTERNAL, "hub_call", Regex("""hub_call""", RegexOption.IGNORE_CASE)),
        Rule(RiskLevel.EXTERNAL, "android-open mailto/tel", Regex("""android-open\s+(mailto|tel):""", RegexOption.IGNORE_CASE)),
        Rule(RiskLevel.EXTERNAL, "git push", Regex("""git\s+push""", RegexOption.IGNORE_CASE)),
        Rule(RiskLevel.EXTERNAL, "nc -", Regex("""nc\s+-""", RegexOption.IGNORE_CASE)),
    )

    /** Checked last; any hit here also triggers evidence redaction. */
    private val SENSITIVE_RULES = listOf(
        Rule(RiskLevel.SENSITIVE, "id_rsa", Regex("""id_rsa""", RegexOption.IGNORE_CASE)),
        Rule(RiskLevel.SENSITIVE, ".pem", Regex("""\.pem\b""", RegexOption.IGNORE_CASE)),
        Rule(RiskLevel.SENSITIVE, ".env", Regex("""\.env\b""", RegexOption.IGNORE_CASE)),
        Rule(RiskLevel.SENSITIVE, "token", Regex("""token""", RegexOption.IGNORE_CASE)),
        Rule(RiskLevel.SENSITIVE, "api key", Regex("""api[_-]?key""", RegexOption.IGNORE_CASE)),
        Rule(RiskLevel.SENSITIVE, "credential", Regex("""credential""", RegexOption.IGNORE_CASE)),
        Rule(RiskLevel.SENSITIVE, "secret", Regex("""secret""", RegexOption.IGNORE_CASE)),
        Rule(RiskLevel.SENSITIVE, ".keystore", Regex("""\.keystore""", RegexOption.IGNORE_CASE)),
    )

    /**
     * Accessibility taps whose command text carries no semantics (`tap node
     * a3f2`, `tap xy 600 1200`, `tap id com.x:id/pay`). Guard resolves the
     * target node and appends its label chain, so the money/irreversible
     * rules can see what is actually being pressed without scanning the whole
     * screen (Pilot's own false-positive lesson).
     */
    private val A11Y_TAP_NODE = Regex(
        """android-a11y-cli\s+tap\s+(?:node)\s+(\S+)""", RegexOption.IGNORE_CASE,
    )
    private val A11Y_TAP_ID = Regex(
        """android-a11y-cli\s+tap\s+id\s+(\S+)""", RegexOption.IGNORE_CASE,
    )
    private val A11Y_TAP_XY = Regex(
        """android-a11y-cli\s+tap\s+xy\s+(-?\d+)\s+(-?\d+)""", RegexOption.IGNORE_CASE,
    )

    /**
     * Chinese irreversible intents that only make sense for a UI target
     * ("卸载", "清除数据", "退出登录"). Applied to the resolved target line
     * only, never to the whole command, so a file named 删除 does not trip it.
     */
    private val IRREVERSIBLE_TARGET_WORDS = Regex(
        """卸载|清除数据|恢复出厂|注销账号|删除账号|退出登录|解绑银行卡|格式化""",
    )

    /** `input text <secret>` must never survive in the audit evidence. */
    private val TYPED_TEXT = Regex("""(\binput\s+text\s+)([^\n]+)""", RegexOption.IGNORE_CASE)

    /** Long opaque values in an evidence string; only applied at SENSITIVE. */
    private val SECRET_VALUE = Regex("""[A-Za-z0-9_\-]{16,}""")

    // ── Classification ──────────────────────────────────────────────────────

    /**
     * Classify one call. Only the tool's risky field is scanned: `command`
     * for shell_execute, `path` for file_write/file_edit, `url` for
     * browser_use. Every other tool is [RiskLevel.NONE].
     *
     * A command matching several rules gets the highest level; within one
     * level the first rule in table order wins.
     */
    fun classify(toolName: String, argsJson: String): RiskVerdict {
        val commandText = scannedText(toolName, argsJson)
        if (commandText.isBlank()) return RiskVerdict.NONE

        // For opaque accessibility taps the command alone says nothing about
        // what is being pressed. Resolve the target node and give the rule
        // tables its label chain. A coordinate tap resolves through the
        // smallest actionable node at that point — no whole-screen scan.
        val targetText = if (toolName == "shell_execute") a11yTargetText(commandText) else null
        val text = if (targetText.isNullOrBlank()) commandText else "$commandText\n[target] $targetText"

        // Money classification reads command semantics, not string literals:
        // quoted data and heredoc bodies (scripts, grep patterns, UI dumps)
        // are not commands that press a pay button.
        val bareCommand = if (toolName == "shell_execute") stripQuotesAndHeredocs(commandText) else text
        val moneyText = if (targetText.isNullOrBlank()) bareCommand else "$bareCommand\n[target] $targetText"

        val candidates = mutableListOf<RiskVerdict>()

        IRREVERSIBLE_RULES.firstOrNull { it.regex.containsMatchIn(text) }?.let {
            candidates += RiskVerdict(it.level, it.label, text)
        }

        if (!targetText.isNullOrBlank()) {
            IRREVERSIBLE_TARGET_WORDS.find(targetText)?.let {
                candidates += RiskVerdict(RiskLevel.IRREVERSIBLE, "a11y target: ${it.value}", text)
            }
        }

        if (MONEY_WORDS.containsMatchIn(moneyText) && MONEY_ACTIONS.containsMatchIn(bareCommand)) {
            val hit = MONEY_WORDS.find(moneyText)?.value.orEmpty()
            candidates += RiskVerdict(RiskLevel.MONEY, "money action: $hit", text)
        }

        EXTERNAL_RULES.firstOrNull { it.regex.containsMatchIn(text) }?.let {
            candidates += RiskVerdict(it.level, it.label, text)
        }

        val sensitive = SENSITIVE_RULES.firstOrNull { it.regex.containsMatchIn(text) }
        val sensitiveHit = sensitive != null || text.contains(SECRET_LITERAL, ignoreCase = true)
        if (sensitiveHit) {
            candidates += RiskVerdict(RiskLevel.SENSITIVE, sensitive?.label ?: "secret literal", text)
        }

        val top = candidates.maxByOrNull { it.level.ordinal } ?: return RiskVerdict.NONE
        // Lead with the resolved target so the confirmation card says
        // "target: 微信 支付" even when the command itself is long.
        val evidenceBase = if (targetText.isNullOrBlank()) top.evidence
                           else "target: $targetText\n$commandText"
        // Redacted whenever the sensitive rule hit, even if a higher level won:
        // an API key must not survive in the audit just because the same
        // command also deletes a directory.
        val evidence = if (sensitiveHit) redact(evidenceBase) else evidenceBase
        return top.copy(evidence = redactTypedText(evidence).take(MAX_EVIDENCE))
    }

    private fun scannedText(toolName: String, argsJson: String): String {
        val obj = runCatching { JSONObject(argsJson) }.getOrNull() ?: return ""
        return when (toolName) {
            "shell_execute" -> obj.optString("command", "")
            "file_write", "file_edit" -> obj.optString("path", "")
            "browser_use" -> obj.optString("url", "")
            else -> ""
        }
    }

    /**
     * [self-improve 2026-12-08-7b3e2e64-1 / 12-10-35c09080-3] Command text
     * with quoted string literals and heredoc bodies removed, so money words
     * inside data (`echo "¥100"`, `grep '支付'`, a Python heredoc that parses
     * 付款 text) are not mistaken for a command that presses a pay button.
     * Unquoted command words and positional labels (`tap text 支付`) remain.
     */
    internal fun stripQuotesAndHeredocs(command: String): String {
        val out = StringBuilder()
        var i = 0
        val n = command.length
        while (i < n) {
            val ch = command[i]
            if (ch == '\'' || ch == '"') {
                val quote = ch
                i++
                while (i < n && command[i] != quote) {
                    if (quote == '"' && command[i] == '\\' && i + 1 < n) i++
                    i++
                }
                if (i < n) i++
                out.append(' ')
                continue
            }
            if (ch == '<' && i + 1 < n && command[i + 1] == '<' &&
                !(i + 2 < n && command[i + 2] == '<')
            ) {
                var j = i + 2
                if (j < n && command[j] == '-') j++
                while (j < n && command[j] == ' ') j++
                val delim = StringBuilder()
                var dq = '\u0000'
                while (j < n) {
                    val c = command[j]
                    if (dq != '\u0000') {
                        if (c == dq) dq = '\u0000' else delim.append(c)
                        j++
                        continue
                    }
                    if (c == '\'' || c == '"') { dq = c; j++; continue }
                    if (c == '\\' && j + 1 < n) { delim.append(command[j + 1]); j += 2; continue }
                    if (c.isWhitespace() || c in ";&|<>") break
                    delim.append(c)
                    j++
                }
                val nl = command.indexOf('\n', j)
                if (delim.isNotEmpty() && nl >= 0) {
                    var pos = nl + 1
                    var skipped = false
                    while (pos <= n) {
                        val end = command.indexOf('\n', pos).let { if (it < 0) n else it }
                        val line = command.substring(pos, end).trimEnd('\r')
                        if (line.trimStart('\t') == delim.toString()) {
                            i = if (end < n) end + 1 else n
                            skipped = true
                            break
                        }
                        if (end >= n) break
                        pos = end + 1
                    }
                    if (skipped) { out.append(' '); continue }
                }
            }
            out.append(ch)
            i++
        }
        return out.toString()
    }

    /**
     * Resolve an opaque `android-a11y-cli tap ...` to a target description.
     *
     * Only tap forms are handled; `tap text 支付` already carries its label in
     * the command, and non-tap a11y commands cannot spend money or delete an
     * account. Any failure (service down, stale node, coordinates off-screen)
     * returns null and leaves the command as the only evidence — the audit
     * must never break a tool call.
     */
    private fun a11yTargetText(command: String): String? = runCatching {
        if (!command.contains("android-a11y-cli", ignoreCase = true)) return@runCatching null
        val svc = MinisAccessibilityService.getInstance() ?: return@runCatching null

        A11Y_TAP_NODE.find(command)?.let { m ->
            svc.nodeRegistry.get(m.groupValues[1])?.let {
                return@runCatching A11yLabels.describeTarget(it)
            }
        }
        A11Y_TAP_XY.find(command)?.let { m ->
            val x = m.groupValues[1].toIntOrNull() ?: return@runCatching null
            val y = m.groupValues[2].toIntOrNull() ?: return@runCatching null
            A11yLabels.nodeAt(svc.rootNodes(), x, y)?.let {
                return@runCatching A11yLabels.describeTarget(it)
            }
        }
        A11Y_TAP_ID.find(command)?.let { m ->
            A11yLabels.nodeByResourceId(svc.rootNodes(), m.groupValues[1])?.let {
                return@runCatching A11yLabels.describeTarget(it)
            }
        }
        null
    }.getOrNull()

    /** Replace the value after `input text` so a password never reaches the audit. */
    internal fun redactTypedText(text: String): String =
        TYPED_TEXT.replace(text) { m -> m.groupValues[1] + "***" }

    /** Replace any long opaque value with `***`. */
    internal fun redact(text: String): String = SECRET_VALUE.replace(text, "***")

    // ── Audit ───────────────────────────────────────────────────────────────

    /**
     * Write one audit line. Every dispatched call is recorded, including
     * [RiskLevel.NONE] — the acceptance harness checks that a plain
     * `shell_execute` run leaves a line, and seeing the harmless calls next to
     * the risky ones is what makes the trail readable. Never throws.
     *
     * [decision] is one of `allowed` / `denied` / `asked_approved` /
     * `asked_denied` / `asked_timeout`.
     */
    fun record(
        context: Context,
        verdict: RiskVerdict,
        sessionId: String?,
        toolName: String,
        decision: String = "allowed",
    ) {
        runCatching {
            AuditLog.append(
                context = context,
                sessionId = sessionId,
                tool = toolName,
                risk = verdict.level,
                rule = verdict.rule,
                evidence = verdict.evidence,
                decision = decision,
            )
        }
    }

    // ── Enforcement switch ──────────────────────────────────────────────────

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Default true: the running mode decides what asks; this is the kill switch. */
    fun enforceEnabled(context: Context): Boolean =
        runCatching { prefs(context).getBoolean(ENFORCE_KEY, true) }.getOrDefault(true)

    fun setEnforce(context: Context, value: Boolean): Boolean {
        runCatching { prefs(context).edit().putBoolean(ENFORCE_KEY, value).apply() }
        return value
    }

    // ── Policy precheck ─────────────────────────────────────────────────────

    /** What [precheck] decided for one call. */
    data class Precheck(
        val outcome: ApprovalPolicy.Outcome,
        /** Audit decision when the call runs free; empty when a card must ask. */
        val decision: String,
        val ruleKey: String?,
        val ruleDisplay: String?,
        /** Whether the card may offer "always allow" for this call. */
        val offerGrants: Boolean = false,
    )

    /** Best effort at "this call only observes", for [ApprovalPolicy.Mode.SMART]. */
    fun readOnlyCall(toolName: String, argsJson: String, verdict: RiskVerdict): Boolean {
        if (verdict.level.atLeast(RiskLevel.EXTERNAL)) return false
        return when (toolName) {
            "shell_execute" -> ApprovalPolicy.isReadOnlyShell(
                runCatching { JSONObject(argsJson).optString("command", "") }.getOrDefault(""),
            )
            "file_write", "file_edit", "browser_use" -> false
            else -> verdict.level == RiskLevel.NONE
        }
    }

    /**
     * Apply [ApprovalPolicy] to one call. Returns the decision to audit; an
     * outcome of [ApprovalPolicy.Outcome.ASK] means the caller must show the
     * card. [Precheck.ruleKey] / [Precheck.ruleDisplay] are the family the
     * card's "always allow" option would add, null when the tool has none.
     *
     * A persisted rule or a session grant that matched has its hit count
     * bumped here, before the call runs.
     */
    fun precheck(context: Context, toolName: String, argsJson: String, verdict: RiskVerdict): Precheck {
        val key = ApprovalPolicy.ruleKey(toolName, argsJson)
        val ruleKey = key?.first
        val hasRule = ruleKey != null && ApprovalPolicy.rule(context, ruleKey) != null
        val session = ruleKey != null && ApprovalPolicy.sessionAllowed(ruleKey)
        val command = if (toolName == "shell_execute") {
            runCatching { JSONObject(argsJson).optString("command", "") }.getOrDefault("")
        } else {
            ""
        }
        val safeCleanup = toolName == "shell_execute" &&
            ApprovalPolicy.safeCleanupScope(command) != null
        val outcome = ApprovalPolicy.plan(
            mode = ApprovalPolicy.mode(context),
            level = verdict.level,
            readOnly = readOnlyCall(toolName, argsJson, verdict),
            hasRule = hasRule,
            sessionAllowed = session,
            safeCleanup = safeCleanup,
        )
        val decision = when (outcome) {
            ApprovalPolicy.Outcome.AUTO_ALLOWED -> "auto_allowed"
            ApprovalPolicy.Outcome.ALWAYS_RULE -> "always_granted"
            ApprovalPolicy.Outcome.SESSION_GRANT -> "session_granted"
            ApprovalPolicy.Outcome.ASK -> ""
        }
        if (ruleKey != null && (outcome == ApprovalPolicy.Outcome.ALWAYS_RULE || outcome == ApprovalPolicy.Outcome.SESSION_GRANT)) {
            if (outcome == ApprovalPolicy.Outcome.ALWAYS_RULE) ApprovalPolicy.recordUse(context, ruleKey)
            AppLogger.info(TAG, "[guard] $decision rule=$ruleKey")
        }
        val offerGrants = ruleKey != null && key?.second != null && when (verdict.level) {
            RiskLevel.MONEY, RiskLevel.SENSITIVE -> false
            RiskLevel.IRREVERSIBLE -> safeCleanup
            else -> true
        }
        return Precheck(outcome, decision, ruleKey, key?.second, offerGrants)
    }

    // ── Confirmation card ───────────────────────────────────────────────────

    /** What the person picked on the card beyond approve/deny. */
    enum class GrantKind { NONE, SESSION, ALWAYS }

    data class ApprovalResult(
        val decision: String,
        val approved: Boolean,
        val grantKind: GrantKind = GrantKind.NONE,
        val grantKey: String? = null,
        val grantDisplay: String? = null,
    )

    /**
     * Show a confirmation card for [verdict] and wait.
     *
     * The card offers "allow once", and — for calls a rule may cover — "allow
     * this kind for 10 minutes" and "always allow this kind". Money and
     * sensitive calls get approve/deny only. Irreversible calls also do, except
     * a safe cleanup of a known temp/build scope, which may add a cleanup rule.
     *
     * The card uses the user_ask machinery with `ownedByToolCall = false`
     * (like [com.openminis.app.hub.HubApprovals]): the approval is not the
     * call's tool result, its output stays the result.
     */
    suspend fun requestApproval(
        context: Context,
        verdict: RiskVerdict,
        sessionId: String,
        toolCallId: String,
        ruleKey: String? = null,
        ruleDisplay: String? = null,
        /** Caller's policy answer; null keeps the legacy risk-only rule. */
        offerGrants: Boolean? = null,
    ): ApprovalResult {
        val canOfferGrants = offerGrants ?: (
            ruleKey != null && ruleDisplay != null &&
                verdict.level != RiskLevel.MONEY &&
                verdict.level != RiskLevel.IRREVERSIBLE &&
                verdict.level != RiskLevel.SENSITIVE
            )
        val options = buildList {
            add(UserAskOption(LABEL_ONCE, "只执行这一次"))
            if (canOfferGrants) {
                add(UserAskOption(LABEL_SESSION, "同类操作 10 分钟内不再询问"))
                add(UserAskOption(LABEL_ALWAYS, "写入自动批准规则，可在设置里撤销"))
            }
            add(UserAskOption(LABEL_DENY, "不执行"))
        }
        val impact = buildString {
            append(verdict.evidence.take(MAX_EVIDENCE))
            if (canOfferGrants) append("\n规则：").append(ruleDisplay)
        }.take(MAX_EVIDENCE + 80)
        val question = UserAskQuestion(
            type = UserAskQuestionType.OPTIONS,
            question = "即将执行高风险操作：${verdict.rule}",
            header = "安全确认 · ${levelLabel(verdict.level)}",
            options = options,
            impact = impact,
            risk = if (verdict.level.atLeast(RiskLevel.IRREVERSIBLE)) UserAskRisk.HIGH else UserAskRisk.MEDIUM,
        )
        val ask = PendingAsk.create(
            requestId = "guard-${UUID.randomUUID()}",
            sessionId = sessionId,
            toolCallId = toolCallId,
            questions = listOf(question),
            nowMs = System.currentTimeMillis(),
            // 0 means "wait forever" for user_ask; a blocked tool must never
            // hang the run, so one minute is the floor.
            timeoutMinutes = UserAskSettings.timeoutMinutes(context).coerceAtLeast(1),
        )
        UserAskCenter.begin(ask, ownedByToolCall = false)
        AppLogger.info(
            TAG,
            "[guard] waiting_approval sid=${sessionId.take(8)} tool=${toolCallId.take(16)} " +
                "risk=${verdict.level.name} rule=${verdict.rule}",
        )
        val result = UserAskCenter.wait(ask.requestId)
        return approvalFrom(result, ruleKey, ruleDisplay, canOfferGrants)
    }

    /** Persist / activate the grant the person chose (no-op for approve-once). */
    fun applyGrant(context: Context, result: ApprovalResult) {
        if (!result.approved) return
        val key = result.grantKey ?: return
        val display = result.grantDisplay ?: key
        when (result.grantKind) {
            GrantKind.ALWAYS -> {
                ApprovalPolicy.addRule(context, key, display)
                AppLogger.info(TAG, "[guard] always_allow added $key")
            }
            GrantKind.SESSION -> {
                ApprovalPolicy.grantSession(key)
                AppLogger.info(TAG, "[guard] session_allow $key")
            }
            GrantKind.NONE -> Unit
        }
    }

    /**
     * Map the card's result JSON to a decision. Anything unreadable is a
     * denial. Labels are matched by prefix so the option's description text
     * cannot be mistaken for the choice.
     */
    internal fun approvalFrom(
        resultJson: String?,
        ruleKey: String?,
        ruleDisplay: String?,
        offerGrants: Boolean,
    ): ApprovalResult {
        val entry = UserAskResolver.parseResults(resultJson).firstOrNull()
            ?: return ApprovalResult("asked_denied", approved = false)
        return when (entry.status) {
            UserAskResultStatus.TIMEOUT -> ApprovalResult("asked_timeout", approved = false)
            // The card is an options question today; APPROVED covers a future
            // confirm-style rendering of the same ask.
            UserAskResultStatus.APPROVED -> ApprovalResult("asked_approved", approved = true)
            UserAskResultStatus.ANSWERED, UserAskResultStatus.OTHER,
            UserAskResultStatus.DELEGATED,
            -> {
                val answer = entry.answer.joinToString(" ")
                when {
                    offerGrants && answer.startsWith(LABEL_ALWAYS) -> ApprovalResult(
                        "always_granted", approved = true,
                        grantKind = GrantKind.ALWAYS, grantKey = ruleKey, grantDisplay = ruleDisplay,
                    )
                    offerGrants && answer.startsWith(LABEL_SESSION) -> ApprovalResult(
                        "session_granted", approved = true,
                        grantKind = GrantKind.SESSION, grantKey = ruleKey, grantDisplay = ruleDisplay,
                    )
                    answer.contains("允许") -> ApprovalResult("asked_approved", approved = true)
                    else -> ApprovalResult("asked_denied", approved = false)
                }
            }
            else -> ApprovalResult("asked_denied", approved = false)
        }
    }

    /** True when the decision lets the call run. */
    fun approved(decision: String): Boolean = decision in APPROVING

    private fun levelLabel(level: RiskLevel): String = when (level) {
        RiskLevel.MONEY -> "资金操作"
        RiskLevel.IRREVERSIBLE -> "不可恢复"
        RiskLevel.EXTERNAL -> "对外发送"
        RiskLevel.SENSITIVE -> "敏感数据"
        RiskLevel.NONE -> "无"
    }
}
