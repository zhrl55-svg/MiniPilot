package com.openminis.app.agent.guard

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * [T-guard-auto-approve] Which tool calls need a confirmation card.
 *
 * Mirrors Claude Code's permission modes and the PC hub's policy.py
 * (`ask` / `smart` / `auto`), so the phone and the desktop answer the same
 * question the same way:
 *
 * - [Mode.ASK]   every call asks, read-only included.
 * - [Mode.SMART] read-only calls run free; writes, external calls and anything
 *                risky still ask.
 * - [Mode.AUTO]  everything runs free except money, irreversible actions and
 *                sensitive-data access.
 *
 * Money and sensitive data always ask, in every mode and even after the person
 * pressed "always allow". The one exception to the destructive red line is a
 * safe cleanup of a known temp/build scope ([safeCleanupScope]): AUTO may free
 * it, and a person may add a scoped cleanup rule from the card.
 *
 * The "always allow" rule is scoped to a command family ([commandFamily]):
 * `adb shell dumpsys`, `git push`, `ls` — the first word, plus the subcommand
 * for multiplexers. That is the same shape as Claude Code's own remembered
 * rules (`Bash(git status:*)`), narrow enough to be meaningful and broad
 * enough to stop asking on every invocation.
 *
 * Everything here is persisted in the same `agent_settings` SharedPreferences
 * file as the other agent switches.
 */
object ApprovalPolicy {
    const val PREFS = "agent_settings"

    /** `guard_mode` = ask | smart | auto. Absent means AUTO (the user's default). */
    const val MODE_KEY = "guard_mode"

    /** JSON array of [AllowRule] maps. */
    const val RULES_KEY = "guard_allow_rules"

    /** How long "allow this kind for now" lasts, in milliseconds. */
    const val SESSION_GRANT_MS = 10L * 60L * 1000L

    enum class Mode(val wire: String) {
        ASK("ask"),
        SMART("smart"),
        AUTO("auto"),
        ;

        companion object {
            val DEFAULT = AUTO

            /** Unknown / absent reads as the default, never as something stronger. */
            fun parse(raw: String?): Mode = entries.firstOrNull { it.wire == raw } ?: DEFAULT
        }
    }

    /** Why a call ran without a card. */
    enum class Outcome {
        /** The running mode let it through. */
        AUTO_ALLOWED,

        /** A persisted "always allow" rule matched. */
        ALWAYS_RULE,

        /** The person allowed this family for a while. */
        SESSION_GRANT,

        /** A card must be shown. */
        ASK,
    }

    data class AllowRule(
        val key: String,
        val display: String,
        val createdAt: Long,
        val hits: Int,
        val lastUsedAt: Long,
    )

    /**
     * Decide whether [level] needs a card.
     *
     * [readOnly] is the caller's best effort at "this call only observes"
     * (shell commands via [isReadOnlyShell], non-writing tools as true).
     * [safeCleanup] is true only for a command whose sole target is a known
     * temp/build directory (see [safeCleanupScope]). It may be auto-freed in
     * AUTO mode, or covered by a person-approved cleanup rule; money and
     * sensitive data still always ask.
     */
    fun plan(
        mode: Mode,
        level: RiskLevel,
        readOnly: Boolean,
        hasRule: Boolean,
        sessionAllowed: Boolean,
        safeCleanup: Boolean = false,
    ): Outcome {
        // Money and sensitive data stay red lines even for a safe cleanup.
        if (level == RiskLevel.MONEY || level == RiskLevel.SENSITIVE) return Outcome.ASK
        // A safe cleanup is deliberately treated as a narrow, reversible-by-scope
        // exception to the destructive red line. The person can still add a
        // persisted cleanup rule from the card; auto mode frees it by scope.
        if (safeCleanup) {
            if (hasRule) return Outcome.ALWAYS_RULE
            if (sessionAllowed) return Outcome.SESSION_GRANT
            return if (mode == Mode.AUTO) Outcome.AUTO_ALLOWED else Outcome.ASK
        }
        // Other destructive actions remain red lines: no rule covers them.
        if (level == RiskLevel.IRREVERSIBLE) return Outcome.ASK
        if (hasRule) return Outcome.ALWAYS_RULE
        if (sessionAllowed) return Outcome.SESSION_GRANT
        return when (mode) {
            Mode.ASK -> Outcome.ASK
            Mode.SMART -> if (readOnly && level == RiskLevel.NONE) Outcome.AUTO_ALLOWED else Outcome.ASK
            // AUTO frees everything except the red lines above.
            Mode.AUTO -> Outcome.AUTO_ALLOWED
        }
    }

    // ── Rule identity ───────────────────────────────────────────────────────

