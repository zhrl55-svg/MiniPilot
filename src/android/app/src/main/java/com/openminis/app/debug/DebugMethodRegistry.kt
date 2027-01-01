package com.openminis.app.debug

import android.os.Build
import com.openminis.app.BuildConfig
import org.json.JSONArray
import org.json.JSONObject

/**
 * Static catalogue of every JSON-RPC method exposed by the Android debug server.
 *
 * Returned by `rpc.discover` so clients can introspect the API at runtime
 * instead of relying on external documentation. Keep this in sync with the
 * dispatch `when` in [DebugRPCHandler.dispatch].
 */
object DebugMethodRegistry {

    data class ParamSpec(
        val name: String,
        val type: String,
        val required: Boolean,
        val default: Any? = null,
        val description: String,
    )

    data class MethodSpec(
        val name: String,
        val description: String,
        val params: List<ParamSpec>,
        val returns: String,
        val example: JSONObject,
    )

    private fun ex(vararg pairs: Pair<String, Any?>): JSONObject {
        val o = JSONObject()
        for ((k, v) in pairs) o.put(k, v)
        return o
    }

    val methods: List<MethodSpec> by lazy {
        buildList {
            addAll(BASE_METHODS)
            addAll(NetDebugMethods.specs)
            if (BuildConfig.DEV_TOOLS) {
                addAll(DEBUG_ONLY_METHODS)
                // [T-android-debug-prefs-rpc] SharedPreferences read/write RPCs.
                addAll(PrefsDebugMethods.specs)
                // [proactive-watch] Built-in watchlist checker RPCs.
                addAll(ProactiveWatchDebugMethods.specs)
                // [proactive-patrol] Built-in proactive patrol RPCs.
                addAll(ProactivePatrolDebugMethods.specs)
                // [T-034/N2] Governed pocket audit read-only RPC.
                addAll(PocketAuditDebugMethods.specs)
                // [A-stage] Write switch + task payment preference.
                addAll(PocketPaymentDebugMethods.specs)
            }
        }
    }

    private val DEBUG_ONLY_METHODS: List<MethodSpec> = listOf(
        MethodSpec(
            name = "debug.chatShare.openPicker",
            description = "[T-multi-select-share] Open the Share Chat picker on the session shown in the app, exactly as long-pressing a message and choosing \"Share Chat…\" would (its round preselected). Anchors on the last user message unless messageId is given. The session must be on screen. DEBUG only.",
            params = listOf(
                ParamSpec("sessionId", "string", required = true, description = "The session currently shown in the app."),
                ParamSpec("messageId", "string", required = false, description = "Message whose round is preselected; default the last user message."),
            ),
            returns = "{ok, messageId}",
            example = ex("sessionId" to "…"),
        ),
        MethodSpec(
            name = "debug.chatExport.render",
            description = "[T-multi-select-share] Render the Share Chat export headlessly for the session shown in the app (long image or PDF) and report the file. The session must be on screen. DEBUG only.",
            params = listOf(
                ParamSpec("sessionId", "string", required = true, description = "The session currently shown in the app."),
                ParamSpec("format", "string", required = false, default = "image", description = "image | pdf"),
                ParamSpec("unitIndexes", "[int]", required = false, description = "Units (questions, replies, callback cards) to include by index; default all."),
                ParamSpec("lastUnits", "int", required = false, description = "Include only the last N units."),
                ParamSpec("includeToolCalls", "bool", required = false, default = false, description = "Include tool-call cells."),
                ParamSpec("includeThinking", "bool", required = false, default = false, description = "Include thinking cells."),
                ParamSpec("wideLayout", "bool", required = false, default = false, description = "Tablet (1024dp) width."),
                ParamSpec("adaptiveTables", "bool", required = false, default = false, description = "Tables at their natural width."),
                ParamSpec("dark", "bool", required = false, default = false, description = "Dark appearance."),
                ParamSpec("title", "string", required = false, default = "Debug Export", description = "Header / footer title."),
                ParamSpec("inline", "bool", required = false, default = false, description = "Also return the file as base64 (up to 8 MB)."),
            ),
            returns = "{path, bytes, width, height, scale, pages, units, totalUnits, cells, ms, base64?}",
            example = ex("sessionId" to "…", "format" to "pdf", "lastUnits" to 2),
        ),
        MethodSpec(
            name = "debug.offload.exec",
            description = "DEBUG-only: invoke a registered native offload handler directly by CLI name (minis-debug, android-speak, android-shizuku-cli, ...). Lets harnesses verify a PRoot CLI without an in-shell prompt.",
            params = listOf(
                ParamSpec("name", "string", required = true, description = "Registered CLI name, e.g. minis-debug."),
                ParamSpec("args", "[string]", required = true, description = "argv past argv[0], e.g. [\"call\", \"debug.logs.list\", \"{}\"]."),
                ParamSpec("sessionId", "string", required = false, description = "Optional chat session id for handlers that scope by session."),
            ),
            returns = "{exitCode, output, argv}",
            example = ex(
                "name" to "minis-debug",
                "args" to JSONArray().apply { put("call"); put("debug.logs.list"); put("{}") },
            ),
        ),
        MethodSpec(
            name = "debug.guard.classify",
            description = "DEBUG-only: run Guard.classify + ApprovalPolicy.plan for a tool call (no model round-trip), for real-device verification of the money / rm -rf guardrails.",
            params = listOf(
                ParamSpec("tool", "string", required = true, description = "Tool name, e.g. shell_execute."),
                ParamSpec("args", "object", required = false, description = "Tool arguments object, e.g. {\"command\":\"rm -f state.json\"}."),
                ParamSpec("mode", "string", required = false, description = "Override approval mode: ask | smart | auto. Defaults to the current setting."),
            ),
            returns = "{tool, mode, level, rule, evidence, readOnly, safeCleanup, outcome, needsCard}",
            example = ex(
                "tool" to "shell_execute",
                "args" to JSONObject().put("command", "rm -f state.json"),
            ),
        ),
        MethodSpec(
            name = "debug.volume",
            description = "DEBUG-only: drive the in-app VolumeController (same path as local_capability volume) and return its receipt.",
            params = listOf(
                ParamSpec("action", "string", required = false, description = "set | adjust | status (default status)."),
                ParamSpec("percent", "integer", required = false, description = "Target percent for set, delta percent for adjust."),
                ParamSpec("stream", "string", required = false, description = "music (default) | ring."),
            ),
            returns = "{action, success, message}",
            example = ex("action" to "set", "percent" to 85),
        ),
        MethodSpec(
            name = "debug.shizuku.exec",
            description = "DEBUG-only: invoke ShizukuOffloadHandler directly with the given argv (T344). Bypasses the agent loop for e2e harness verification of android-shizuku-cli.",
            params = listOf(
                ParamSpec("args", "[string]", required = false, description = "argv past `android-shizuku-cli` (e.g. [\"exec\", \"id\"]). Either this or 'command' is required."),
                ParamSpec("command", "string", required = false, description = "Whitespace-separated alternative to args, e.g. \"exec id\"."),
            ),
            returns = "{exitCode, output, argv}",
            example = ex("args" to JSONArray().apply { put("exec"); put("id") }),
        ),
        MethodSpec(
            name = "debug.a11y.exec",
            description = "DEBUG-only: invoke AccessibilityOffloadHandler directly with the given argv. Parallels debug.shizuku.exec — lets harnesses verify android-a11y-cli ui dump --interactive, tap verification and the action journal without an in-shell prompt.",
            params = listOf(
                ParamSpec("args", "[string]", required = false, description = "argv past `android-a11y-cli` (e.g. [\"ui\", \"dump\", \"--interactive\", \"--compact\"]). Either this or 'command' is required."),
                ParamSpec("command", "string", required = false, description = "Whitespace-separated alternative to args."),
            ),
            returns = "{exitCode, output, argv}",
            example = ex(
                "args" to JSONArray().apply {
                    put("ui"); put("dump"); put("--interactive"); put("--compact")
                },
            ),
        ),
        MethodSpec(
            name = "debug.a11yflow.exec",
            description = "DEBUG-only: invoke the fixed-contract A11yFlowOffloadHandler (cn.meituan.waimai.quickapp) in-process with `run --contract <id> --capability <name> --param k=v --json`. Unlike `am instrument`, the app process (and its accessibility binding) survives, so real-device order replays can drive RPK WebView pages whose content tree only mounts after the service binds.",
            params = listOf(
                ParamSpec("args", "[string]", required = true, description = "argv past `android-a11y-flow-cli`, e.g. [\"run\", \"--contract\", \"cn.meituan.waimai.quickapp\", \"--capability\", \"add_to_cart\", \"--param\", \"keyword=cola\", \"--param\", \"product_title=500ml*3瓶\", \"--json\"]"),
            ),
            returns = "{exitCode, output, argv}",
            example = ex(
                "args" to JSONArray().apply {
                    put("run"); put("--contract"); put("cn.meituan.waimai.quickapp")
                    put("--capability"); put("add_to_cart")
                    put("--param"); put("keyword=cola")
                    put("--param"); put("product_title=500ml*3瓶")
                    put("--json")
                },
            ),
        ),
        MethodSpec(
            name = "debug.a11yflow.snapshot",
            description = "DEBUG-only diagnostic: dump the exact A11ySnapshot the a11y flow uses (window list + mapped nodes) to tell whether RPK content is missing at `service.windows` or filtered by the mapper.",
            params = listOf(
                ParamSpec("limit", "int", required = false, description = "Max nodes to return (1..500, default 80)."),
            ),
            returns = "{package, window, count, windows:[...], nodes:[{id,text,description,resourceId,bounds,clickable}]}",
            example = ex("limit" to 120),
        ),
        MethodSpec(
            name = "debug.offload.permission",
            description = "[T-a11y-flow-real-device] DEBUG-only: read or write an offload tool's permission level. Needed because `a11y_flow_cli` defaults to NOT_ALLOWED and the Permissions screen renders only a11y_cli / shizuku_cli — there is no UI path to authorize an a11y flow replay on a real device. Omit `level` to read; the reply is always the post-write value read back from storage.",
            params = listOf(
                ParamSpec("tool", "string", required = true, description = "Offload tool name, e.g. a11y_flow_cli."),
                ParamSpec("level", "string", required = false, description = "BYPASS | ASK_ONCE | NOT_ALLOWED. Omit to read the current level."),
            ),
            returns = "{tool, level}",
            example = ex("tool" to "a11y_flow_cli", "level" to "BYPASS"),
        ),
        MethodSpec(
            name = "debug.systemSettings.write",
            description = "[T-android-settings-direct-write] DEBUG-only: write a system setting (global/secure/system) with readback verification. Tiers: Shizuku -> direct WRITE_SECURE_SETTINGS -> detached shell helper (for non-public Settings.System keys when Shizuku is stopped). Returns {ok, backend, namespace, key, expected, actual}; a blank/mismatched readback is reported as ok=false (never a silent success).",
            params = listOf(
                ParamSpec("namespace", "string", required = true, description = "global | secure | system"),
                ParamSpec("key", "string", required = true, description = "setting key, e.g. low_power"),
                ParamSpec("value", "string", required = true, description = "value to store"),
            ),
            returns = "{ok, backend, namespace, key, expected, actual, error?}",
            example = ex("namespace" to "global", "key" to "low_power", "value" to "1"),
        ),
        MethodSpec(
            name = "debug.systemSettings.get",
            description = "[T-android-settings-direct-write] DEBUG-only: read a system setting via the same bridge (fresh shell read when Shizuku is ready, else a direct read). Returns {value, backend}.",
            params = listOf(
                ParamSpec("namespace", "string", required = true, description = "global | secure | system"),
                ParamSpec("key", "string", required = true, description = "setting key, e.g. low_power"),
            ),
            returns = "{namespace, key, value, backend}",
            example = ex("namespace" to "global", "key" to "low_power"),
        ),
        MethodSpec(
            name = "debug.systemSettings.helper",
            description = "[T-android-settings-shell-helper] DEBUG-only: manage the detached uid=shell settings helper (the tier that writes non-public Settings.System keys while the Shizuku server is stopped). action=status|seed|stop. seed requires Shizuku READY; the helper then survives Shizuku being stopped until the device reboots.",
            params = listOf(
                ParamSpec("action", "string", required = false, description = "status (default) | seed | stop"),
            ),
            returns = "{alive, pid, dir, shizuku, lastError, ok?, stopped?}",
            example = ex("action" to "status"),
        ),
        MethodSpec(
            name = "debug.modelUse.exec",
            description = "DEBUG-only: invoke ModelUseOffloadHandler directly with the given argv. Parallels debug.shizuku.exec — lets harnesses trigger `minis-model-use run/list/search` without an in-shell prompt.",
            params = listOf(
                ParamSpec("args", "[string]", required = false, description = "argv past `minis-model-use` (e.g. [\"run\", \"--model\", \"gpt-5.3-codex\"])."),
                ParamSpec("command", "string", required = false, description = "Whitespace-separated alternative to args."),
                ParamSpec("input", "string", required = false, description = "Raw JSON/text fed to the handler as the --input file contents (written to a temp file under /tmp)."),
            ),
            returns = "{exitCode, output, argv}",
            example = ex(
                "args" to JSONArray().apply { put("run"); put("--model"); put("gpt-5.3-codex") },
                "input" to "{\"messages\":[{\"role\":\"user\",\"content\":\"Reply with the single word OK.\"}]}",
            ),
        ),
        MethodSpec(
            name = "debug.sessions.exec",
            description = "DEBUG-only: invoke SessionsOffloadHandler directly with the given argv. Parallels debug.modelUse.exec — lets harnesses trigger `minis-sessions-cli list/search/messages` (incl. --full) without an in-shell prompt.",
            params = listOf(
                ParamSpec("args", "[string]", required = false, description = "argv past `minis-sessions-cli` (e.g. [\"messages\", \"--id\", \"<session_id>\", \"--full\"])."),
                ParamSpec("command", "string", required = false, description = "Whitespace-separated alternative to args."),
            ),
            returns = "{exitCode, output, argv}",
            example = ex(
                "args" to JSONArray().apply { put("messages"); put("--id"); put("<session_id>"); put("--full") },
            ),
        ),
        MethodSpec(
            name = "debug.calendar.exec",
            description = "DEBUG-only: invoke CalendarOffloadHandler directly with the given argv (android-calendar list/create/update/delete). Writes hit the device's real calendars.",
            params = listOf(
                ParamSpec("args", "[string]", required = false, description = "argv past `android-calendar` (e.g. [\"update\", \"--id\", \"42\", \"--all-day\"])."),
                ParamSpec("command", "string", required = false, description = "Whitespace-separated alternative to args."),
            ),
            returns = "{exitCode, output, argv}",
            example = ex(
                "args" to JSONArray().apply { put("update"); put("--id"); put("42"); put("--all-day") },
            ),
        ),
        MethodSpec(
            name = "approval.inject",
            description = "DEV_TOOLS-only: register a real UserAskCenter options card (header/body/options) so the background approval overlay can be verified without model tool selection.",
            params = listOf(
                ParamSpec("title", "string", required = false, description = "Card header.", default = "后台审批测试"),
                ParamSpec("body", "string", required = false, description = "Question text.", default = "MiniPilot 在后台等待你确认。"),
                ParamSpec("options", "[string]", required = false, description = "Option labels.", default = JSONArray().apply { put("不执行"); put("允许一次") }),
                ParamSpec("sessionId", "string", required = false, description = "Session id the ask belongs to.", default = "debug-approval"),
            ),
            returns = "{requestId, sessionId, options}",
            example = ex("title" to "安全确认", "options" to JSONArray().apply { put("不执行"); put("允许一次") }),
        ),
        MethodSpec(
            name = "approval.clear",
            description = "DEV_TOOLS-only: dismiss an approval.inject card by requestId.",
            params = listOf(ParamSpec("requestId", "string", required = true, description = "Id returned by approval.inject.")),
            returns = "{dismissed}",
            example = ex("requestId" to "debug-…"),
        ),
        MethodSpec(
            name = "debug.minisConfig.exec",
            description = "DEBUG-only: drive minis-config through the REAL ConfigBridge (same code path as the in-shell CLI), so a harness can exercise every collection, the confirmation gate and the audit log without an in-shell prompt. Subcommands: set, get, topics, topic-help, audit-list.",
            params = listOf(
                ParamSpec("subcommand", "string", required = true, description = "One of: set, get, topics, topic-help, audit-list."),
                ParamSpec("path", "string", required = false, description = "Config path, for get and single-path set (e.g. \"thinkingrules.<inst>:<rule>.label\")."),
                ParamSpec("value_json", "string", required = false, description = "JSON-encoded new value, for single-path set."),
                ParamSpec("items", "[{path,value_json}]", required = false, description = "Multi-path set applied as ONE write batch; alternative to path+value_json."),
                ParamSpec("skipConfirmation", "bool", required = false, description = "set only. Default true (unattended). Pass false to drive the real on-device confirmation sheet."),
                ParamSpec("filter", "string", required = false, description = "get only. Space-separated terms; filters JSON array values."),
                ParamSpec("page", "int", required = false, description = "get only. 1-BASED page number (page=1 and page=0 both mean the first page). Omit together with pageSize for no pagination."),
                ParamSpec("pageSize", "int", required = false, description = "get only. 0 = return everything."),
                ParamSpec("topic", "string", required = false, description = "topic-help only. Topic name from subcommand=topics."),
                ParamSpec("limit", "int", required = false, description = "audit-list only. 1..1000, default 100."),
                ParamSpec("scope", "string", required = false, description = "audit-list only. Restrict the audit trail to one scope."),
            ),
            returns = "get/set -> the bridge's {ok,…} envelope; topics -> {ok, topics:[string]}; topic-help -> {ok, topic, empty, fields:[{path,display_name,description,schema,access,risk,revertable}]} (empty=true means a registered collection with no children yet, e.g. thinkingrules before any rule is authored); audit-list -> {ok, count, capacity, total_used, entries}",
            example = ex(
                "subcommand" to "get",
                "path" to "thinkingrules",
            ),
        ),
    )