    /**
     * The "family" a shell command belongs to: the first word, plus the
     * subcommand for commands that mean completely different things
     * (`adb shell …`, `git push`, `pm list`, `settings get`).
     *
     * Returns null for an empty command. The value is lowercase and capped at
     * 80 chars so it is stable and safe to persist.
     */
    fun commandFamily(command: String): String? {
        var tokens = command.trim().split(WHITESPACE).filter { it.isNotEmpty() }
        // Drop leading environment assignments: `FOO=bar rm -rf x` is `rm`.
        while (tokens.isNotEmpty() && ENV_ASSIGN.matches(tokens.first())) tokens = tokens.drop(1)
        if (tokens.isEmpty()) return null

        val head = tokens.first().substringAfterLast('/').substringAfterLast('\\')
        if (head.isEmpty()) return null
        val rest = tokens.drop(1)

        val parts = when {
            head.equals("adb", ignoreCase = true) -> {
                // `adb -s SERIAL shell dumpsys` is the same family as
                // `adb shell dumpsys`: find `shell` first, then skip flags.
                val shellIdx = rest.indexOfFirst { it.equals("shell", ignoreCase = true) }
                if (shellIdx >= 0) {
                    listOf(head, "shell") + rest.drop(shellIdx + 1).take(1)
                } else {
                    var i = 0
                    while (i < rest.size && rest[i].startsWith("-")) {
                        i += if (rest[i].lowercase(Locale.ROOT) in ADB_NO_ARG_FLAGS) 1 else 2
                    }
                    listOf(head) + rest.drop(i).take(1)
                }
            }
            head.lowercase(Locale.ROOT) in MULTIPLEXERS -> listOf(head) + rest.take(1)
            else -> listOf(head)
        }.filter { it.isNotBlank() && !it.startsWith("-") }

        if (parts.isEmpty()) return null
        return parts.joinToString(" ").lowercase(Locale.ROOT).take(80)
    }

    /**
     * The rule a call would add on "always allow", or null when the tool has
     * no meaningful family (or the file path / URL is unreadable).
     *
     * Shell: [commandFamily]. File writes: the parent directory. Browsing: the
     * URL host. These are the three tools [Guard.classify] inspects; anything
     * else returns null and the card offers no "always" option.
     */
    fun ruleKey(toolName: String, argsJson: String): Pair<String, String>? {
        val obj = runCatching { JSONObject(argsJson) }.getOrNull() ?: return null
        return when (toolName) {
            "shell_execute" -> {
                val command = obj.optString("command", "")
                val cleanup = safeCleanupScope(command)
                if (cleanup != null) {
                    "cleanup:$cleanup" to "清理 $cleanup"
                } else {
                    val family = commandFamily(command) ?: return null
                    "shell:$family" to "$family *"
                }
            }
            "file_write", "file_edit" -> {
                val path = obj.optString("path", "").trim()
                if (path.isEmpty()) return null
                val trimmed = path.trimEnd('/', '\\')
                val dir = trimmed.substringBeforeLast('/', "")
                // A relative path has no folder: scope the rule to that file.
                if (dir.isEmpty() || dir == trimmed) "file:$trimmed" to trimmed
                else "file:$dir" to "$dir/*"
            }
            "browser_use" -> {
                val url = obj.optString("url", "").trim()
                val host = runCatching { java.net.URI(url).host }.getOrNull().orEmpty()
                if (host.isEmpty()) return null
                "web:$host" to host
            }
            else -> null
        }
    }

    // ── Read-only commands ──────────────────────────────────────────────────

    /**
     * Commands that only observe. Deliberately narrow — a false `false` is one
     * extra card; a false `true` is an unapproved write. Anything with a
     * redirect, pipe, command substitution or chaining token is not read-only.
     *
     * Android additions on top of policy.py's list: `dumpsys`, `getprop`,
     * `screencap`, `logcat`, and the read subcommands of `pm` / `settings`,
     * plus `adb shell <read-only>` unwrapping.
     */
    fun isReadOnlyShell(command: String): Boolean {
        val text = command.trim()
        if (text.isEmpty()) return false
        if (UNSAFE_TOKENS.any { text.contains(it) }) return false

        for (segment in text.split('|')) {
            val words = segment.trim().split(WHITESPACE).filter { it.isNotEmpty() }
            if (words.isEmpty()) return false
            val head = words.first().substringAfterLast('/').substringAfterLast('\\')
                .lowercase(Locale.ROOT)
            if (head == "adb") {
                val sub = words.getOrNull(1)?.lowercase(Locale.ROOT) ?: return false
                if (sub == "shell") {
                    if (!isReadOnlyShell(words.drop(2).joinToString(" "))) return false
                } else if (sub !in ADB_READ_SUBCOMMANDS) {
                    return false
                }
            } else if (head in SAFE_SUBCOMMANDS) {
                val sub = words.getOrNull(1)?.lowercase(Locale.ROOT) ?: return false
                if (sub !in SAFE_SUBCOMMANDS.getValue(head)) return false
            } else if (head !in SAFE_HEADS) {
                return false
            }
        }
        return true
    }

    /**
     * Scope of a low-risk cleanup, or null when the command is not a single
     * `rm` / `Remove-Item` aimed at a known temp/build directory.
     *
     * This is intentionally narrower than [isReadOnlyShell]. It is the only
     * exception to the destructive red line: `rm -rf ./build` and
     * `rm -rf /tmp/minis-*` qualify; `rm -rf /`, `rm -rf ../src`, `rm -rf *`
     * and any command with `&&`, `;`, a pipe or a redirect do not.
     */
    fun safeCleanupScope(command: String): String? {
        val text = command.trim()
        if (text.isEmpty()) return null
        if (UNSAFE_TOKENS.any { text.contains(it) }) return null

        var tokens = text.split(WHITESPACE).filter { it.isNotEmpty() }
        while (tokens.isNotEmpty() && ENV_ASSIGN.matches(tokens.first())) tokens = tokens.drop(1)
        if (tokens.isEmpty()) return null

        val head = tokens.first().substringAfterLast('/').substringAfterLast('\\')
            .lowercase(Locale.ROOT)
        val rest = tokens.drop(1)
        return when (head) {
            "rm" -> safeRmScope(rest)
            "remove-item", "remove-item.exe" -> safeRemoveItemScope(rest)
            else -> null
        }
    }

    private fun safeRmScope(args: List<String>): String? {
        var i = 0
        while (i < args.size) {
            val arg = args[i]
            if (arg == "--") {
                i++
                break
            }
            if (!arg.startsWith("-")) break
            if (!SAFE_RM_FLAG.matches(arg)) return null
            i++
        }
        if (i >= args.size || args.size - i != 1) return null
        return safeCleanupPath(args[i])
    }

    private fun safeRemoveItemScope(args: List<String>): String? {
        var path: String? = null
        var i = 0
        while (i < args.size) {
            val arg = args[i]
            when {
                arg.equals("-Recurse", ignoreCase = true) ||
                    arg.equals("-Force", ignoreCase = true) -> i++
                arg.equals("-Path", ignoreCase = true) ||
                    arg.equals("-LiteralPath", ignoreCase = true) -> {
                    val value = args.getOrNull(i + 1) ?: return null
                    if (path != null) return null
                    path = value
                    i += 2
                }
                arg.startsWith("-") -> return null
                else -> {
                    if (path != null) return null
                    path = arg
                    i++
                }
            }
        }
        return path?.let(::safeCleanupPath)
    }

    private fun safeCleanupPath(raw: String): String? {
        var path = raw.trim()
        if (path.isEmpty()) return null
        if (path.any { it == '"' || it == '\'' || it == '`' || it == '$' || it == '~' }) return null
        path = path.replace('\\', '/').trimEnd('/')
        while (path.startsWith("./")) path = path.substring(2)
        if (path.isEmpty() || path == ".") return null

        val segments = path.split('/')
        if (segments.any { it == ".." }) return null
        if (segments.drop(1).any { it.isEmpty() }) return null

        val star = path.indexOf('*')
        if (star >= 0 && (star != path.length - 1 || path.count { it == '*' } != 1)) return null

        val relativeRoot = when {
            path == "build" || path.startsWith("build/") -> "build"
            path == "dist" || path.startsWith("dist/") -> "dist"
            path == ".tmp-build" || path.startsWith(".tmp-build/") -> ".tmp-build"
            path == ".tmp" || path.startsWith(".tmp/") -> ".tmp"
            path == "tmp" || path.startsWith("tmp/") -> "tmp"
            path == "node_modules" || path.startsWith("node_modules/") -> "node_modules"
            path == "reports/tmp" || path.startsWith("reports/tmp/") -> "reports/tmp"
            else -> null
        }
        if (relativeRoot != null) return relativeRoot

        val absolutePrefix = when {
            path.startsWith("/tmp/minis-") -> "/tmp/minis-"
            path.startsWith("/data/local/tmp/minis-") -> "/data/local/tmp/minis-"
            else -> return null
        }
        return if (path.length > absolutePrefix.length) path else null
    }

    private val WHITESPACE = Regex("\\s+")
    private val ENV_ASSIGN = Regex("""^[A-Za-z_][A-Za-z0-9_]*=.*""")
    private val SAFE_RM_FLAG = Regex("""^(?:-[rRf]+|--recursive|--force)$""")