    private val BASE_METHODS: List<MethodSpec> = listOf(
        MethodSpec(
            name = "rpc.discover",
            description = "Return the full list of supported methods with parameter schemas and examples.",
            params = emptyList(),
            returns = "{platform, version, build, methodCount, methods:[{name, description, params, returns, example}]}",
            example = JSONObject(),
        ),
        MethodSpec(
            name = "debug.appInfo",
            description = "Return app metadata, device info, and disk usage.",
            params = emptyList(),
            returns = "{platform, sdkVersion, device, androidVersion, prootBooted, filesDir, logFiles, totalLogSize, diskUsage:{filesDir, sessions, global}}",
            example = JSONObject(),
        ),
        MethodSpec(
            name = "debug.screenshot",
            description = "Capture a live screenshot of the foreground Activity as PNG.",
            params = listOf(
                ParamSpec("scale", "number", required = false, default = 1.0, description = "Render scale (0 < scale <= 1)."),
            ),
            returns = "{base64, size, encoding: 'png'}",
            example = ex("scale" to 0.5),
        ),
        MethodSpec(
            name = "debug.ls",
            description = "List directory contents inside the proot-mounted Linux filesystem.",
            params = listOf(
                ParamSpec("path", "string", required = false, default = "/", description = "Linux path under the proot rootfs."),
                ParamSpec("recursive", "bool", required = false, default = false, description = "Recurse into subdirectories."),
                ParamSpec("maxDepth", "int", required = false, default = 3, description = "Max recursion depth when recursive=true."),
            ),
            returns = "Array of {name, type, size, modified}; when recursive=true, directories include a 'children' array.",
            example = ex("path" to "/root", "recursive" to true, "maxDepth" to 2),
        ),
        MethodSpec(
            name = "debug.readFile",
            description = "Read a file from the proot rootfs with optional offset/limit slicing.",
            params = listOf(
                ParamSpec("path", "string", required = true, description = "Linux path under the proot rootfs."),
                ParamSpec("offset", "long", required = false, default = 0, description = "Byte offset to start reading from."),
                ParamSpec("limit", "int", required = false, default = 524288, description = "Maximum bytes to read (default 512KB)."),
                ParamSpec("base64", "bool", required = false, default = false, description = "Force base64 encoding (otherwise detected from content)."),
            ),
            returns = "{size, content, encoding, bytesRead, truncated?}",
            example = ex("path" to "/etc/os-release", "limit" to 4096),
        ),
        // [T-android-backup-subagents]
        MethodSpec(
            name = "debug.backup.export",
            description = "Run the real BackupExporter into filesDir/debug-backup (no destination upload). Credentials excluded unless includeCredentials=true.",
            params = listOf(
                ParamSpec("categories", "array", required = false, description = "Category keys, default [\"providers\"]."),
                ParamSpec("includeCredentials", "boolean", required = false, description = "Default false."),
            ),
            returns = "{path, bytes, backupId, members:[...]}",
            example = JSONObject().put("categories", org.json.JSONArray().put("providers")),
        ),
        MethodSpec(
            name = "debug.backup.restore",
            description = "Extract a .minisbak on the device and run the real BackupImporter (merge; nothing deleted).",
            params = listOf(
                ParamSpec("path", "string", required = true, description = "Absolute path of the package on the device."),
                ParamSpec("categories", "array", required = false, description = "Category keys; default = all in the package."),
            ),
            returns = "{backupId, sourcePlatform, integrityChecked, integrityFailed, warnings, categories:[{category, imported, updated, skipped, unreadable, failed}]}",
            example = JSONObject().put("path", "/data/user/0/com.openminis.app/files/debug-backup/x.minisbak"),
        ),
        MethodSpec(
            name = "debug.backup.upload",
            description = "Upload a package to ONE named destination with the real RcloneChunkedUpload. cancelAfterMs simulates Stop.",
            params = listOf(
                ParamSpec("path", "string", required = true, description = "Package on the device."),
                ParamSpec("remote", "string", required = true, description = "Destination name."),
                ParamSpec("cancelAfterMs", "integer", required = false, description = "Flip the cancel flag after this long."),
            ),
            returns = "{ok, elapsedMs, cancelRequested, error}",
            example = JSONObject().put("path", "...").put("remote", "SlowDavTest"),
        ),
        MethodSpec(
            name = "debug.backup.remotes.addWebdav",
            description = "Add a WebDAV destination, DISABLED so real backups never deliver to it.",
            params = listOf(
                ParamSpec("name", "string", required = true, description = "Destination name."),
                ParamSpec("url", "string", required = true, description = "WebDAV URL."),
            ),
            returns = "{added, enabled:false}",
            example = JSONObject().put("name", "SlowDavTest").put("url", "http://127.0.0.1:8099"),
        ),
        MethodSpec(
            name = "debug.backup.remotes.remove",
            description = "Remove a destination and its stored credential.",
            params = listOf(ParamSpec("name", "string", required = true, description = "Destination name.")),
            returns = "{removed}",
            example = JSONObject().put("name", "SlowDavTest"),
        ),
        MethodSpec(
            name = "debug.limits.get",
            description = "[T-loadtest-limits] The concurrency caps admission uses now, with their defaults: agent loop sessions (global), sub agent jobs (per parent conversation, childJobsScope), shell process budget. DEV_TOOLS builds only.",
            params = emptyList(),
            returns = "{sessions, sessionsDefault, childJobs, childJobsDefault, childJobsScope, queuedDelegationsPerParent, shellProcessBudget, shellProcessBudgetDefault}",
            example = JSONObject(),
        ),
        MethodSpec(
            name = "debug.limits.set",
            description = "[T-loadtest-limits] Override a concurrency cap in memory for a load test (absent = unchanged, null or \"default\" = reset). A process restart resets all. DEV_TOOLS builds only.",
            params = listOf(
                ParamSpec("sessions", "integer", required = false, description = "Agent loop sessions, global, 1..32 (default 6). Raising it admits queued turns. Sub agents do not use these slots."),
                ParamSpec("childJobs", "integer", required = false, description = "Sub agent jobs PER PARENT conversation, 1..32 (default 3). Raising it drains the queues."),
                ParamSpec("childJobsPerParent", "integer", required = false, description = "Alias of childJobs (wins when both are given)."),
                ParamSpec("shellProcessBudget", "integer", required = false, description = "Live MiniPilot child processes the shell gate admits up to, 4..64 (default 16)."),
            ),
            returns = "the caps in effect (as debug.limits.get)",
            example = ex("sessions" to 10, "childJobs" to 10, "shellProcessBudget" to 32),
        ),
        MethodSpec(
            name = "debug.loadtest.seedSession",
            description = "[T-loadtest-seed] Create a titled loadtest-* session (no title request to the title sub-model), optionally with synthetic text / shell-tool history. DEV_TOOLS builds only.",
            params = listOf(
                ParamSpec("title", "string", required = true, description = "Must start with 'loadtest-'."),
                ParamSpec("modelId", "string", required = true, description = "Model id the session row is bound to."),
                ParamSpec("turns", "integer", required = false, description = "User + assistant pairs (0..5000, default 0)."),
                ParamSpec("chars", "integer", required = false, description = "Characters per text message (default 400)."),
                ParamSpec("toolEvery", "integer", required = false, description = "Every Nth turn also gets a shell tool call + result (0 = never)."),
                ParamSpec("toolOutputChars", "integer", required = false, description = "Characters per synthetic tool result (default 4000)."),
            ),
            returns = "{sessionId, title, rows}",
            example = ex("title" to "loadtest-medium-1", "modelId" to "loadtest-mock", "turns" to 150, "toolEvery" to 5),
        ),
        MethodSpec(
            name = "debug.loadtest.snapshot",
            description = "[T-loadtest-limits] One sample of the app process for a load test: Java / native heap, PSS, threads, availMem / threshold / lowMemory, onTrimMemory counts, slot and queue counters. DEV_TOOLS builds only.",
            params = emptyList(),
            returns = "{tMs, javaHeapUsedKb, javaHeapMaxKb, nativeHeapAllocKb, totalPssKb, dalvikPssKb, nativePssKb, otherPssKb, threads, availMemKb, thresholdKb, lowMemory, trims, runningSessions, suspendedSessions, childJobsActive, limits}",
            example = JSONObject(),
        ),
        MethodSpec(
            name = "debug.chat.usageHint",
            description = "[T-port-composer-hint-debug] Show the composer's context-usage line with chosen figures in the chat on screen (empty composer only), to test the context / quota carousel (two pages, 5 s x 3 rounds) without filling 70% of a context window. Each call is a new generation. DEV_TOOLS builds only.",
            params = listOf(
                ParamSpec("sessionId", "string", required = false, description = "Chat to show it in; defaults to the chat on screen."),
                ParamSpec("percent", "integer", required = false, default = 75, description = "Context used, 1-100. <70 normal, 70-79 warning (amber), 80+ critical (red)."),
                ParamSpec("windowTokens", "integer", required = false, default = 200000, description = "Context window size."),
                ParamSpec("quota", "string", required = false, default = "sample", description = "\"sample\" (fake quota page), \"live\" (the model's real quota, if any), or \"none\" (context page only)."),
                ParamSpec("quotaText", "string", required = false, description = "Custom quota page text (overrides quota)."),
                ParamSpec("quotaHighlight", "string", required = false, description = "Substring of quotaText to tint."),
                ParamSpec("quotaTier", "string", required = false, default = "normal", description = "normal | warning | critical: the quota figure's tint."),
            ),
            returns = "{ok, sessionId, generation, tier, highlights, quotaText, quotaTier, pages:[CONTEXT, QUOTA?], note}",
            example = ex("percent" to 85, "quota" to "sample", "quotaTier" to "warning"),
        ),
        MethodSpec(
            name = "debug.subAgents.list",
            description = "List the sub agent roster (built-in + custom).",
            params = emptyList(),
            returns = "{subAgents:[{id, name, description, instructions, modelGroupId, thinkingLevelOverride, isBuiltIn, sortOrder, updatedAt}]}",
            example = JSONObject(),
        ),
        MethodSpec(
            name = "debug.subAgents.upsert",
            description = "Create or update a custom sub agent.",
            params = listOf(
                ParamSpec("name", "string", required = true, description = "Wire name."),
                ParamSpec("description", "string", required = false, description = "What the main model reads."),
                ParamSpec("instructions", "string", required = false, description = "Appended to the child brief."),
                ParamSpec("thinkingLevelOverride", "string", required = false, description = "off|low|medium|high|xhigh|max|ultra."),
                ParamSpec("id", "string", required = false, description = "Update this definition instead of creating one."),
            ),
            returns = "{id, subAgents:[...]}",
            example = JSONObject().put("name", "demo-agent").put("description", "demo"),
        ),
        MethodSpec(
            name = "debug.subAgents.delete",
            description = "Delete a custom sub agent (the built-in cannot be deleted).",
            params = listOf(ParamSpec("id", "string", required = true, description = "Definition id.")),
            returns = "{deleted, remaining}",
            example = JSONObject().put("id", "..."),
        ),
        MethodSpec(
            name = "debug.logs.list",
            description = "List AppLogger log files on disk.",
            params = emptyList(),
            returns = "{totalSize, files:[{name, size, modified}]}",
            example = JSONObject(),
        ),
        MethodSpec(
            name = "debug.logs.read",
            description = "Read a log file by filename (no path separators allowed).",
            params = listOf(
                ParamSpec("name", "string", required = true, description = "Log filename (no '/' or '..')."),
                ParamSpec("offset", "int", required = false, default = 0, description = "Character offset to start reading from."),
                ParamSpec("limit", "int", required = false, default = 524288, description = "Maximum characters to read (default 512KB)."),
            ),
            returns = "{name, size, content, bytesRead, truncated?}",
            example = ex("name" to "2026-04-17.log", "limit" to 16384),
        ),
        MethodSpec(
            name = "provider.quickTest",
            description = "Run Quick Test on a model entry (same code path as the UI Quick Test sheet). " +
                "Tests applicable modalities (text, speechOut, transcription, imageGen) and returns " +
                "per-kind status. Audio/image results report byte counts, not payloads. " +
                "Android counterpart of iOS debug.providers.quickTest.",
            params = listOf(
                ParamSpec("entryId", "string", required = true, description = "Model entry id from provider.models.list."),
                ParamSpec("kinds", "string[]", required = false, description = "Subset of text/speechOut/transcription/imageGen; omit to auto-detect."),
            ),
            returns = "{entryId, modelId, displayName, providerLabel, results:[{kind, status, elapsedMs, detail, bytes?}]}",
            example = ex("entryId" to "pi_xyz/mimo-v2.5-tts"),
        ),
        MethodSpec(
            name = "debug.crash.list",
            description = "List on-device crash reports (ACRA Java/Kotlin + native), newest first, " +
                "each with a one-line summary of the exception and first app frame.",
            params = listOf(
                ParamSpec("limit", "int", required = false, default = 20, description = "Max reports to return (1-200)."),
            ),
            returns = "{count, returned, crashes:[{name, size, modified, native, summary}]}",
            example = ex("limit" to 5),
        ),
        MethodSpec(
            name = "debug.crash.read",
            description = "Read a crash report. Omit 'name' to get the NEWEST crash — the usual " +
                "\"why did it just die?\" call. Returns the stack section only by default; " +
                "pass stackOnly=false for the full file including the embedded logcat tail.",
            params = listOf(
                ParamSpec("name", "string", required = false, description = "Report filename from debug.crash.list; omit for newest."),
                ParamSpec("stackOnly", "bool", required = false, default = true, description = "Trim the trailing logcat/Build dump."),
                ParamSpec("limit", "int", required = false, default = 262144, description = "Max characters to return."),
            ),
            returns = "{name, modified, native, fileSize, stackOnly, content, truncated?}",
            example = ex("stackOnly" to true),
        ),
        MethodSpec(
            name = "debug.tap",
            description = "Dispatch a tap gesture at the given Activity-space coordinates.",
            params = listOf(
                ParamSpec("x", "number", required = true, description = "Screen x in pixels."),
                ParamSpec("y", "number", required = true, description = "Screen y in pixels."),
            ),
            returns = "{ok, point:{x,y}}",
            example = ex("x" to 300, "y" to 600),
        ),
        MethodSpec(
            name = "debug.scroll",
            description = "Simulate a scroll gesture from a point by deltaX/deltaY.",
            params = listOf(
                ParamSpec("x", "number", required = true, description = "Start x in pixels."),
                ParamSpec("y", "number", required = true, description = "Start y in pixels."),
                ParamSpec("deltaX", "number", required = false, default = 0, description = "Horizontal delta."),
                ParamSpec("deltaY", "number", required = false, default = 0, description = "Vertical delta. At least one of deltaX/deltaY must be non-zero."),
            ),
            returns = "{ok, start:{x,y}, delta:{x,y}}",
            example = ex("x" to 300, "y" to 600, "deltaY" to -400),
        ),
        MethodSpec(
            name = "debug.inputText",
            description = "Type text into the currently focused field.",
            params = listOf(
                ParamSpec("text", "string", required = true, description = "Text to input."),
            ),
            returns = "{ok, length}",
            example = ex("text" to "hello world"),
        ),
        MethodSpec(
            name = "debug.setClipboard",
            description = "Put text on the system clipboard from inside the app process, " +
                "so `input keyevent PASTE` can trigger a REAL single-shot paste. " +
                "debug.inputText types per character and therefore cannot exercise " +
                "paste-detection logic.",
            params = listOf(
                ParamSpec("text", "string", required = true, description = "Text to place on the clipboard."),
                ParamSpec("label", "string", required = false, default = "minis-debug", description = "ClipData label."),
            ),
            returns = "{ok, length, clipboardLength}",
            example = ex("text" to "a long block of text"),
        ),
        MethodSpec(
            name = "debug.llmRequests",
            description = "Return captured LLM provider requests/responses for debugging.",
            params = listOf(
                ParamSpec("last", "int", required = false, description = "Limit to the N most recent entries."),
                ParamSpec("formatted", "bool", required = false, default = false, description = "If true, return a single 'text' string (same shape as iOS Copy Requests output) instead of structured JSON."),
                ParamSpec("fullLast", "bool", required = false, default = false, description = "If true, return only the newest request body UNTRUNCATED (the ring caps bodies at 64 KB)."),
            ),
            returns = "{count, requests:[...]}; {count, text} when formatted=true; {timestamp, length, requestBody} when fullLast=true",
            example = ex("last" to 5),
        ),
        MethodSpec(
            name = "debug.llmRequests.clear",
            description = "Clear the captured LLM request log.",
            params = emptyList(),
            returns = "{cleared: true}",
            example = JSONObject(),
        ),
        MethodSpec(
            name = "debug.agentTrace",
            description = "Get agent request traces (alias of debug.llmRequests, iOS-compatible shape).",
            params = listOf(
                ParamSpec("last", "bool", required = false, default = false, description = "If true, return only the most recent trace object instead of {traces:[...]}."),
            ),
            returns = "{traces:[...]} or a single trace object when last=true",
            example = ex("last" to true),
        ),
        MethodSpec(
            name = "debug.fetch",
            description = "Diagnostic HTTP probe: runs DNS, HttpURLConnection, OkHttp, and proxy-selector checks against a URL.",
            params = listOf(
                ParamSpec("url", "string", required = true, description = "Absolute URL to probe."),
            ),
            returns = "{dns?, dns_error?, httpurlconn_status?, httpurlconn_error?, okhttp_status?, okhttp_error?, proxies?, proxy_error?}",
            example = ex("url" to "https://example.com"),
        ),
        MethodSpec(
            name = "debug.logs.setEnabled",
            description = "Enable or disable AppLogger file capture at runtime.",
            params = listOf(
                ParamSpec("enabled", "bool", required = true, description = "true to start capturing, false to stop."),
            ),
            returns = "{enabled}",
            example = ex("enabled" to true),
        ),
        MethodSpec(
            name = "debug.viewTree",
            description = "Return the foreground Activity's View hierarchy with embedded Compose semantics nodes (shallow). Addresses are good only until the next viewTree/search call.",
            params = listOf(
                ParamSpec("maxDepth", "int", required = false, default = 50, description = "Maximum tree depth to traverse."),
            ),
            returns = "Array of root nodes; each node has {address, type, bounds, text?, description?, children?, compose?}.",
            example = ex("maxDepth" to 20),
        ),
        MethodSpec(
            name = "debug.search",
            description = "Search the View + Compose semantics tree for nodes matching a keyword (case-insensitive substring).",
            params = listOf(
                ParamSpec("keyword", "string", required = true, description = "Substring matched against text, contentDescription, type, or testTag."),
                ParamSpec("scope", "string", required = false, default = "all", description = "'all', 'text', or 'type'."),
            ),
            returns = "Array of matching nodes (shallow describe shape).",
            example = ex("keyword" to "Login", "scope" to "text"),
        ),
        MethodSpec(
            name = "debug.inspect",
            description = "Return full properties of the node at the given address from a prior viewTree/search call.",
            params = listOf(
                ParamSpec("address", "string", required = true, description = "Address returned by viewTree/search."),
            ),
            returns = "Node object with extra detail (alpha, class, idName, actions…), or {error} if not found.",
            example = ex("address" to "0x12abcd"),
        ),
        MethodSpec(
            name = "debug.highlight",
            description = "Flash a colored overlay on a specific node for visual verification.",
            params = listOf(
                ParamSpec("address", "string", required = true, description = "Address returned by viewTree/search."),
                ParamSpec("color", "string", required = false, default = "red", description = "Named color: red, green, blue, yellow, purple, orange — or any #RRGGBB."),
                ParamSpec("duration", "number", required = false, default = 2.0, description = "Seconds to keep the overlay visible (0.1..10)."),
            ),
            returns = "{ok: bool}",
            example = ex("address" to "0x12abcd", "color" to "green", "duration" to 1.5),
        ),
        MethodSpec(
            name = "debug.cloudSync",
            description = "Return cloud sync status. Android does not implement iCloud sync — this method is a stub returning {enabled: false, status: 'unsupported'} for iOS API compatibility.",
            params = emptyList(),
            returns = "{enabled, status, devices, deviceCount}",
            example = JSONObject(),
        ),
        MethodSpec(
            name = "debug.writeFile",
            description = "Write a file into the app's filesDir-rooted Linux-path namespace (resolved through PRoot bind mounts). Intended for staging test fixtures before debug.shellExecute.",
            params = listOf(
                ParamSpec("path", "string", required = true, description = "Linux path under the proot rootfs (e.g. /tmp/test.sh, /var/minis/skills/example.md)."),
                ParamSpec("content", "string", required = true, description = "File content. Encoded per the 'encoding' field."),
                ParamSpec("encoding", "string", required = false, default = "utf8", description = "'utf8' or 'base64'."),
                ParamSpec("overwrite", "bool", required = false, default = true, description = "Whether to overwrite an existing file."),
                ParamSpec("mode", "string", required = false, default = "0644", description = "Octal file mode, e.g. '0644' or '0755'. Setting mode is best-effort on Android."),
            ),
            returns = "{ok, path, hostPath, size}",
            example = ex("path" to "/tmp/hello.sh", "content" to "IyEvYmluL3NoCmVjaG8gaGVsbG8K", "encoding" to "base64", "mode" to "0755"),
        ),
        MethodSpec(
            name = "debug.screenshot.capture",
            description = "Capture a screenshot into the in-memory ring buffer with an optional label.",
            params = listOf(
                ParamSpec("label", "string", required = false, default = "", description = "Free-form label."),
                ParamSpec("scale", "number", required = false, default = 0.5, description = "Render scale (0 < scale <= 1)."),
            ),
            returns = "{id, label, timestamp, size}",
            example = ex("label" to "before-tap"),
        ),
        MethodSpec(
            name = "debug.screenshot.list",
            description = "List entries in the screenshot ring buffer (newest last).",
            params = emptyList(),
            returns = "{count, entries:[{id, label, timestamp, size}]}",
            example = JSONObject(),
        ),
        MethodSpec(
            name = "debug.screenshot.get",
            description = "Return a single screenshot from the ring buffer as base64 PNG.",
            params = listOf(
                ParamSpec("id", "int", required = false, description = "Entry id; defaults to the latest entry."),
            ),
            returns = "{id, label, timestamp, base64, size, encoding: 'png'}",
            example = ex("id" to 3),
        ),
        MethodSpec(
            name = "debug.screenshot.clear",
            description = "Clear the screenshot ring buffer.",
            params = emptyList(),
            returns = "{cleared: int}",
            example = JSONObject(),
        ),

        // --- Browser ---
        MethodSpec(
            name = "debug.browser.listTabs",
            description = "List all open browser tabs in the application-scoped pool.",
            params = emptyList(),
            returns = "{tabs:[{id, url, title, selected, inUse}]}",
            example = JSONObject(),
        ),
        MethodSpec(
            name = "debug.browser.pageInfo",
            description = "Get URL/title/loading-state/viewport for a tab.",
            params = listOf(
                ParamSpec("tabId", "int", required = false, description = "Target tab id; defaults to selected tab."),
            ),
            returns = "{tabId, url, title, isLoading, canGoBack, canGoForward, viewport, text}",
            example = JSONObject(),
        ),
        MethodSpec(
            name = "debug.browser.cookies",
            description = "DEV_TOOLS only. WebView cookie store, names only (never values): get a site's cookie names, " +
                "set one raw Set-Cookie value, or clear a site exactly as the browser settings delete icon does.",
            params = listOf(
                ParamSpec("action", "string", required = true, description = "get | set | clear"),
                ParamSpec("domain", "string", required = false, description = "Site host, for get / clear (e.g. www.example.com)."),
                ParamSpec("url", "string", required = false, description = "For set: the URL the cookie is set from."),
                ParamSpec("cookie", "string", required = false, description = "For set: a Set-Cookie value, e.g. \"a=1; Path=/; Secure\"."),
            ),
            returns = "get {domain, names, hasCookies} · set {ok} · clear {domain, cleared, found, remaining}",
            example = ex("action" to "get", "domain" to "www.example.com"),
        ),
        MethodSpec(
            name = "debug.browser.executeJS",
            description = "Run arbitrary JavaScript in a tab's WebView and return the evaluated result.",
            params = listOf(
                ParamSpec("script", "string", required = true, description = "JS source. The expression's value is stringified and returned."),
                ParamSpec("tabId", "int", required = false, description = "Target tab id; defaults to selected tab."),
            ),
            returns = "{result}",
            example = ex("script" to "document.title"),
        ),
        MethodSpec(
            name = "debug.browser.getReadable",
            description = "Run the Readability-style content extraction on a tab.",
            params = listOf(
                ParamSpec("tabId", "int", required = false, description = "Target tab id; defaults to selected tab."),
            ),
            returns = "{tabId, text, length}",
            example = JSONObject(),
        ),
        MethodSpec(
            name = "debug.browser.getText",
            description = "Extract text content from the page, optionally scoped to a CSS selector.",
            params = listOf(
                ParamSpec("selector", "string", required = false, description = "CSS selector to scope the extraction."),
                ParamSpec("tabId", "int", required = false, description = "Target tab id; defaults to selected tab."),
            ),
            returns = "{tabId, text, length}",
            example = ex("selector" to "article"),
        ),
        MethodSpec(
            name = "debug.browser.screenshot",
            description = "Capture a JPEG screenshot of a tab's WebView.",
            params = listOf(
                ParamSpec("tabId", "int", required = false, description = "Target tab id; defaults to selected tab."),
            ),
            returns = "{base64, size, encoding: 'jpeg', tabId}",
            example = JSONObject(),
        ),
        MethodSpec(
            name = "debug.browser.runProbe",
            description = "DEV_TOOLS only (T-004). Run pocket-agent AndroidBrowserRun against an existing browser tab (isolated=false) or a dedicated WebView pair (isolated=true).",
            params = listOf(
                ParamSpec("script", "string", required = true, description = "JS body executed in driver context."),
                ParamSpec("tabId", "int", required = false, description = "Target tab id; defaults to selected tab."),
                ParamSpec("isolated", "boolean", required = false, description = "Use a dedicated target WebView instead of replacing host client (default false)."),
                ParamSpec("delegateEnabled", "boolean", required = false, description = "Opt into host WebViewClient delegate hooks, incl. HTTP Auth forwarding (default false)."),
                ParamSpec("timeoutMs", "long", required = false, description = "Overall timeout ms (default 60000)."),
                ParamSpec("navigationTimeoutMs", "long", required = false, description = "Per-navigation timeout ms (default 15000)."),
                ParamSpec("opTimeoutMs", "long", required = false, description = "Per-op timeout ms (default 30000)."),
            ),
            returns = "{tabId, isolated, ok, status, value, err, hostClientBefore, hostClientDuringRun, hostClientAfter, hostClientRestored, hostClientNeverReplaced, hostPageFinishedBefore, hostPageFinishedAfter, ...}",
            example = ex("script" to "return await p.title();"),
        ),
        MethodSpec(
            name = "debug.browser.probeHostNavigate",
            description = "DEV_TOOLS only (T-004). Navigate a tab via host BrowserUseManager and return hostPageFinishedCount before/after.",
            params = listOf(
                ParamSpec("url", "string", required = true, description = "Target URL."),
                ParamSpec("tabId", "int", required = false, description = "Target tab id; defaults to selected tab."),
            ),
            returns = "{tabId, success, url, title, hostPageFinishedBefore, hostPageFinishedAfter, hostClientBefore, hostClientAfter}",
            example = ex("url" to "https://example.com"),
        ),
        MethodSpec(
            name = "debug.browser.probeFindElements",
            description = "DEV_TOOLS only (T-004). Run host BrowserAction.FIND_ELEMENTS on a tab.",
            params = listOf(
                ParamSpec("selector", "string", required = true, description = "CSS selector."),
                ParamSpec("tabId", "int", required = false, description = "Target tab id; defaults to selected tab."),
            ),
            returns = "{tabId, success, text}",
            example = ex("selector" to "a"),
        ),
        MethodSpec(
            name = "debug.browser.netStart",
            description = "DEV_TOOLS only (T-006). Start CDP network recording in a dedicated WebView pair.",
            params = listOf(
                ParamSpec("url", "string", required = false, description = "Optional page URL to navigate before starting the recorder (devtools needs a real target)."),
                ParamSpec("fixtureUrl", "string", required = false, description = "Optional local fixture page URL to load and await before a list script; used for C8 bulk checks."),
                ParamSpec("script", "string", required = false, description = "Optional BrowserRun script overriding the default p.net('start') call."),
                ParamSpec("timeoutMs", "long", required = false, description = "Overall timeout ms (default 60000)."),
                ParamSpec("navigationTimeoutMs", "long", required = false, description = "Per-navigation timeout ms (default 15000)."),
                ParamSpec("opTimeoutMs", "long", required = false, description = "Per-op timeout ms (default 30000)."),
            ),
            returns = "{ok, status, value, err, logs, ms, devtools}",
            example = ex("url" to "https://kyfw.12306.cn/otn/leftTicket/init"),
        ),
        MethodSpec(
            name = "debug.browser.netList",
            description = "DEV_TOOLS only (T-006). List recorded network entries with body redaction.",
            params = listOf(
                ParamSpec("filter", "string", required = false, description = "URL filter regex."),
                ParamSpec("limit", "int", required = false, description = "Maximum entries (default 50)."),
                ParamSpec("bodyBytes", "int", required = false, description = "Body prefix bytes per entry (default 4096, max 65536)."),
                ParamSpec("script", "string", required = false, description = "Optional BrowserRun script overriding the default p.net('list') call."),
            ),
            returns = "{ok, status, value:{total, entries:[...], recording, dropped}, err, ms, devtools}",
            example = ex("filter" to "leftTicket", "limit" to 10),
        ),
        MethodSpec(
            name = "debug.browser.netReplay",
            description = "DEV_TOOLS only (T-006). Replay a recorded GET request by seq.",
            params = listOf(
                ParamSpec("seq", "long", required = true, description = "Sequence number from netList."),
                ParamSpec("script", "string", required = false, description = "Optional BrowserRun script overriding the default p.net('replay') call."),
            ),
            returns = "{ok, status, value:{status, bodyBytes, bodySnip, ms}, err, ms, devtools}",
            example = ex("seq" to 1),
        ),
        MethodSpec(
            name = "debug.browser.netStop",
            description = "DEV_TOOLS only (T-006). Stop network recording and return the frozen list.",
            params = listOf(
                ParamSpec("script", "string", required = false, description = "Optional BrowserRun script overriding the default stop+list call."),
            ),
            returns = "{ok, status, value, err, ms, devtools}",
            example = JSONObject(),
        ),
        MethodSpec(
            name = "debug.browser.snap",
            description = "DEV_TOOLS only (T-011). Take a pocket-agent semantic snapshot of an " +
                "off-screen WebView pair and keep the page alive for clickRef/typeRef. Refs are " +
                "@e1-style and only valid for the document they were issued on.",
            params = listOf(
                ParamSpec("url", "string", required = false, description = "Optional page URL to navigate before snapshotting."),
                ParamSpec("scope", "string", required = false, description = "'full' (default) or 'viewport'."),
                ParamSpec("maxNodes", "int", required = false, description = "Node budget (default 800, capped by the engine)."),
                ParamSpec("maxBytes", "int", required = false, description = "Byte budget (engine default 8 KB)."),
                ParamSpec("script", "string", required = false, description = "Optional BrowserRun script overriding the default goto+snapshot call; return {snapshot, href} to keep the ref session in sync."),
                ParamSpec("timeoutMs", "long", required = false, description = "Overall timeout ms (default 60000)."),
                ParamSpec("navigationTimeoutMs", "long", required = false, description = "Per-navigation timeout ms (default 15000)."),
                ParamSpec("opTimeoutMs", "long", required = false, description = "Per-op timeout ms (default 30000)."),
            ),
            returns = "{ok, status, value:{snapshot:{nodes,truncated,...}, href, title}, err, logs, navigations, ms, session}",
            example = ex("url" to "https://example.com"),
        ),
        MethodSpec(
            name = "debug.browser.clickRef",
            description = "DEV_TOOLS only (T-011). Click a ref handed out by debug.browser.snap. " +
                "Rejects refs after navigation or a newer snapshot with code=ref_stale and does not click; " +
                "the in-run script re-snapshots and verifies role/name before acting.",
            params = listOf(
                ParamSpec("ref", "string", required = true, description = "Ref from the latest debug.browser.snap, e.g. @e3."),
                ParamSpec("script", "string", required = false, description = "Optional BrowserRun script overriding the default verified click."),
                ParamSpec("timeoutMs", "long", required = false, description = "Overall timeout ms (default 60000)."),
                ParamSpec("navigationTimeoutMs", "long", required = false, description = "Per-navigation timeout ms (default 15000)."),
                ParamSpec("opTimeoutMs", "long", required = false, description = "Per-op timeout ms (default 30000)."),
            ),
            returns = "{ok, status, value:{ref,name,clicked,before,after,urlChanged,title,text}, err, ms, session}",
            example = ex("ref" to "@e3"),
        ),
        MethodSpec(
            name = "debug.browser.typeRef",
            description = "DEV_TOOLS only (T-011). Type into a ref handed out by debug.browser.snap and " +
                "read the active element back. Same ref_stale rules as clickRef.",
            params = listOf(
                ParamSpec("ref", "string", required = true, description = "Ref from the latest debug.browser.snap."),
                ParamSpec("text", "string", required = true, description = "Text to type."),
                ParamSpec("script", "string", required = false, description = "Optional BrowserRun script overriding the default verified type."),
                ParamSpec("timeoutMs", "long", required = false, description = "Overall timeout ms (default 60000)."),
                ParamSpec("navigationTimeoutMs", "long", required = false, description = "Per-navigation timeout ms (default 15000)."),
                ParamSpec("opTimeoutMs", "long", required = false, description = "Per-op timeout ms (default 30000)."),
            ),
            returns = "{ok, status, value:{ref,name,typed,before,readback}, err, ms, session}",
            example = ex("ref" to "@e2", "text" to "hello"),
        ),

        // --- Provider (read-only — Phase 1) ---
        MethodSpec(
            name = "provider.types",
            description = "Return the schema of every supported provider type, including built-in model ids and OAuth flows.",
            params = emptyList(),
            returns = "{types:[{id, displayName, supportedCredentials, oauthFlow, defaultBaseURL, customBaseURLSupported, appendV1SuffixConfigurable, builtInModelIds}]}",
            example = JSONObject(),
        ),
        MethodSpec(
            name = "provider.instances.list",
            description = "List all configured provider instances (write-only credential material excluded).",
            params = listOf(
                ParamSpec("includeDisabled", "bool", required = false, default = true, description = "If false, omit instances where isEnabled=false."),
            ),
            returns = "{count, instances:[{id, label, providerType, credentialType, isEnabled, customBaseURL, appendV1Suffix, useResponsesAPI, createdAt, hasCredential, modelEntryCount}]}",
            example = JSONObject(),
        ),
        MethodSpec(
            name = "provider.models.list",
            description = "List model entries for a specific provider instance.",
            params = listOf(
                ParamSpec("instanceId", "string", required = true, description = "Target instance UUID."),
                ParamSpec("includeHidden", "bool", required = false, default = false, description = "Include user-hidden entries."),
            ),
            returns = "{instanceId, instanceLabel, count, entries:[...]}",
            example = ex("instanceId" to "pi_xyz"),
        ),
        MethodSpec(
            name = "provider.export",
            description = "Export a provider instance (config + models + stored API key) as a portable JSON envelope. Mirrors the in-app Share/Export button. The API key is base64-wrapped to survive JSON string escaping; this is NOT a security boundary — callers of the 5321 RPC are trusted.",
            params = listOf(
                ParamSpec("instanceId", "string", required = true, description = "Target instance UUID."),
            ),
            returns = "{version, exportedAt, platform, instanceId, instanceLabel, config:{providerType, label, credentialType, apiKey?, customBaseURL?, models:[...]}}",
            example = ex("instanceId" to "pi_xyz"),
        ),
        MethodSpec(
            name = "provider.import",
            description = "Import a provider instance from a JSON document produced by `provider.export` or the in-app Share button. Accepts either the wrapped envelope or the raw legacy config JSON for cross-platform compatibility. Always assigns a new instance UUID; duplicate labels are auto-suffixed.",
            params = listOf(
                ParamSpec("configJson", "string", required = true, description = "Either the {version,config:{...}} envelope or the raw legacy config JSON."),
            ),
            returns = "{instanceId, instanceLabel, modelEntryCount, success}",
            example = ex("configJson" to "{\"version\":1,\"config\":{...}}"),
        ),
        MethodSpec(
            name = "provider.groups.list",
            description = "List all configured model groups.",
            params = listOf(
                ParamSpec("includeMembers", "bool", required = false, default = true, description = "Include resolved member summaries in each group."),
            ),
            returns = "{defaultGroupId, count, groups:[{id, name, strategy, fallbackStrategy, isDefault, inAgentLoop, memberEntryIds, members?}]}",
            example = JSONObject(),
        ),

        // --- Chat (read-only — Phase 1) ---
        MethodSpec(
            name = "chat.sessions.list",
            description = "List recent chat sessions sorted by updated_at desc.",
            params = listOf(
                ParamSpec("limit", "int", required = false, default = 50, description = "Max sessions to return (1..500)."),
                ParamSpec("includeEmpty", "bool", required = false, default = false, description = "If true, include sessions with no messages."),
            ),
            returns = "{count, sessions:[...]}",
            example = ex("limit" to 20),
        ),
        MethodSpec(
            name = "chat.sessions.get",
            description = "Fetch a single session's metadata.",
            params = listOf(
                ParamSpec("sessionId", "string", required = true, description = "Target session id."),
            ),
            returns = "{id, title, modelId, modelName, source, isRunning (processing: own loop, sub agents or own scheduled task due), isStreaming, memoryEnabled, category, messageCount, createdAt, updatedAt}",
            example = ex("sessionId" to "6D0F…"),
        ),
        MethodSpec(
            name = "chat.sessions.usage",
            description = "Aggregate token usage for a session, optionally broken down per assistant turn.",
            params = listOf(
                ParamSpec("sessionId", "string", required = true, description = "Target session id."),
                ParamSpec("perTurn", "bool", required = false, default = false, description = "If true, include a turns:[] breakdown."),
            ),
            returns = "{sessionId, totals:{...}, turns?}",
            example = ex("sessionId" to "6D0F…", "perTurn" to true),
        ),
        MethodSpec(
            name = "chat.messages.list",
            description = "List messages in a session in chronological order, with optional filtering.",
            params = listOf(
                ParamSpec("sessionId", "string", required = true, description = "Target session id."),
                ParamSpec("limit", "int", required = false, default = 200, description = "Max messages (1..1000)."),
                ParamSpec("offset", "int", required = false, default = 0, description = "Skip the first N matched messages."),
                ParamSpec("roles", "[string]", required = false, description = "Filter by role: user/assistant/system/tool."),
                ParamSpec("includeTools", "bool", required = false, default = true, description = "Include tool-call/tool-result blocks."),
                ParamSpec("includeReasoning", "bool", required = false, default = false, description = "Include captured reasoning_content."),
            ),
            returns = "{sessionId, totalCount, count, messages:[...]}",
            example = ex("sessionId" to "6D0F…", "limit" to 50),
        ),
        MethodSpec(
            name = "chat.models.list",
            description = "Return the candidate models and groups visible to the chat picker.",
            params = listOf(
                ParamSpec("includeHidden", "bool", required = false, default = false, description = "Include user-hidden entries."),
                ParamSpec("includeDisabled", "bool", required = false, default = false, description = "Include entries from disabled provider instances."),
            ),
            returns = "{defaultGroupId, groupCount, entryCount, groups:[...], entries:[...]}",
            example = JSONObject(),
        ),

        // --- Agent skills / guard audit ---
        MethodSpec(
            name = "agent.skills.list",
            description = "[T-skill-store] Successful task trajectories recorded by the skill store, newest first. Summaries only (no step text).",
            params = listOf(
                ParamSpec("limit", "int", required = false, default = 20, description = "Max records (1..200)."),
                ParamSpec("eligibleOnly", "bool", required = false, default = false, description = "Only records retrieval can actually use (readable goal + all three hint elements)."),
            ),
            returns = "[{id, goal, appPackage, successCount, lastUsedAt, stepCount, hasInput, hasOutput, hasConclusion, eligible, ineligibleReason, missingParts:[...], toolChain:[...]}]",
            example = ex("limit" to 20),
        ),
        MethodSpec(
            name = "agent.skills.get",
            description = "[T-skill-store-v3] One full record, including each step's actual command/input, key output excerpt, the run's conclusion, and whether retrieval can use it.",
            params = listOf(
                ParamSpec("id", "string", required = true, description = "Record id from agent.skills.list."),
            ),
            returns = "{id, goal, appPackage, keywords:[...], steps:[{tool,target,viewId,summary,input,output}], toolChain:[...], successCount, createdAt, lastUsedAt, conclusion, eligible, ineligibleReason, missingParts:[...]}",
            example = ex("id" to "0123456789abcdef"),
        ),
        MethodSpec(
            name = "agent.skills.hint",
            description = "[T-skill-store-v3] Run the chat loop's skill retrieval + rendering and return the exact prompt section. hit=true only when the matched record has commands/inputs, key output, and a conclusion; otherwise hit=false with `missing` naming the failed item(s). Dirty-goal records never enter the matching pool.",
            params = listOf(
                ParamSpec("goal", "string", required = true, description = "Task text to match, as the user would phrase it."),
                ParamSpec("appPackage", "string", required = false, description = "Foreground package to use for same-app weighting; defaults to this app."),
            ),
            returns = "{hit, score, threshold, algorithm, recordCount, matchingPoolCount, eligibleCount, matchedGoal, matchedId, missing:[inputs|keyOutput|conclusion], reason, hint}",
            example = ex("goal" to "看看私有目录都被什么占满了"),
        ),
        MethodSpec(
            name = "agent.skills.matchBench",
            description = "[T-skill-store-v3] Built-in benchmark: 10 pairs of differently-worded Chinese tasks. mode=synthetic records the first wording and retrieves it from the second (all pairs compete). mode=store matches against the real skills.json WITH ground truth: hit/sameRecord is true only when the matched record IS the expected one; a missing expected record is `expected-missing`, never a hit. Accuracy is over evaluatedPairs; injectableHitRate additionally requires the expected record to be eligible.",
            params = listOf(
                ParamSpec("mode", "string", required = false, default = "synthetic", description = "synthetic or store."),
                ParamSpec("pairs", "[[string]|object]", required = false, description = "Optional custom pairs: [[storedGoal, query]] or [[storedGoal, query, expectedId]]; object form {storedGoal|goal, query, expectedId} is also accepted. expectedId comes from agent.skills.list."),
                ParamSpec("threshold", "number", required = false, description = "Override the configured threshold for this run."),
                ParamSpec("algorithm", "string", required = false, description = "hybrid (default) or legacy."),
                ParamSpec("appPackage", "string", required = false, description = "Package used for same-app weighting; defaults to this app."),
            ),
            returns = "{mode, algorithm, threshold, appPackage, pairCount, recordCount, matchingPoolCount, eligibleCount, ineligibleCount, expectedMissing, expectedDirty, expectedIncomplete, evaluatedPairs, correctHits, wrongMatches, falseHits, noMatches, hits, hitRate, hitRateAll, injectablePairs, injectableHits, injectableHitRate, pairs:[{storedGoal, query, expectedId, expectedGoal, expectedStatus, expectedReason, matchedId, matchedGoal, matchedMissing, sameRecord, hit, falseHit, outcome, score, topScore, ...}]}",
            example = ex("mode" to "store"),
        ),
        MethodSpec(
            name = "agent.skills.config.get",
            description = "[T-skill-store-v3] Retrieval knobs in force (threshold, algorithm) plus each algorithm's default threshold.",
            params = emptyList(),
            returns = "{threshold, algorithm, legacyThreshold, hybridThreshold}",
            example = JSONObject(),
        ),
        MethodSpec(
            name = "agent.skills.config.set",
            description = "[T-skill-store-v3] Adjust the matching threshold and/or switch to the legacy algorithm. Omitted fields are untouched.",
            params = listOf(
                ParamSpec("threshold", "number", required = false, description = "0.05..0.95; stored explicitly and used by both algorithms."),
                ParamSpec("algorithm", "string", required = false, description = "hybrid (default) or legacy fallback."),
                ParamSpec("reset", "bool", required = false, default = false, description = "Clear both settings first."),
            ),
            returns = "{threshold, algorithm}",
            example = ex("algorithm" to "legacy", "threshold" to 0.55),
        ),
        MethodSpec(
            name = "agent.skills.clear",
            description = "[T-skill-store] Delete every recorded trajectory.",
            params = emptyList(),
            returns = "{cleared:int}",
            example = JSONObject(),
        ),
        MethodSpec(
            name = "agent.audit.tail",
            description = "[T-guard] The most recent guard audit lines, oldest first, exactly as written to audit.jsonl.",
            params = listOf(
                ParamSpec("limit", "int", required = false, default = 20, description = "Max lines (1..1000)."),
            ),
            returns = "[{ts, iso, sessionId, tool, risk, rule, evidence, decision}]",
            example = ex("limit" to 20),
        ),
        MethodSpec(
            name = "agent.guard.setEnforce",
            description = "[T-guard] Kill switch for high-risk confirmation. Default true: the approval mode decides what asks.",
            params = listOf(
                ParamSpec("value", "bool", required = true, description = "false = audit only, nothing is ever blocked."),
            ),
            returns = "{enforce:bool}",
            example = ex("value" to true),
        ),
        MethodSpec(
            name = "agent.guard.setMode",
            description = "[T-guard-auto-approve] Approval mode: ask = every call asks; smart = read-only runs free; auto = only money, irreversible and sensitive calls ask.",
            params = listOf(
                ParamSpec("mode", "string", required = true, description = "ask | smart | auto"),
            ),
            returns = "{mode}",
            example = ex("mode" to "auto"),
        ),
        MethodSpec(
            name = "agent.guard.status",
            description = "[T-guard] Kill switch, approval mode, always-allow rule count, on-disk paths for the audit log and skill store, and current sizes.",
            params = emptyList(),
            returns = "{enforce, mode, allowRules, auditPath, skillsPath, auditLines, skillCount}",
            example = JSONObject(),
        ),

        // --- Private storage composition / controlled cleanup ---
        MethodSpec(
            name = "storage.breakdown",
            description = "[T-storage] One call returns the composition of the app's private directories: per-root trees sorted by size, category buckets (business/model/cache/temp/environment), the largest entries, and identified temp candidates. Symlinks are never followed, so sizes match Android's own app-storage figure.",
            params = listOf(
                ParamSpec("maxDepth", "int", required = false, default = 3, description = "Directory depth kept in each root tree (1..8)."),
                ParamSpec("maxEntries", "int", required = false, default = 120, description = "Max largest-entry records (1..1000)."),
                ParamSpec("minBytes", "int", required = false, default = 1048576, description = "Largest-entry cutoff; smaller nodes are omitted from top[]."),
                ParamSpec("includeFiles", "bool", required = false, default = true, description = "Include individual files in top[] (use to locate 1 GB blobs)."),
                ParamSpec("maxFiles", "int", required = false, default = 400000, description = "Walk guard; a larger tree is reported with truncated=true."),
            ),
            returns = "{generatedAt, roots:[{name,path,bytes,files,category,children:[...]}], buckets:[{category,bytes,human,files}], top:[{path,bytes,human,files,category,isDir}], tempCandidates:[{path,bytes,human,files,reason,category}], totals:{bytes,human,files}, scan:{ms,walkedFiles,truncated}}",
            example = ex("maxDepth" to 3, "includeFiles" to true),
        ),
        MethodSpec(
            name = "storage.cleanupPreview",
            description = "[T-storage] Show exactly what a cleanup would delete and how much, without deleting. Every path is judged against the regenerable whitelist; non-whitelisted paths are returned under refused[] with a reason.",
            params = listOf(
                ParamSpec("paths", "[string]", required = false, description = "Absolute paths to evaluate. Omit with all=true to use the scan's temp candidates."),
                ParamSpec("all", "bool", required = false, default = false, description = "Use every identified temp/cache candidate."),
                ParamSpec("minAgeMinutes", "int", required = false, default = 60, description = "Temp files younger than this are kept (avoid active downloads)."),
            ),
            returns = "{dryRun, allowed:[{path,bytes,files,category,reason}], refused:[{path,reason,category}], totalBytes, totalFiles}",
            example = ex("all" to true),
        ),
        MethodSpec(
            name = "storage.cleanup",
            description = "[T-storage] Controlled deletion. Only paths accepted by the regenerable whitelist are removed; every other path is refused with a reason. Requires confirm=true; without it this behaves as a preview. Appends an audit line to the cleanup log for every call.",
            params = listOf(
                ParamSpec("paths", "[string]", required = false, description = "Absolute paths to delete."),
                ParamSpec("all", "bool", required = false, default = false, description = "Delete every allowed temp/cache candidate."),
                ParamSpec("confirm", "bool", required = false, default = false, description = "Must be true to actually delete."),
                ParamSpec("minAgeMinutes", "int", required = false, default = 60, description = "Temp files younger than this are kept."),
            ),
            returns = "{dryRun, auditId, allowed, refused, deleted:[{path,bytes,files,category,reason,freedBytes,failed}], totalBytes, freedBytes, auditPath}",
            example = ex("paths" to arrayListOf("/data/user/0/com.openminis.app.dev/cache"), "confirm" to true),
        ),
        MethodSpec(
            name = "storage.cleanupAudit",
            description = "[T-storage] Recent cleanup audit lines (preview and delete), newest last, as written to storage-cleanup-audit.jsonl.",
            params = listOf(
                ParamSpec("limit", "int", required = false, default = 20, description = "Max lines (1..500)."),
            ),
            returns = "[{id, ts, iso, action, dryRun, requested, deleted, refused, totalBytes, freedBytes}]",
            example = ex("limit" to 20),
        ),

        // --- Memory index (Phase A acceptance surface) ---
        MethodSpec(
            name = "memory.index.status",
            description = "[T-memory-index] Counts, size, build/query timing, and fingerprint of the in-memory memory index.",
            params = emptyList(),
            returns = "{entryCount, globalCount, userCount, dailyCount, chars, buildMs, lastQueryMs, fingerprint}",
            example = JSONObject(),
        ),
        MethodSpec(
            name = "memory.index.rebuild",
            description = "[T-memory-index] Force a rebuild from the Markdown memory files and return the new status.",
            params = emptyList(),
            returns = "{entryCount, globalCount, userCount, dailyCount, chars, buildMs, fingerprint}",
            example = JSONObject(),
        ),
        MethodSpec(
            name = "memory.search",
            description = "[T-memory-index] Ranked search over GLOBAL.md, USER.md, and daily logs. Returns the same top-k the memory_get tool sees.",
            params = listOf(
                ParamSpec("query", "string", required = true, description = "Keywords or a short natural-language query."),
                ParamSpec("scope", "string", required = false, default = "all", description = "daily or all."),
                ParamSpec("limit", "int", required = false, default = 5, description = "Max entries (1..10)."),
            ),
            returns = "[{file, title, kind, date, score, bm25, jaccard, entity, tags:[...]}]",
            example = ex("query" to "freeform 小窗", "scope" to "all", "limit" to 5),
        ),

        // --- Provider mutate ---
        MethodSpec(
            name = "provider.instances.create",
            description = "Create a new provider instance. apiKey/oauthToken are write-only.",
            params = listOf(
                ParamSpec("providerType", "string", required = true, description = "anthropic / gemini / openAI / openRouter"),
                ParamSpec("label", "string", required = true, description = "User-visible name."),
                ParamSpec("credentialType", "string", required = false, default = "apiKey", description = "apiKey or oauth"),
                ParamSpec("apiKey", "string", required = false, description = "Stored encrypted; never returned by any read."),
                ParamSpec("oauthToken", "string", required = false, description = "Manual OAuth token seed."),
                ParamSpec("customBaseURL", "string", required = false, description = "openAI only."),
                ParamSpec("appendV1Suffix", "bool", required = false, default = true, description = "Whether to append /v1 to customBaseURL."),
                ParamSpec("useResponsesAPI", "bool", required = false, default = false, description = "openAI only — route via /v1/responses."),
                ParamSpec("customUserAgent", "string", required = false, description = "Override outbound User-Agent. apiKey providers only."),
                ParamSpec("isEnabled", "bool", required = false, default = true, description = "Create in enabled state."),
                ParamSpec("seedBuiltInModels", "bool", required = false, default = true, description = "If false, create instance with no model entries."),
            ),
            returns = "{instance:{...}}",
            example = ex("providerType" to "openAI", "label" to "DeepSeek", "apiKey" to "sk-…", "customBaseURL" to "https://api.deepseek.com", "seedBuiltInModels" to false),
        ),
        MethodSpec(
            name = "provider.instances.update",
            description = "Patch fields on an existing instance. Omitted fields are untouched. Pass apiKey=\"\" to clear.",
            params = listOf(
                ParamSpec("instanceId", "string", required = true, description = "Target instance UUID."),
                ParamSpec("label", "string", required = false, description = "New display name."),
                ParamSpec("apiKey", "string", required = false, description = "Replace stored API key. \"\" clears."),
                ParamSpec("oauthToken", "string", required = false, description = "Replace stored OAuth token."),
                ParamSpec("customBaseURL", "string", required = false, description = "null reverts to default."),
                ParamSpec("appendV1Suffix", "bool", required = false, description = "Update suffix behavior."),
                ParamSpec("useResponsesAPI", "bool", required = false, description = "openAI only."),
                ParamSpec("customUserAgent", "string", required = false, description = "Override outbound User-Agent (null/\"\" reverts to default). apiKey providers only."),
                ParamSpec("isEnabled", "bool", required = false, description = "Enable / disable."),
                ParamSpec("imageEndpointMode", "string", required = false, description = "auto | images_generations | chat_completions. Forcing non-auto clears the cached probe result (GH#68)."),
            ),
            returns = "{instance:{...}}",
            example = ex("instanceId" to "pi_xyz", "isEnabled" to false),
        ),
        MethodSpec(
            name = "provider.instances.delete",
            description = "Remove a provider instance, all its model entries, and its stored credential.",
            params = listOf(
                ParamSpec("instanceId", "string", required = true, description = "Target instance UUID."),
                ParamSpec("confirm", "bool", required = true, default = false, description = "Must be true."),
            ),
            returns = "{instanceId, deletedModelEntries, deleted}",
            example = ex("instanceId" to "pi_xyz", "confirm" to true),
        ),
        MethodSpec(
            name = "provider.instances.test",
            description = "Probe an instance with the stored credential to verify reachability.",
            params = listOf(
                ParamSpec("instanceId", "string", required = true, description = "Target instance UUID."),
                ParamSpec("timeoutMs", "int", required = false, default = 10000, description = "Clamped to [1000, 30000]."),
            ),
            returns = "{ok, httpStatus, latencyMs, reachableModelCount?, error?}",
            example = ex("instanceId" to "pi_xyz"),
        ),
        MethodSpec(
            name = "provider.models.add",
            description = "Add a custom model entry to an instance.",
            params = listOf(
                ParamSpec("instanceId", "string", required = true, description = "Target instance UUID."),
                ParamSpec("modelId", "string", required = true, description = "API model id."),
                ParamSpec("displayName", "string", required = false, description = "Defaults to a prettified modelId."),
                ParamSpec("contextWindow", "int", required = false, description = "Tokens."),
                ParamSpec("maxOutputTokens", "int", required = false, description = "Tokens."),
                ParamSpec("supportsReasoning", "bool", required = false, description = "Tri-state — pass null to leave unknown."),
                ParamSpec("supportsImageInput", "bool", required = false, description = "Modality flag."),
                ParamSpec("supportsAudioInput", "bool", required = false, description = "Modality flag."),
                ParamSpec("supportsVideoInput", "bool", required = false, description = "Modality flag."),
                ParamSpec("supportsPDFInput", "bool", required = false, description = "Modality flag."),
                ParamSpec("supportsImageOutput", "bool", required = false, description = "Modality flag."),
            ),
            returns = "Entry shape (same as provider.models.list[].entries[i]).",
            example = ex("instanceId" to "pi_xyz", "modelId" to "deepseek-v4-pro"),
        ),
        MethodSpec(
            name = "provider.models.update",
            description = "Patch a model entry. Omitted fields are untouched; pass null to clear an override; modelId only mutable on custom entries.",
            params = listOf(
                ParamSpec("entryId", "string", required = true, description = "Target entry UUID."),
                ParamSpec("displayName", "string", required = false, description = "null clears the override."),
                ParamSpec("maxOutputTokens", "int", required = false, description = "null clears the override."),
                ParamSpec("contextWindow", "int", required = false, description = "null clears the override."),
                ParamSpec("isHidden", "bool", required = false, description = "Toggle picker visibility."),
                ParamSpec("modelId", "string", required = false, description = "Custom entries only."),
            ),
            returns = "Updated entry.",
            example = ex("entryId" to "entry_123", "isHidden" to true),
        ),
        MethodSpec(
            name = "provider.models.delete",
            description = "Remove a custom model entry. Built-in entries can't be deleted — hide them via update isHidden=true.",
            params = listOf(
                ParamSpec("entryId", "string", required = true, description = "Target entry UUID."),
                ParamSpec("confirm", "bool", required = true, default = false, description = "Must be true."),
            ),
            returns = "{entryId, deleted}",
            example = ex("entryId" to "entry_123", "confirm" to true),
        ),
        MethodSpec(
            name = "provider.models.refresh",
            description = "Re-query the provider's model list for an instance and update the entry list.",
            params = listOf(
                ParamSpec("instanceId", "string", required = true, description = "Target instance UUID."),
                ParamSpec(
                    "forceRefresh", "bool", required = false, default = false,
                    description = "Bypass the discovery cache, as the in-app Refresh button does. " +
                        "Currently affects the Codex OAuth path only.",
                ),
            ),
            returns = "{instanceId, added, disappeared, total, durationMs}",
            example = ex("instanceId" to "pi_xyz"),
        ),
        MethodSpec(
            name = "provider.models.setAgentLoop",
            description = "Toggle whether a model entry is exposed to the in-shell minis-model-use agent.",
            params = listOf(
                ParamSpec("entryId", "string", required = true, description = "Target entry UUID."),
                ParamSpec("inLoop", "bool", required = true, description = "true to add, false to remove."),
            ),
            returns = "{entryId, inLoop}",
            example = ex("entryId" to "entry_123", "inLoop" to true),
        ),
        MethodSpec(
            name = "provider.groups.create",
            description = "Create a new model group.",
            params = listOf(
                ParamSpec("name", "string", required = true, description = "Display name."),
                ParamSpec("memberEntryIds", "[string]", required = false, description = "Initial member entries (order significant for fallback)."),
                ParamSpec("strategy", "string", required = false, default = "fallback", description = "fallback / loadBalance"),
                ParamSpec("fallbackStrategy", "string", required = false, default = "default", description = "default / always"),
                ParamSpec("contextLimitTokens", "int", required = false, description = "Context cap for sessions bound to the group; omit / null / 0 for no cap."),
            ),
            returns = "{group:{...}}",
            example = ex("name" to "Coding", "memberEntryIds" to JSONArray().apply { put("entry_a") }),
        ),
        MethodSpec(
            name = "provider.groups.update",
            description = "Patch fields on an existing group.",
            params = listOf(
                ParamSpec("groupId", "string", required = true, description = "Target group UUID."),
                ParamSpec("name", "string", required = false, description = "Must be non-empty if supplied."),
                ParamSpec("memberEntryIds", "[string]", required = false, description = "Replace members entirely; order preserved."),
                ParamSpec("strategy", "string", required = false, description = "fallback / loadBalance"),
                ParamSpec("fallbackStrategy", "string", required = false, description = "default / always"),
                ParamSpec("contextLimitTokens", "int", required = false, description = "Set the group's context cap; null / 0 removes it. Omitted = unchanged."),
            ),
            returns = "{group:{...}}",
            example = ex("groupId" to "grp_xyz"),
        ),
        MethodSpec(
            name = "provider.groups.delete",
            description = "Remove a group. Sessions bound to it fall back to the default group.",
            params = listOf(
                ParamSpec("groupId", "string", required = true, description = "Target group UUID."),
                ParamSpec("confirm", "bool", required = true, default = false, description = "Must be true."),
            ),
            returns = "{groupId, deleted, wasDefault}",
            example = ex("groupId" to "grp_xyz", "confirm" to true),
        ),
        MethodSpec(
            name = "provider.groups.setDefault",
            description = "Set or clear the global default model group.",
            params = listOf(
                ParamSpec("groupId", "string", required = true, description = "Target group UUID, or null to clear."),
            ),
            returns = "{defaultGroupId}",
            example = ex("groupId" to "grp_xyz"),
        ),
        MethodSpec(
            name = "provider.groups.setAgentLoop",
            description = "Toggle whether a model group is exposed to the in-shell minis-model-use agent.",
            params = listOf(
                ParamSpec("groupId", "string", required = true, description = "Target group UUID."),
                ParamSpec("inLoop", "bool", required = true, description = "true to add, false to remove."),
            ),
            returns = "{groupId, inLoop}",
            example = ex("groupId" to "grp_xyz", "inLoop" to true),
        ),

        // --- Chat mutate ---
        MethodSpec(
            name = "chat.prompt",
            description = "Send a prompt to a new or existing chat session. wait=true blocks until completion.",
            params = listOf(
                ParamSpec("prompt", "string", required = true, description = "User message text."),
                ParamSpec("sessionId", "string", required = false, description = "Existing session id; omit to create a new one (source=debug)."),
                ParamSpec("attachments", "[object]", required = false, description = "Array of {name, data, mime?}; data is base64."),
                ParamSpec("modelEntryId", "string", required = false, description = "Pin to a specific model entry (mutually exclusive with modelGroupId)."),
                ParamSpec("modelGroupId", "string", required = false, description = "Pin to a model group."),
                ParamSpec("thinkingLevel", "string", required = false, description = "off / low / medium / high / xhigh / max / ultra — applies before send; leaves the VM setting alone when omitted."),
                ParamSpec("wait", "bool", required = false, default = false, description = "Block until completion."),
                ParamSpec("waitTimeout", "int", required = false, default = 600, description = "Seconds; clamped to [1, 1800]."),
                ParamSpec("systemPromptAppend", "string", required = false, description = "Probe-only: candidate harness text appended to this session VM's system prompt (A/B without rebuilding). Persists for the VM's lifetime."),
                ParamSpec("turnHint", "string", required = false, description = "One-turn context hint appended to the system prompt for THIS prompt only (e.g. 'this turn came from voice wake'). Cleared when the prompt finishes; unlike systemPromptAppend it never persists into later turns."),
            ),
            returns = "{sessionId, isNewSession, modelName, status, prompt, responseText, userMessageId, timedOut?}",
            example = ex("prompt" to "Hello", "wait" to true),
        ),
        MethodSpec(
            name = "chat.retry",
            description = "Retry from a specific user message in a session.",
            params = listOf(
                ParamSpec("sessionId", "string", required = true, description = "Target session id."),
                ParamSpec("messageId", "string", required = false, description = "User message id; omit to retry from the most recent user message."),
                ParamSpec("modelEntryId", "string", required = false, description = "Pin retry to a specific entry."),
                ParamSpec("modelGroupId", "string", required = false, description = "Pin retry to a group."),
                ParamSpec("wait", "bool", required = false, default = false, description = "Block until completion."),
                ParamSpec("waitTimeout", "int", required = false, default = 600, description = "Seconds; clamped to [1, 1800]."),
            ),
            returns = "{sessionId, status, retriedMessageId, deletedMessageCount, modelName, responseText, timedOut?}",
            example = ex("sessionId" to "6D0F…", "wait" to true),
        ),
        MethodSpec(
            name = "chat.rerunFromToolBlock",
            description = "Block-boundary re-run: cut at a specific tool_use block (keep earlier blocks in its turn, drop it + everything after) and regenerate. In-app this is the tool-bubble long-press 'Re-run From Here'.",
            params = listOf(
                ParamSpec("sessionId", "string", required = true, description = "Target session id."),
                ParamSpec("assistantMessageId", "string", required = true, description = "UI assistant bubble id owning the tool block."),
                ParamSpec("blockId", "string", required = true, description = "Tool block id (equals its tool_use id)."),
                ParamSpec("wait", "bool", required = false, default = false, description = "Block until completion."),
                ParamSpec("waitTimeout", "int", required = false, default = 600, description = "Seconds; clamped to [1, 1800]."),
            ),
            returns = "{sessionId, status, deletedMessageCount, responseText, timedOut?}",
            example = ex("sessionId" to "6D0F…", "assistantMessageId" to "assistant_…", "blockId" to "call_…", "wait" to true),
        ),
        MethodSpec(
            name = "chat.session.status",
            description = "Poll a session's live status (after async chat.prompt / chat.retry).",
            params = listOf(
                ParamSpec("sessionId", "string", required = true, description = "Target session id."),
            ),
            returns = "{sessionId, title, modelName, isRunning (processing), isStreaming, messageCount, lastMessageRole, updatedAt}",
            example = ex("sessionId" to "6D0F…"),
        ),
        MethodSpec(
            name = "chat.session.cancel",
            description = "Cancel an in-progress agent run. No-op if the session isn't running.",
            params = listOf(
                ParamSpec("sessionId", "string", required = true, description = "Target session id."),
            ),
            returns = "{sessionId, wasRunning, cancelled}",
            example = ex("sessionId" to "6D0F…"),
        ),
        MethodSpec(
            name = "chat.session.selectModel",
            description = "Switch the live session's bound model mid-session (same as tapping a model in the in-app picker: ChatViewModel.selectEntry). Unlike chat.prompt's modelEntryId (which only rewrites the DB binding and is ignored by the loaded VM), this re-resolves the live model/provider. The thinking level is preserved across the switch; the response echoes it back.",
            params = listOf(
                ParamSpec("sessionId", "string", required = true, description = "Target session id."),
                ParamSpec("modelEntryId", "string", required = true, description = "Model entry id to bind (from chat.models.list)."),
            ),
            returns = "{sessionId, modelEntryId, modelName, thinkingLevel}",
            example = ex("sessionId" to "6D0F…", "modelEntryId" to "…/gpt-5.6-sol"),
        ),
        MethodSpec(
            name = "chat.compact.markers.list",
            description = "List all compact markers on a session, oldest → newest. Includes v2 fields (anchorMessageId, version, summaryLength, summaryPreview).",
            params = listOf(
                ParamSpec("sessionId", "string", required = true, description = "Target session id."),
                ParamSpec("includeFullSummary", "bool", required = false, default = false, description = "Include the full summary string in each marker (default: 120-char preview only)."),
            ),
            returns = "{sessionId, count, markers:[{id, version, anchorMessageId, firstKeptMessageId, summaryLength, summaryPreview, compactedCount, createdAt}]}",
            example = ex("sessionId" to "6D0F…"),
        ),
        MethodSpec(
            name = "chat.compact.before",
            description = "Trigger compaction on a session. includesBoundary=true → compactAll semantics (the in-app /compact slash command, anchor = last active message). includesBoundary=false → 'compact up through messageId' (long-press equivalent, anchor = caller-supplied DB message id). In v2 both modes write the same shape of marker — includesBoundary is preserved for ABI compat with iOS.",
            params = listOf(
                ParamSpec("sessionId", "string", required = true, description = "Target session id."),
                ParamSpec("messageId", "string", required = false, description = "DB message id to use as the anchor. Required when includesBoundary=false."),
                ParamSpec("includesBoundary", "bool", required = false, default = false, description = "true → compactAll mode (auto-anchor on last active message)."),
                ParamSpec("waitTimeout", "int", required = false, default = 120, description = "Seconds to wait for compaction LLM call. Clamped [1,1800]."),
            ),
            returns = "{sessionId, messageId, includesBoundary, beforeMarkerCount, afterMarkerCount, wrote, status, timedOut?, error?, latestMarker:{id, version, anchorMessageId, summaryLength, compactedCount, createdAt}}",
            example = ex("sessionId" to "6D0F…", "includesBoundary" to true),
        ),
        MethodSpec(
            name = "chat.compact.revert",
            description = "Revert the most recent compact on a session. Drops the latest marker; cachedLatestMarker falls back to the previous one (or null), then the UI rebuilds.",
            params = listOf(
                ParamSpec("sessionId", "string", required = true, description = "Target session id."),
            ),
            returns = "{sessionId, beforeMarkerCount, afterMarkerCount, removedMarkerId, newLatestMarkerId}",
            example = ex("sessionId" to "6D0F…"),
        ),
        MethodSpec(
            name = "scheduled.runAgentChild",
            description = "[T-agent-port-round3] Create a scheduled task with target mode CHILD_OF (agent task in a chat) and fire it now — the callback CARD path (no delegate block). Debug/e2e only.",
            params = listOf(
                ParamSpec("sessionId", "string", required = true, description = "Parent chat the agent child belongs to."),
                ParamSpec("prompt", "string", required = true, description = "The agent's task."),
                ParamSpec("label", "string", required = false, description = "Task label (becomes the agent title)."),
            ),
            returns = "{taskId, childSessionId}",
            example = ex("sessionId" to "6D0F…", "prompt" to "echo hi"),
        ),
        MethodSpec(
            name = "chat.session.delete",
            description = "Permanently delete a session and its messages. Cancels any in-flight run first.",
            params = listOf(
                ParamSpec("sessionId", "string", required = true, description = "Target session id."),
                ParamSpec("confirm", "bool", required = true, default = false, description = "Must be true."),
            ),
            returns = "{sessionId, deleted}",
            example = ex("sessionId" to "6D0F…", "confirm" to true),
        ),
    )

    private fun encode(method: MethodSpec): JSONObject {
        val params = JSONArray()
        for (p in method.params) {
            val obj = JSONObject().apply {
                put("name", p.name)
                put("type", p.type)
                put("required", p.required)
                put("description", p.description)
            }
            if (p.default != null) obj.put("default", p.default)
            params.put(obj)
        }
        return JSONObject().apply {
            put("name", method.name)
            put("description", method.description)
            put("params", params)
            put("returns", method.returns)
            put("example", method.example)
        }
    }

    fun discover(): JSONObject {
        val arr = JSONArray()
        for (m in methods) arr.put(encode(m))
        return JSONObject().apply {
            put("platform", "android")
            put("version", BuildConfig.VERSION_NAME)
            put("build", BuildConfig.VERSION_CODE)
            put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            put("methodCount", methods.size)
            put("methods", arr)
        }
    }

    val methodNames: List<String>
        get() = methods.map { it.name }
}