    /** First word plus a subcommand means something different per subcommand. */
    private val MULTIPLEXERS = setOf(
        "pm", "am", "cmd", "svc", "settings", "git", "docker", "kubectl",
        "npm", "pnpm", "yarn", "pip", "pip3", "gradle", "gradlew",
        "cargo", "go", "systemctl", "service", "ssh",
    )

    private val SAFE_HEADS = setOf(
        "ls", "ll", "dir", "cat", "head", "tail", "less", "more", "wc", "file",
        "pwd", "whoami", "id", "hostname", "uname", "date", "df", "du", "free",
        "ps", "env", "printenv", "which", "whereis", "type", "echo", "stat",
        "grep", "rg", "sort", "uniq", "cut", "tree", "uptime",
        "dumpsys", "getprop", "screencap", "logcat",
        "md5sum", "sha1sum", "sha256sum",
    )

    /** Read-only subcommands of commands too broad to trust whole. */
    private val SAFE_SUBCOMMANDS = mapOf(
        "pm" to setOf("list", "path", "dump"),
        "settings" to setOf("get", "list"),
    )

    private val ADB_READ_SUBCOMMANDS = setOf(
        "devices", "get-state", "get-serialno", "version", "wait-for-device",
    )

    /** adb flags that take no value (`adb -d shell …`). */
    private val ADB_NO_ARG_FLAGS = setOf("-d", "-e", "-a", "-t")

    private val UNSAFE_TOKENS = listOf(">", "<", "`", "$(", "\${", "&&", "||", ";", "&", "\n")

    // ── Persistence ─────────────────────────────────────────────────────────

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun mode(context: Context): Mode =
        runCatching { Mode.parse(prefs(context).getString(MODE_KEY, null)) }.getOrDefault(Mode.DEFAULT)

    fun setMode(context: Context, mode: Mode) {
        runCatching { prefs(context).edit().putString(MODE_KEY, mode.wire).apply() }
    }

    fun rules(context: Context): List<AllowRule> {
        val raw = runCatching { prefs(context).getString(RULES_KEY, null) }.getOrNull() ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val key = o.optString("key", "")
                if (key.isEmpty()) return@mapNotNull null
                AllowRule(
                    key = key,
                    display = o.optString("display", key),
                    createdAt = o.optLong("createdAt", 0L),
                    hits = o.optInt("hits", 0),
                    lastUsedAt = o.optLong("lastUsedAt", 0L),
                )
            }
        }.getOrDefault(emptyList())
    }

    fun rule(context: Context, key: String): AllowRule? = rules(context).firstOrNull { it.key == key }

    /** Add or replace one rule. Returns the stored rule. */
    fun addRule(context: Context, key: String, display: String, nowMs: Long = System.currentTimeMillis()): AllowRule {
        val existing = rule(context, key)
        val updated = existing?.copy(display = display, lastUsedAt = nowMs)
            ?: AllowRule(key, display, createdAt = nowMs, hits = 0, lastUsedAt = nowMs)
        writeRules(context, rules(context).filterNot { it.key == key } + updated)
        return updated
    }

    fun removeRule(context: Context, key: String) {
        writeRules(context, rules(context).filterNot { it.key == key })
    }

    fun clearRules(context: Context) {
        runCatching { prefs(context).edit().remove(RULES_KEY).apply() }
    }

    /** Count one use of [key]; unknown keys are ignored. */
    fun recordUse(context: Context, key: String, nowMs: Long = System.currentTimeMillis()) {
        val list = rules(context)
        val idx = list.indexOfFirst { it.key == key }
        if (idx < 0) return
        val next = list.toMutableList()
        next[idx] = next[idx].copy(hits = next[idx].hits + 1, lastUsedAt = nowMs)
        writeRules(context, next)
    }

    private fun writeRules(context: Context, rules: List<AllowRule>) {
        runCatching {
            val arr = JSONArray()
            for (r in rules) {
                arr.put(
                    JSONObject().apply {
                        put("key", r.key)
                        put("display", r.display)
                        put("createdAt", r.createdAt)
                        put("hits", r.hits)
                        put("lastUsedAt", r.lastUsedAt)
                    },
                )
            }
            prefs(context).edit().putString(RULES_KEY, arr.toString()).apply()
        }
    }

    // ── Session grants (in-memory, 10 minutes) ──────────────────────────────

    private val sessionGrants = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun grantSession(key: String, nowMs: Long = System.currentTimeMillis()) {
        sessionGrants[key] = nowMs + SESSION_GRANT_MS
    }

    fun sessionAllowed(key: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val expiry = sessionGrants[key] ?: return false
        if (expiry <= nowMs) {
            sessionGrants.remove(key)
            return false
        }
        return true
    }

    internal fun clearSessionGrants() = sessionGrants.clear()
}
