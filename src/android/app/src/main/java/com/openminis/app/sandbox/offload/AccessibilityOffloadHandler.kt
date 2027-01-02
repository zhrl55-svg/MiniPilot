package com.openminis.app.sandbox.offload

import com.openminis.app.accessibility.A11yInputVerify

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import com.openminis.app.a11yflow.mapToScreen
import com.openminis.app.accessibility.A11yGrounding
import com.openminis.app.accessibility.A11yJournal
import com.openminis.app.accessibility.A11yLabels
import com.openminis.app.accessibility.AccessibilityRecoveryManager
import com.openminis.app.accessibility.MediaProjectionAuthorization
import com.openminis.app.accessibility.MinisAccessibilityService
import com.openminis.app.accessibility.NodeRegistry
import com.openminis.app.accessibility.RestrictedSettingsManager
import com.openminis.app.logging.AppLogger
import com.openminis.app.sandbox.NativeOffloadHandler
import com.openminis.app.sandbox.NativeOffloadRequest
import com.openminis.app.sandbox.NativeOffloadResult
import com.openminis.app.sandbox.PRootKernel
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * `android-a11y-cli` — UI-layer automation surface backed by
 * [MinisAccessibilityService]. Mirrors the design doc
 * `docs/.../android-accessibility-cli-design.md`.
 *
 * Output envelope `{ ok, data }` / `{ ok:false, error:{code,message} }`
 * matches the rest of `android-*` so `--quiet` strips it cleanly.
 */
class AccessibilityOffloadHandler(private val context: Context) : NativeOffloadHandler {

    /**
     * Chat session owning the current request. Offload handlers run on
     * multiple worker threads, so this must be thread-local rather than a
     * field; [A11yJournal] uses it to group actions by chat.
     */
    private val requestSessionId = ThreadLocal<String?>()

    companion object {
        private const val TAG = "A11yOffload"
        private const val TOOL = "android-a11y-cli"

        /**
         * [T-android-a11y-screenshot-mount] Where `ui screenshot` writes its PNG.
         *
         * It must be a path PRoot bind-mounts into the guest, or the agent
         * cannot read back what it just captured. The previous location,
         * `getExternalFilesDir("a11y_screenshots")`, is mounted nowhere:
         * `ExecutionCoordinator.buildSessionBindMounts` only exposes
         * `/var/minis/{attachments,offloads,workspace,browser}` (per session)
         * and `/var/minis/{memory,skills,shared,mcp-servers}` (global), so the
         * returned host path resolved through `resolveHostPath`'s rootfs
         * fallback to a file that does not exist and `read_image` answered
         * "File not found".
         *
         * `attachments` is the right namespace rather than `workspace`: it is
         * session-scoped, it is what the system prompt already documents for
         * media the model may render inline, and it is where the sibling
         * producers write (`ImageBudget` spillover, user uploads). The
         * `screenshots/` subdir keeps captures separate from those.
         */
        private const val VAR_MINIS_ATTACHMENTS = "/var/minis/attachments"
        private const val A11Y_SHOT_SUBDIR = "screenshots"

        /** Cap for `ui dump --interactive`; beyond this the model's attention scatters. */
        private const val DEFAULT_INTERACTIVE_NODES = 120

        // [m-20270102-004] P1-2：seq 的停滞阈值改用 [StallTracker] 两级判定
        // （默认第 2 次重复警告、第 4 次重复停，见 StallTracker 注释）；旧的
        // `--stall-k` 参数保留为 `--stall-stop` 的别名（见 SEQ_HELP）。

        /** Bounds for one screen-signature walk (same depth as the dump default). */
        private const val SIG_MAX_DEPTH = 10
        private const val SIG_NODE_CAP = 300

        /**
         * [m-20270101-003] 重放前等记录的应用来到前台的最长时间。应用冷启动一般
         * 1–2 秒；超时仍未就绪就返回 NO_PLAN，调用方回退原路径（不把步骤
         * 落到错误的应用上）。
         */
        private const val LAUNCH_WAIT_MS = 5_000L

        /** How far up from a non-clickable node to look for the real click target. */
        private const val TAP_ANCESTOR_DEPTH = 5

        private const val TOP_HELP = """android-a11y-cli — UI-layer automation via Android AccessibilityService.

Usage:
  android-a11y-cli <group> <subcommand> [flags]

Groups:
  ui        dump | find | info | node | screenshot
  tap       node | xy | text | id | fingerprint
  input     text | clear | key
  seq       --steps '<json array>' [--stall-warn N] [--stall-stop N] [--repeat-ok] [--name <goal> --record] | seq --name <goal> (multi-step flow in one call; --name replays a recorded plan)
  scroll    node | xy | to-text
  gesture   swipe | pinch | path
  wait      appear | disappear | stable | activity
  event     watch | once
  notify    watch | once
  dialog    detect | dismiss
  extract   text | list | form
  journal   tail | clear
  service   status | ping

Output: JSON envelope { ok, data | error: { code, message } }.
Use --compact to emit on a single line; --quiet to strip the envelope.

Actions return `changed` (a visible UI change was observed within ~1s),
`settleMs`, and the resolved `target`. Pass --no-verify to skip that wait.

Each dumped node carries a `fingerprint`: a short content-derived id that
survives a re-dump (unlike `nodeId`, which is regenerated every time).
`tap fingerprint <fp>` re-resolves that element against the live screen, so
a target can never be clicked at a stale position; if the element changed or
left the screen the call fails with STALE_TARGET and says what differs.

First-run: enable "MiniPilot" under Settings → Accessibility, then `service ping`.
"""
        private const val SERVICE_HELP = "service status | ping\n"
        private const val UI_HELP = """ui dump | find | info | node | screenshot

  ui dump                      Dump the current screen.
    --interactive              Keep only actionable nodes, aggregate their
                               labels, redact password fields, cap the result
                               at 120 nodes. This is the prompt-friendly view;
                               prefer it over a raw dump.
    --max-nodes N              Cap the number of emitted nodes (0 = no cap).
    --depth N                  Maximum tree depth (default 10).
    A foreground window with zero nodes returns A11Y_BLIND (self-drawn
                               surface: WebView / Flutter / game); use
                               `ui screenshot` instead of retrying the dump.

  ui screenshot                Capture a system-wide screenshot via
                               AccessibilityService.takeScreenshot (API 30+).
    --scale <float>            Scale factor applied to the captured bitmap
                               (default 0.5; e.g. 1.0 = native, 0.25 = quarter).
    --display <int>            Display id to capture (default 0 = default).
    --inline | -b              Return base64 PNG inline instead of writing
                               to a file. Otherwise the PNG is written to
                               /var/minis/attachments/screenshots/a11y_<ts>.png
                               and the reply carries `path` (that Linux path,
                               ready for read_image), `minis_url`
                               (minis://attachments/screenshots/<file>) and
                               `host_path` (the Android-side path, for
                               debugging only — tools cannot read it).

Action groups (tap/input/scroll/gesture/dialog) return `changed` and
`settleMs`; pass --no-verify to skip the ~1s change-detection wait.
"""
        private const val JOURNAL_HELP = "journal tail [--limit N] | clear\n"
        private const val TAP_HELP = """tap node <id> | tap xy <x> <y> | tap text <s> | tap id <res> | tap fingerprint <fp>

  --ordinal N          tap text / tap fingerprint: pick the Nth match in
                       reading order (1-based, top-to-bottom then left-to-right).
  --expect-fingerprint <fp>
                       tap node: refuse to click unless the live element still
                       has this fingerprint; reports STALE_TARGET otherwise.
  --expect-text <s>    after the action, require <s> to be on screen.
  --expect-gone <s>    after the action, require <s> to be gone.
  --expect-timeout ms  how long to wait for the expectation (default 1500).
  --diff               report which labels appeared/disappeared (tree diff).
"""
        private const val MAX_EDITABLE_DEPTH = 40
        /** How long a write may take to show up in the field before read-back gives up. */
        private const val READBACK_TIMEOUT_MS = 800L
        private const val READBACK_POLL_MS = 50L
        private const val INPUT_HELP = "input text <s> [--node id] [--clear|--append] [--via auto|node|paste] | input clear | input key BACK|HOME|RECENTS|NOTIFICATIONS\n"
        private const val SEQ_HELP = "seq --steps '<json array>' [--stall-warn N] [--stall-stop N] [--repeat-ok] [--name <goal> --record] | seq --name <goal> : run steps in order, stop at the first failure. ops: waitText{text,timeout} | assertText{text} | assertGone{text} | tapText{text,contains,ordinal} | tapFingerprint{fingerprint,ordinal} | inputText{text,node,append,via} | sleep{ms}\n" +
            "  --stall-warn N         warn (record stallWarnings, keep going) at the Nth consecutive repeat of the same action+result with unchanged screen (default 2).\n" +
            "  --stall-stop N         stop with STALLED at the Nth consecutive repeat (default 4; --stall-k is an accepted alias). Warnings do not interrupt. Errors are counted separately from repeats/unchanged steps. A screen exposing no accessibility nodes stops at once with A11Y_BLIND — use `ui screenshot` instead.\n" +
            "  --repeat-ok            exempt: the user explicitly asked for repeats/polling — never count repeats as STALLED (a --name goal mentioning 重复/轮询/repeat/poll also exempts).\n" +
            "  --name <goal> --record record this successful run as a replayable plan for <goal> (same goal + same foreground package replays it later). Only successful runs are recorded.\n" +
            "  seq --name <goal>      replay the recorded plan for <goal> in the foreground package; no plan → NO_PLAN (fall back to the normal path). Any step failure aborts the whole replay — never a partial success.\n"
        private const val SCROLL_HELP = "scroll node <id> [--direction up|down|left|right] [--times n] | scroll xy <x> <y> | scroll to-text <s>\n"
        private const val GESTURE_HELP = "gesture swipe <x1> <y1> <x2> <y2> | gesture pinch <cx> <cy> [--scale f] | gesture path \"x,y:x,y\"\n"
        private const val WAIT_HELP = "wait appear | disappear | stable | activity\n"
        private const val EVENT_HELP = "event watch [--type T] [--package P] [--duration ms] | event once [--type T] [--timeout ms]\n"
        private const val NOTIFY_HELP = "notify watch [--package P] [--text-contains S] [--duration ms] | notify once [--timeout ms]\n"
        private const val DIALOG_HELP = "dialog detect | dialog dismiss [--confirm|--deny|--button TEXT]\n"
        private const val EXTRACT_HELP = "extract text | list [--auto-scroll] | form\n"
    }

    override fun handle(request: NativeOffloadRequest): NativeOffloadResult {
        val args = OffloadArgs(
            request.argv.drop(1),
            booleanFlags = setOf(
                "help", "h", "long", "double", "clear", "append",
                "annotate", "compact", "inline", "b",
                "clickable", "editable", "scrollable", "checked", "enabled",
                "visible-only", "auto-scroll", "auto-dismiss", "auto-confirm",
                "confirm", "deny", "children", "ancestors",
                "interactive", "no-verify", "diff", "record",
            ),
        )
        if (args.hasFlag("h", "help") || args.positional.isEmpty()) {
            return NativeOffloadResult(if (args.positional.isEmpty()) 2 else 0, TOP_HELP)
        }
        val sub = args.positional[0]
        // T330: tri-state agent gate via OffloadPermissionManager. `service`
        // and `--version` are diagnostic and pass through so the agent (or
        // a curious developer) can still verify the service runs even when
        // the agent surface is blocked.
        if (sub != "service" && sub != "--version") {
            if (!OffloadGate.allow("a11y_cli", "android-a11y-cli", request)) {
                return err(
                    args,
                    "PERMISSION_DENIED",
                    "Agent is not allowed to use android-a11y-cli. Open Settings → Permissions → Integrations to change.",
                )
            }
        }
        // [T-android-a11y-force-stop-recovery] A force-stop (system Settings'
        // "Force stop", or an OEM "clear" button) makes the framework strip our
        // component out of Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES. It
        // never self-heals, so without this every subsequent a11y call just
        // returns SERVICE_NOT_RUNNING and the user has no idea the grant is the
        // problem. Detect it here — the single point every real operation
        // passes through — and offer a repair (one-tap via Shizuku when
        // available, otherwise a trip to Settings).
        //
        // `service` / `--version` are exempt for the same reason they bypass
        // the gate above: they are how you DIAGNOSE this state, and prompting
        // from `service status` would be circular.
        //
        // runBlocking matches the established pattern for permission gates in
        // the sibling handlers (Calendar / Contacts / BrowserUse) — offload
        // handlers are invoked off the main thread on a sandbox worker, and
        // `handle` is not a suspend fun. The prompt self-cancels after
        // AccessibilityRecoveryManager.PROMPT_TIMEOUT_MS so this can never
        // block the worker indefinitely.
        if (sub != "service" && sub != "--version" && sub != "journal") {
            val usable = kotlinx.coroutines.runBlocking {
                AccessibilityRecoveryManager.ensureGrantOrPrompt(context)
            }
            if (!usable) {
                // [T-android-restricted-settings] Distinguish the two reasons
                // the grant can be missing. If the OS has flagged this install
                // (sideloaded from a downloaded APK), telling the user to
                // "re-enable it under Settings → Accessibility" sends them to a
                // toggle that is greyed out and cannot be moved — the actual
                // blocker is the restricted-settings gate, so name it.
                val restricted = RestrictedSettingsManager.isRestricted(context)
                return err(
                    args,
                    "SERVICE_NOT_RUNNING",
                    if (restricted) {
                        "Android is blocking the accessibility toggle for this install " +
                            "(\"Restricted setting\" — applies to apps installed from a " +
                            "downloaded APK). Allow it via App info → ⋮ → Allow restricted " +
                            "settings, then enable MiniPilot under Settings → Accessibility. " +
                            "Settings → Permissions → System Permissions has a one-tap fix " +
                            "when Shizuku is available."
                    } else {
                        "Accessibility permission was revoked (this happens after a force-stop). " +
                            "Re-enable MiniPilot under Settings → Accessibility, or use Settings → " +
                            "Permissions → Integrations to repair it with Shizuku."
                    },
                    exit = 77,
                )
            }
        }
        // [T-bg-overlay phase 2 fix] Surface a11y sub-action progress to
        // SessionActivityTracker.currentToolStatus so the background
        // overlay capsule + FGS notification show what the agent is
        // actually doing — "tap by-text Login" instead of the static
        // "Running: a11y_cli". Computed before dispatch so even fast
        // sub-commands (status / ping) get a one-line update before they
        // return. Does NOT touch the per-message tool name / running
        // flag — those stay owned by ChatViewModel so the overlay's
        // tool-icon and indeterminate progress are not affected.
        com.openminis.app.service.SessionActivityTracker.updateToolStatus(
            statusForSubAction(sub, args.positional.getOrNull(1), args),
        )
        requestSessionId.set(request.sessionId)
        return try {
            when (sub) {
                // [T-android-a11y-helper-mount] Resolve screenshots against the
                // session whose attachments dir the guest has MOUNTED: for a
                // helper that is its parent (ExecutionCoordinator binds
                // `fsSessionId ?: sessionId`), not the MINIS_CHAT_SESSION_ID it
                // exports. Otherwise the PNG lands where neither the helper's
                // shell nor read_image can find it.
                "ui"        -> uiSub(
                    args,
                    request.sessionId?.let {
                        com.openminis.app.sandbox.ExecutionCoordinator.mountedSessionIdFor(it)
                    },
                )
                "tap"       -> tapSub(args)
                "input"     -> inputSub(args)
                "scroll"    -> scrollSub(args)
                "gesture"   -> gestureSub(args)
                "wait"      -> waitSub(args)
                "seq"       -> seqSub(args)
                "event"     -> eventSub(args)
                "notify"    -> notifySub(args)
                "dialog"    -> dialogSub(args)
                "extract"   -> extractSub(args)
                "journal"   -> journalSub(args)
                "service"   -> serviceSub(args)
                "--version" -> NativeOffloadResult(0, "android-a11y-cli 0.1\n")
                else        -> NativeOffloadResult(2, "$TOOL: unknown subcommand '$sub'\n$TOP_HELP")
            }
        } catch (e: NotRunning) {
            err(args, "SERVICE_NOT_RUNNING",
                e.message ?: "Accessibility service is not running. Enable MiniPilot under Settings → Accessibility.",
                exit = 77)
        } catch (e: Throwable) {
            AppLogger.warning(TAG, "uncaught: ${e.javaClass.simpleName} ${e.message}")
            err(args, "INTERNAL", "${e.javaClass.simpleName}: ${e.message ?: ""}")
        } finally {
            requestSessionId.remove()
        }
    }

    // ── service ──────────────────────────────────────────────────────────

    private fun serviceSub(args: OffloadArgs): NativeOffloadResult {
        return when (args.positional.getOrNull(1)) {
            null -> NativeOffloadResult(2, SERVICE_HELP)
            "status" -> {
                val svc = MinisAccessibilityService.getInstance()
                val data = JSONObject()
                    .put("running", svc != null)
                    .put("serviceName", MinisAccessibilityService.SERVICE_ID)
                    .put("capabilities", JSONArray().apply {
                        put("retrieveWindowContent"); put("performGestures"); put("watchEvents")
                    })
                    .put("androidVersion", android.os.Build.VERSION.SDK_INT)
                    // [T-android-restricted-settings] `service status` is the
                    // documented way to diagnose why the service won't start,
                    // so report the OS-level block explicitly — otherwise the
                    // only visible fact is running=false, which looks
                    // identical to "the user never enabled it".
                    .put("restrictedSettings", RestrictedSettingsManager.isRestricted(context))
                ok(args, data)
            }
            "ping" -> {
                if (MinisAccessibilityService.getInstance() != null)
                    NativeOffloadResult(0, "✓ Accessibility service is running\n")
                else if (RestrictedSettingsManager.isRestricted(context))
                    NativeOffloadResult(
                        77,
                        "✗ Accessibility service is not running — Android has flagged this " +
                            "install as \"Restricted setting\" and the toggle is greyed out. " +
                            "Allow it via App info → ⋮ → Allow restricted settings first.\n",
                    )
                else
                    NativeOffloadResult(77, "✗ Accessibility service is not running — go to Settings → Accessibility → MiniPilot to enable\n")
            }
            else -> NativeOffloadResult(2, "$TOOL service: unknown action\n$SERVICE_HELP")
        }
    }

    // ── ui ───────────────────────────────────────────────────────────────

    /**
     * [T-android-a11y-screenshot-mount] `sessionId` is threaded in only for
     * `screenshot`, which must resolve the calling chat's own
     * `/var/minis/attachments` rather than whichever session wrote the global
     * bind-mount map last. Null when the call did not come from an agent shell
     * (e.g. the interactive terminal).
     */
    private fun uiSub(args: OffloadArgs, sessionId: String?): NativeOffloadResult {
        return when (args.positional.getOrNull(1)) {
            null         -> NativeOffloadResult(2, UI_HELP)
            "dump"       -> uiDump(args)
            "find"       -> uiFind(args)
            "info"       -> uiInfo(args)
            "node"       -> uiNode(args)
            "screenshot" -> uiScreenshot(args, sessionId)
            else         -> NativeOffloadResult(2, "$TOOL ui: unknown action\n$UI_HELP")
        }
    }

    private fun uiDump(args: OffloadArgs): NativeOffloadResult {
        val svc = svcOrThrow()
        val maxDepth = args.getInt("depth") ?: 10
        val compact = args.hasFlag("compact")
        val interactive = args.hasFlag("interactive")
        val visibleOnly = args.getBool("visible-only") ?: true
        val maxNodes = args.getInt("max-nodes")
            ?: if (interactive) DEFAULT_INTERACTIVE_NODES else 0
        val arr = JSONArray()
        val seen = HashSet<String>()
        var truncated = false
        for (root in svc.rootNodes()) {
            if (walkNode(
                    svc.nodeRegistry, root, 0, maxDepth, visibleOnly, compact,
                    interactive, maxNodes, seen, arr,
                )
            ) {
                truncated = true
                break
            }
        }
        var informative = 0
        for (i in 0 until arr.length()) {
            if (arr.optJSONObject(i)?.optString("name").orEmpty().isNotBlank()) informative++
        }
        // [m-20270101-001] A foreground window that exposes zero nodes is a
        // blind zone, not an empty screen: the surface is self-drawn
        // (WebView / Flutter / game — e.g. WeChat Channels comments) and
        // every a11y operation on it runs blind. Fail loudly with A11Y_BLIND
        // so the caller switches to `ui screenshot` instead of concluding
        // the screen is blank. An interactive dump can legitimately be empty
        // (a page with text but no actionable nodes), so only the raw walk
        // decides blindness: screenSig re-walks the visible nodes.
        if (arr.length() == 0) {
            when (val sig = screenSig(svc)) {
                is ScreenSig.Blind -> {
                    // [m-20270102-003] P0-1 R2: 记下这个包名的屏幕是盲区，快路径重放前会查。
                    A11yScreenHealth.recordBlind(sig.packageName)
                    AppLogger.info(TAG, "ui dump A11Y_BLIND: foreground ${sig.packageName} exposes no nodes")
                    return errData(
                        args, "A11Y_BLIND",
                        "foreground ${sig.packageName.ifBlank { "unknown" }} exposes no accessibility nodes; " +
                            "use `ui screenshot` instead of `ui dump`",
                        JSONObject()
                            .put("packageName", sig.packageName)
                            .put("windowCount", sig.windowCount)
                            .put("count", 0)
                            .put("suggestion", "ui screenshot"),
                    )
                }
                else -> { /* No windows at all, or nodes exist: keep today's ok. */ }
            }
        }
        val data = JSONObject().put("count", arr.length()).put("nodes", arr)
        if (interactive) data.put("interactive", true)
        if (maxNodes > 0) data.put("truncated", truncated || arr.length() >= maxNodes)
        // A nearly empty interactive tree usually means a self-drawn surface
        // (WebView / Flutter / game). Point the model at the screenshot path
        // instead of letting it conclude the screen is blank.
        if (interactive && (arr.length() < 8 || informative < 3)) {
            data.put("screenshotSuggested", true)
        }
        return ok(args, data)
    }

    /**
     * Returns true when [maxNodes] cut the walk short, so the caller can mark
     * the result `truncated`.
     */
    private fun walkNode(
        registry: NodeRegistry, node: AccessibilityNodeInfo?,
        depth: Int, maxDepth: Int, visibleOnly: Boolean, compact: Boolean,
        interactive: Boolean, maxNodes: Int, seen: MutableSet<String>, out: JSONArray,
    ): Boolean {
        if (node == null || depth > maxDepth) return false
        if (maxNodes > 0 && out.length() >= maxNodes) return true
        val visible = !visibleOnly || node.isVisibleToUser
        if (visible && (!interactive || A11yLabels.isActionable(node))) {
            val obj = nodeToJson(registry, node, depth, compact)
            // Interactive mode aggregates labels, so a clickable row and its
            // clickable child often describe the same target. Keep one.
            if (!interactive || seen.add(dedupeKey(obj))) out.put(obj)
        }
        for (i in 0 until node.childCount) {
            if (walkNode(
                    registry, node.getChild(i), depth + 1, maxDepth, visibleOnly,
                    compact, interactive, maxNodes, seen, out,
                )
            ) {
                return true
            }
        }
        return false
    }

    private fun dedupeKey(obj: JSONObject): String {
        val center = obj.optJSONObject("center")
        return listOf(
            obj.optString("role"),
            obj.optString("name"),
            obj.optString("viewId"),
            center?.optInt("x") ?: -1,
            center?.optInt("y") ?: -1,
        ).joinToString("|")
    }

    /**
     * The name a node is shown under: its own text/description, or the label
     * aggregated from its children when it carries none (a clickable list row
     * usually holds the words in a child `TextView`).
     *
     * Password fields and editable values never enter it — [A11yLabels]
     * redacts them — so the name is safe to put in a fingerprint and in the
     * agent-facing dump.
     */
    private fun displayName(n: AccessibilityNodeInfo): String =
        A11yLabels.labelOf(n)

    /** The identity facts of a live node, for fingerprinting and staleness. */
    private fun snapOf(n: AccessibilityNodeInfo, name: String): A11yGrounding.NodeSnap {
        val rect = Rect()
        try { n.getBoundsInScreen(rect) } catch (_: Throwable) {}
        return A11yGrounding.NodeSnap(
            role = A11yLabels.roleOf(n.className?.toString()),
            label = name,
            viewId = n.viewIdResourceName ?: "",
            packageName = n.packageName?.toString() ?: "",
            centerX = rect.centerX(),
            centerY = rect.centerY(),
        )
    }

    private fun nodeToJson(registry: NodeRegistry, n: AccessibilityNodeInfo, depth: Int, compact: Boolean): JSONObject {
        val rect = Rect(); n.getBoundsInScreen(rect)
        val password = n.isPassword
        val name = displayName(n)
        val text = if (password) "" else n.text?.toString() ?: ""
        val desc = if (password) "" else n.contentDescription?.toString() ?: ""
        // [T-android-a11y-fingerprint] The node id is regenerated on every
        // dump, so it cannot carry an intent across calls. The fingerprint is
        // derived from what the element *is* (role, viewId, label, package)
        // instead of where it was, so it survives a re-dump and changes only
        // when the element itself changed. `tap fingerprint <fp>` re-resolves
        // it against the live screen before clicking.
        val snap = snapOf(n, name)
        val fingerprint = A11yGrounding.fingerprint(snap)
        val id = registry.put(n, snap)
        val obj = JSONObject()
            .put("nodeId", id)
            .put("role", A11yLabels.roleOf(n.className?.toString()))
            .put("name", name)
            .put("password", password)
            .put("fingerprint", fingerprint)
            .put("untrusted", true)
        if (compact) {
            if (text.isNotEmpty()) obj.put("text", text)
            if (desc.isNotEmpty()) obj.put("contentDesc", desc)
            n.viewIdResourceName?.takeIf { it.isNotEmpty() }?.let { obj.put("viewId", it) }
            obj.put("clickable", n.isClickable)
            obj.put("center", JSONObject().put("x", rect.centerX()).put("y", rect.centerY()))
        } else {
            obj.put("className", n.className?.toString() ?: "")
            obj.put("text", text)
            obj.put("contentDesc", desc)
            val hint = if (password) "" else n.hintText?.toString() ?: ""
            if (hint.isNotEmpty()) obj.put("hint", hint)
            obj.put("resourceId", n.viewIdResourceName ?: "")
            obj.put("packageName", n.packageName?.toString() ?: "")
            obj.put("bounds", JSONObject()
                .put("left", rect.left).put("top", rect.top)
                .put("right", rect.right).put("bottom", rect.bottom))
            obj.put("center", JSONObject().put("x", rect.centerX()).put("y", rect.centerY()))
            obj.put("clickable", n.isClickable)
            obj.put("longClickable", n.isLongClickable)
            obj.put("scrollable", n.isScrollable)
            obj.put("editable", n.isEditable)
            obj.put("checkable", n.isCheckable)
            obj.put("checked", n.isChecked)
            obj.put("focusable", n.isFocusable)
            obj.put("focused", n.isFocused)
            obj.put("selected", n.isSelected)
            obj.put("enabled", n.isEnabled)
            obj.put("visible", n.isVisibleToUser)
            obj.put("depth", depth)
            obj.put("childCount", n.childCount)
        }
        return obj
    }

    private fun uiFind(args: OffloadArgs): NativeOffloadResult {
        val svc = svcOrThrow()
        val limit = args.getInt("limit") ?: 50
        val depth = args.getInt("depth") ?: 30
        val matches = ArrayList<AccessibilityNodeInfo>()
        for (root in svc.rootNodes()) {
            findMatching(root, args, depth, 0, matches, limit)
            if (matches.size >= limit) break
        }
        val index = args.getInt("index")
        val arr = JSONArray()
        if (index != null) {
            matches.getOrNull(index)?.let { arr.put(nodeToJson(svc.nodeRegistry, it, 0, compact = false)) }
        } else {
            for (m in matches) arr.put(nodeToJson(svc.nodeRegistry, m, 0, compact = false))
        }
        return ok(args, JSONObject().put("count", arr.length()).put("data", arr))
    }

    private fun findMatching(
        node: AccessibilityNodeInfo?, args: OffloadArgs,
        maxDepth: Int, depth: Int,
        out: MutableList<AccessibilityNodeInfo>, limit: Int,
    ) {
        if (node == null || depth > maxDepth || out.size >= limit) return
        if (matchesPredicate(node, args)) out.add(node)
        for (i in 0 until node.childCount) {
            findMatching(node.getChild(i), args, maxDepth, depth + 1, out, limit)
        }
    }

    private fun matchesPredicate(n: AccessibilityNodeInfo, args: OffloadArgs): Boolean {
        val nodeText = if (n.isPassword) null else n.text?.toString()
        args.get("text")?.let { if (nodeText != it) return false }
        args.get("text-contains")?.let { if (nodeText?.contains(it) != true) return false }
        args.get("desc")?.let { if (n.contentDescription?.toString() != it) return false }
        args.get("desc-contains")?.let { if (n.contentDescription?.toString()?.contains(it) != true) return false }
        args.get("id")?.let { if (n.viewIdResourceName != it) return false }
        args.get("class")?.let { if (n.className?.toString() != it) return false }
        args.get("package")?.let { if (n.packageName?.toString() != it) return false }
        if (args.hasFlag("clickable") && !n.isClickable) return false
        if (args.hasFlag("editable") && !n.isEditable) return false
        if (args.hasFlag("scrollable") && !n.isScrollable) return false
        if (args.hasFlag("checked") && !n.isChecked) return false
        if (args.hasFlag("enabled") && !n.isEnabled) return false
        return true
    }

    private fun uiInfo(args: OffloadArgs): NativeOffloadResult {
        val svc = svcOrThrow()
        val (pkg, cls) = svc.foregroundPackage()
        val windows = svc.windowInfos()
        val winArr = JSONArray()
        for (w in windows) {
            winArr.put(JSONObject().apply { for ((k, v) in w) put(k, v ?: JSONObject.NULL) })
        }
        return ok(args, JSONObject()
            .put("packageName", pkg ?: "")
            .put("activityName", cls ?: "")
            .put("windowCount", windows.size)
            .put("windows", winArr))
    }

    private fun uiNode(args: OffloadArgs): NativeOffloadResult {
        val svc = svcOrThrow()
        val nodeId = args.positional.getOrNull(2)
            ?: return NativeOffloadResult(2, "$TOOL ui node: missing <nodeId>\n")
        val n = svc.nodeRegistry.get(nodeId)
            ?: return err(args, "NODE_NOT_FOUND", "no live node with id=$nodeId; re-run `ui dump`")
        val data = nodeToJson(svc.nodeRegistry, n, 0, compact = false)
        if (args.hasFlag("children")) {
            val ch = JSONArray()
            for (i in 0 until n.childCount) {
                n.getChild(i)?.let { ch.put(nodeToJson(svc.nodeRegistry, it, 1, compact = false)) }
            }
            data.put("children", ch)
        }
        if (args.hasFlag("ancestors")) {
            val anc = JSONArray()
            var cur = n.parent
            while (cur != null) { anc.put(nodeToJson(svc.nodeRegistry, cur, 0, compact = true)); cur = cur.parent }
            data.put("ancestors", anc)
        }
        return ok(args, data)
    }

    private fun uiScreenshot(args: OffloadArgs, sessionId: String?): NativeOffloadResult {
        val scale = (args.getDouble("scale") ?: 0.5).toFloat().coerceIn(0.05f, 1.0f)
        val displayId = args.getInt("display") ?: Display.DEFAULT_DISPLAY
        val inline = args.hasFlag("inline", "b")
        val primary: MinisAccessibilityService.ShotResult? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                svcOrThrow().captureScreenshot(displayId)
            } else null
        val raw: Bitmap? = primary?.bitmap
        // 只在主路径确认失败后读取备选帧，避免在成功路径上唤醒采集器。
        val fallback = if (raw == null && MediaProjectionAuthorization.isEnabled(context))
            MediaProjectionAuthorization.activeCapture()?.latestFrame()
        else null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R && fallback == null) {
            return err(args, "NOT_SUPPORTED",
                "ui screenshot requires Android 11 (API 30); use `android-shizuku-cli exec screencap` instead.")
        }
        val fallbackJpeg = fallback?.jpeg
        val fallbackSpec = fallback?.spec
        if (raw == null && fallbackJpeg == null) {
            val shot = primary
            return err(args, shot?.errorCode ?: "TAKE_SCREENSHOT_FAILED",
                shot?.errorMessage ?: "takeScreenshot failed")
        }

        val origW: Int
        val origH: Int
        val scaled: Bitmap = if (raw != null) {
            origW = raw.width
            origH = raw.height
            if (scale == 1.0f) raw else {
                val w = (origW * scale).toInt().coerceAtLeast(1)
                val h = (origH * scale).toInt().coerceAtLeast(1)
                val s = Bitmap.createScaledBitmap(raw, w, h, true)
                if (s !== raw) raw.recycle()
                s
            }
        } else {
            val spec = fallbackSpec!!
            val jpeg = fallbackJpeg!!
            val decoded = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
            if (decoded == null) {
                val shot = primary
                val primaryCode = shot?.errorCode ?: "TAKE_SCREENSHOT_FAILED"
                val primaryMessage = shot?.errorMessage ?: "takeScreenshot failed"
                return err(args, primaryCode,
                    "$primaryMessage; MediaProjection frame decode failed")
            }
            origW = mapToScreen(spec.width.toFloat(), 0f, spec).first.toInt()
            origH = mapToScreen(0f, spec.height.toFloat(), spec).second.toInt()
            val w = (origW * scale).toInt().coerceAtLeast(1)
            val h = (origH * scale).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(decoded, w, h, true).also {
                if (it !== decoded) decoded.recycle()
            }
        }

        val baos = java.io.ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.PNG, 100, baos)
        val outW = scaled.width
        val outH = scaled.height
        scaled.recycle()
        val pngBytes = baos.toByteArray()

        val data = JSONObject()
            .put("displayId", displayId)
            .put("originalWidth", origW)
            .put("originalHeight", origH)
            .put("scaledWidth", outW)
            .put("scaledHeight", outH)
            .put("scale", scale.toDouble())
            .put("sizeBytes", pngBytes.size)

        if (inline) {
            data.put("encoding", "png+base64")
            data.put("base64", android.util.Base64.encodeToString(pngBytes, android.util.Base64.NO_WRAP))
            return ok(args, data)
        }

        // [T-android-a11y-screenshot-mount] Resolve the SESSION's attachments
        // directory, not the global bind-mount map's current answer.
        //
        // PRootKernel.bindMounts is process-global mutable state that
        // ExecutionCoordinator.buildSessionBindMounts overwrites every time ANY
        // session boots a shell, so resolveHostPath is last-writer-wins. Using
        // it alone would drop this chat's screenshot into a different chat's
        // attachments directory whenever two sessions are active — the capture
        // would then be unreadable here and would leak into an unrelated
        // conversation. resolveSessionHostPath bypasses that map for the
        // per-session subdirs and is the API the chat link resolver and
        // read_image already use for exactly this reason.
        //
        // The global map remains the fallback for a call with no session (the
        // interactive terminal), where last-writer-wins is the only answer
        // available and nothing is being attributed to a chat.
        val attachmentsHostDir: java.io.File? = sessionId
            ?.let { PRootKernel.resolveSessionHostPath(it, VAR_MINIS_ATTACHMENTS, context) }
            ?: PRootKernel.resolveHostPath(VAR_MINIS_ATTACHMENTS)

        if (attachmentsHostDir == null) {
            // Do NOT silently fall back to a private directory the way the old
            // `?: cacheDir` chain did: that produced a path the agent cannot
            // read and reported success, which is the whole bug. Fail loudly
            // and name the one flag that still works without a mount.
            return err(args, "NO_ATTACHMENTS_MOUNT",
                "cannot resolve $VAR_MINIS_ATTACHMENTS; run from an agent shell, or pass --inline for base64")
        }

        val dir = java.io.File(attachmentsHostDir, A11Y_SHOT_SUBDIR)
        if (!dir.exists()) dir.mkdirs()
        val filename = "a11y_${System.currentTimeMillis()}.png"
        val file = java.io.File(dir, filename)
        return try {
            java.io.FileOutputStream(file).use { it.write(pngBytes) }
            val linuxPath = "$VAR_MINIS_ATTACHMENTS/$A11Y_SHOT_SUBDIR/$filename"
            // `path` is the guest path so it can be handed straight to
            // read_image / the shell. This replaces the host absolute path the
            // old code returned, which no agent-side tool could open.
            data.put("path", linuxPath)
            data.put("minis_url", "minis://attachments/$A11Y_SHOT_SUBDIR/$filename")
            // Kept for debugging and for any caller that genuinely wants the
            // Android-side location; it is NOT readable from the sandbox.
            data.put("host_path", file.absolutePath)
            ok(args, data)
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "screenshot write failed: ${t.message}")
            err(args, "WRITE_FAILED", "failed to write PNG: ${t.javaClass.simpleName}: ${t.message ?: ""}")
        }
    }

    // ── tap ──────────────────────────────────────────────────────────────

    private fun tapSub(args: OffloadArgs): NativeOffloadResult {
        return when (args.positional.getOrNull(1)) {
            null   -> NativeOffloadResult(2, TAP_HELP)
            "node" -> tapNode(args)
            "xy"   -> tapXY(args)
            "text" -> tapText(args)
            "id"   -> tapId(args)
            "fingerprint" -> tapFingerprint(args)
            else   -> NativeOffloadResult(2, "$TOOL tap: unknown action\n$TAP_HELP")
        }
    }

    private fun tapNode(args: OffloadArgs): NativeOffloadResult {
        val svc = svcOrThrow()
        val nodeId = args.positional.getOrNull(2)
            ?: return NativeOffloadResult(2, "$TOOL tap node: missing <nodeId>\n")
        val n = svc.nodeRegistry.get(nodeId)
            ?: return err(args, "NODE_NOT_FOUND", "no live node with id=$nodeId")
        // [T-android-a11y-fingerprint] The registry holds the node as it was
        // when it was dumped. A recycled list row keeps the id but now shows
        // something else, so a blind click would land on the wrong item.
        // Re-read the node and refuse when it no longer is what the agent
        // picked.
        args.get("expect-fingerprint")?.let { expected ->
            val actual = liveFingerprint(n)
            if (actual != expected) {
                val remembered = svc.nodeRegistry.snapshotOf(nodeId)
                val liveShape = if (actual != null) liveSnap(n) else null
                val diff = remembered?.let { r -> liveShape?.let { l -> A11yGrounding.staleDiff(r, l) } }
                val detail = when {
                    actual == null -> "the element is no longer on screen"
                    diff != null && diff.kind != A11yGrounding.StaleKind.SAME -> diff.detail
                    else -> "expected fingerprint $expected, but the element's live fingerprint is $actual"
                }
                return errData(
                    args, "STALE_TARGET",
                    "node $nodeId no longer matches the expected fingerprint; $detail",
                    JSONObject().put("nodeId", nodeId)
                        .put("expectedFingerprint", expected)
                        .put("actualFingerprint", actual ?: "")
                        .put("detail", detail),
                )
            }
        }
        val before = probeBefore(svc, args)
        val beforeLabels = captureLabelsIfNeeded(svc, args)
        // Capture the target before the click: a successful tap often replaces
        // the node (new activity, dialog dismissed), leaving it stale.
        val target = targetJson(n)
        containerGuard(args, n, nodeId = nodeId, fingerprint = args.get("expect-fingerprint"))?.let { return it }
        val (clicked, via) = performTapOnNode(svc, n, args)
        if (!clicked) {
            return err(args, "ACTION_FAILED", "click failed on node $nodeId and coordinate fallback")
        }
        val out = finishAction(
            svc, args, "tap.node", before,
            JSONObject().put("nodeId", nodeId).put("via", via).put("target", target),
            target,
        )
        return finalizeTap(svc, args, out, beforeLabels)
    }

    private fun tapXY(args: OffloadArgs): NativeOffloadResult {
        val svc = svcOrThrow()
        val x = args.positional.getOrNull(2)?.toIntOrNull()
            ?: return NativeOffloadResult(2, "$TOOL tap xy: missing <x>\n")
        val y = args.positional.getOrNull(3)?.toIntOrNull()
            ?: return NativeOffloadResult(2, "$TOOL tap xy: missing <y>\n")
        return tapXYRaw(svc, x, y, args)
    }

    private fun tapXYRaw(svc: MinisAccessibilityService, x: Int, y: Int, args: OffloadArgs): NativeOffloadResult {
        val targetNode = A11yLabels.nodeAt(svc.rootNodes(), x, y)
        val target = targetNode?.let { targetJson(it) }
        val before = probeBefore(svc, args)
        val beforeLabels = captureLabelsIfNeeded(svc, args)
        if (!dispatchTap(svc, x, y, args)) {
            return err(args, "GESTURE_FAILED", "dispatchGesture returned cancelled / timed out")
        }
        val data = JSONObject().put("x", x).put("y", y).put("action", "tap").put("via", "coordinate")
        target?.let { data.put("target", it) }
        val out = finishAction(svc, args, "tap.xy", before, data, target)
        return finalizeTap(svc, args, out, beforeLabels)
    }

    private fun tapText(args: OffloadArgs): NativeOffloadResult {
        val svc = svcOrThrow()
        val text = args.positional.getOrNull(2)
            ?: return NativeOffloadResult(2, "$TOOL tap text: missing <text>\n")
        val contains = args.hasFlag("contains")
        val index = args.getInt("index") ?: 0
        val matches = ArrayList<AccessibilityNodeInfo>()
        for (root in svc.rootNodes()) findByTextOrDesc(root, text, contains, 30, 0, matches)
        // The status bar's Wi-Fi/Bluetooth labels live in a system window and
        // often precede the app window in traversal order. A text tap means
        // the app's label, so prefer nodes owned by the foreground package.
        val candidates = preferForeground(svc, matches)
        val n = pickCandidate(candidates, args)
            ?: return err(args, "NODE_NOT_FOUND",
                "no node with text${if (contains) " containing " else "="}\"$text\" (matches: ${matches.size})")
        val before = probeBefore(svc, args)
        val beforeLabels = captureLabelsIfNeeded(svc, args)
        val target = targetJson(n)
        val (clicked, via) = performTapOnNode(svc, n, args)
        if (!clicked) {
            return err(args, "ACTION_FAILED", "click failed on text \"$text\" and coordinate fallback")
        }
        val out = finishAction(
            svc, args, "tap.text", before,
            JSONObject().put("text", text).put("via", via).put("target", target),
            target,
        )
        return finalizeTap(svc, args, out, beforeLabels)
    }

    /**
     * Picks the node a text tap should hit.
     *
     * `--index N` keeps its old meaning: the Nth match in tree order (0-based).
     * `--ordinal N` is the new one: the Nth match in *reading* order — the
     * order a human reads the screen in, not the order the adapter happened
     * to emit. With neither, the first match wins, exactly as before.
     *
     * For an ordinal the candidates are narrowed first: a row and the label
     * inside it often carry the same text, and counting both would make
     * "the second result" land on the wrong one. The narrower (smaller) node
     * is the one that is visible.
     */
    private fun pickCandidate(
        candidates: List<AccessibilityNodeInfo>,
        args: OffloadArgs,
    ): AccessibilityNodeInfo? {
        val ordinal = args.getInt("ordinal")
        if (ordinal == null) {
            val index = args.getInt("index") ?: 0
            return candidates.getOrNull(index)
        }
        if (ordinal < 1) return null
        val narrowed = narrowCandidates(candidates)
        if (narrowed.isEmpty()) return null
        val snaps = narrowed.map { snapOf(it, displayName(it)) }
        val idx = A11yGrounding.selectOrdinal(snaps, ordinal) ?: return null
        return narrowed[idx]
    }

    /**
     * Drops the candidates that merely *contain* another candidate.
     *
     * A clickable list row and the `TextView` inside it often share the same
     * text; counting both would make "the second result" land on the wrong
     * one. The narrower (smaller) node is the one that is visible.
     */
    private fun narrowCandidates(candidates: List<AccessibilityNodeInfo>): List<AccessibilityNodeInfo> {
        if (candidates.size <= 1) return candidates
        val rects = candidates.map { n ->
            val r = Rect()
            try { n.getBoundsInScreen(r) } catch (_: Throwable) {}
            r
        }
        return candidates.filterIndexed { i, _ ->
            val rect = rects[i]
            if (rect.width() <= 0 || rect.height() <= 0) return@filterIndexed true
            rects.indices.none { j ->
                if (j == i) return@none false
                val other = rects[j]
                if (other.width() <= 0 || other.height() <= 0) return@none false
                rect.contains(other) && !other.contains(rect)
            }
        }
    }

    /**
     * Refuses a tap on an *aggregate container*.
     *
     * A container (the list of a settings screen, a card, a section) often
     * carries no text of its own and shows the words of its children. Tapping
     * it lands on whatever sits at its centre — on a settings list that is an
     * arbitrary row, so the agent silently navigates somewhere it never
     * asked for. Refusing is the honest answer: the target names a group,
     * not a thing.
     *
     * The guard stays narrow on purpose. A clickable row, a node with a
     * clickable ancestor (where the tap would actually land), and a passive
     * node with a label of its own are all legitimate targets and pass.
     */
    private fun containerGuard(
        args: OffloadArgs,
        n: AccessibilityNodeInfo,
        nodeId: String?,
        fingerprint: String?,
    ): NativeOffloadResult? {
        val own = try { A11yLabels.ownLabel(n) } catch (_: Throwable) { "" }
        // "Pressable", not "actionable": a scrollable list can be scrolled but
        // is not a thing to press — its centre is an arbitrary child.
        val actionable = A11yLabels.isPressable(n)
        val hasActionableAncestor = hasActionableAncestor(n)
        if (!A11yGrounding.isAggregateContainer(own, actionable, hasActionableAncestor)) return null
        val role = A11yLabels.roleOf(n.className?.toString())
        val data = JSONObject()
            .put("role", role)
            .put("reason", "this element only aggregates its children's text; tapping it would hit an arbitrary child")
            .put("hint", "tap a child instead: use the fingerprint of a specific row, or `tap text <label>`")
        nodeId?.let { data.put("nodeId", it) }
        fingerprint?.let { data.put("fingerprint", it) }
        return errData(
            args = args,
            code = "CONTAINER_TARGET",
            message = "refusing to tap an aggregate container (role=$role): it has no text of its own, so the click would land on an arbitrary child",
            data = data,
        )
    }

    /**
     * True when one of the node's ancestors is clickable.
     *
     * A text inside a clickable row is not a container: the tap lands on the
     * row, which is exactly what the agent wanted.
     */
    private fun hasActionableAncestor(n: AccessibilityNodeInfo): Boolean {
        var cur = try { n.parent } catch (_: Throwable) { null }
        var level = 0
        while (cur != null && level <= TAP_ANCESTOR_DEPTH) {
            if (A11yLabels.isPressable(cur)) return true
            cur = try { cur.parent } catch (_: Throwable) { null }
            level++
        }
        return false
    }

    /**
     * Re-resolves an element by its content fingerprint against the *live*
     * screen and taps it there.
     *
     * The alternative — remembering a node id and a coordinate — is what
     * goes wrong on a phone: the id is regenerated on every dump and the
     * coordinate goes stale as soon as the list scrolls. The fingerprint is
     * derived from what the element *is*, so it survives both; if the
     * element changed its text or left the screen, the fingerprint no longer
     * matches and the call fails with `STALE_TARGET` instead of clicking
     * whatever happens to sit at the old position.
     */
    private fun tapFingerprint(args: OffloadArgs): NativeOffloadResult {
        val svc = svcOrThrow()
        val fp = args.positional.getOrNull(2)?.trim()
            ?: return NativeOffloadResult(2, "$TOOL tap fingerprint: missing <fingerprint>\n")
        val matches = ArrayList<Pair<AccessibilityNodeInfo, A11yGrounding.NodeSnap>>()
        for (root in svc.rootNodes()) collectByFingerprint(root, fp, matches, 0)
        if (matches.isEmpty()) {
            val detail = staleDetailFor(svc, fp)
            return errData(
                args, "STALE_TARGET",
                "no element on screen matches fingerprint $fp; $detail",
                JSONObject().put("fingerprint", fp).put("detail", detail),
            )
        }
        val n = pickFingerprintCandidate(svc, matches, args)
            ?: return errData(
                args, "AMBIGUOUS_TARGET",
                "${matches.size} elements share fingerprint $fp; pass --ordinal N to choose one",
                JSONObject().put("fingerprint", fp).put("matches", matches.size),
            )
        val before = probeBefore(svc, args)
        val beforeLabels = captureLabelsIfNeeded(svc, args)
        val target = targetJson(n)
        containerGuard(args, n, nodeId = null, fingerprint = fp)?.let { return it }
        val (clicked, via) = performTapOnNode(svc, n, args)
        if (!clicked) {
            return err(args, "ACTION_FAILED", "click failed on fingerprint $fp and coordinate fallback")
        }
        val out = finishAction(
            svc, args, "tap.fingerprint", before,
            JSONObject().put("fingerprint", fp).put("via", via).put("target", target),
            target,
        )
        return finalizeTap(svc, args, out, beforeLabels)
    }

    /** Walks the live tree collecting the nodes that carry [fp]. */
    private fun collectByFingerprint(
        node: AccessibilityNodeInfo?, fp: String,
        out: MutableList<Pair<AccessibilityNodeInfo, A11yGrounding.NodeSnap>>,
        depth: Int,
    ) {
        if (node == null || depth > 30 || out.size >= 64) return
        val snap = snapOf(node, displayName(node))
        if (A11yGrounding.fingerprint(snap) == fp) out.add(node to snap)
        for (i in 0 until node.childCount) {
            collectByFingerprint(node.getChild(i), fp, out, depth + 1)
        }
    }

    /**
     * Chooses among the elements that share a fingerprint.
     *
     * `--ordinal N` picks the Nth in reading order. Otherwise the foreground
     * app wins over the system windows, an actionable element wins over a
     * passive one, and if that still leaves more than one the call is
     * refused rather than clicking a guess.
     */
    private fun pickFingerprintCandidate(
        svc: MinisAccessibilityService,
        matches: List<Pair<AccessibilityNodeInfo, A11yGrounding.NodeSnap>>,
        args: OffloadArgs,
    ): AccessibilityNodeInfo? {
        val ordinal = args.getInt("ordinal")
        if (ordinal != null) {
            if (ordinal < 1) return null
            val snaps = matches.map { it.second }
            val idx = A11yGrounding.selectOrdinal(snaps, ordinal) ?: return null
            return matches[idx].first
        }
        if (matches.size == 1) return matches[0].first
        val pkg = try { svc.foregroundPackage().first } catch (_: Throwable) { null }
        var pool = matches
        if (!pkg.isNullOrBlank()) {
            val own = pool.filter { it.second.packageName == pkg }
            if (own.isNotEmpty()) pool = own
        }
        val actionable = pool.filter { A11yLabels.isActionable(it.first) }
        if (actionable.isNotEmpty()) pool = actionable
        return if (pool.size == 1) pool[0].first else null
    }

    /**
     * Explains why a fingerprint no longer resolves.
     *
     * When the fingerprint was dumped before, the remembered snapshot says
     * what the element looked like; the live tree may still hold a node with
     * the same identity but a different label ("the button now reads 登录中").
     */
    private fun staleDetailFor(svc: MinisAccessibilityService, fp: String): String {
        val remembered = svc.nodeRegistry.snapshotOfFingerprint(fp)
            ?: return "it was never seen on this screen (dump first, then reuse the fingerprint)"
        var found: A11yGrounding.NodeSnap? = null
        for (root in svc.rootNodes()) {
            val hit = findSameIdentity(root, remembered)
            if (hit != null) { found = hit; break }
        }
        val current = found ?: return "the element is no longer on screen"
        val diff = A11yGrounding.staleDiff(remembered, current)
        return diff.detail
    }

    private fun findSameIdentity(
        node: AccessibilityNodeInfo?, remembered: A11yGrounding.NodeSnap,
    ): A11yGrounding.NodeSnap? {
        if (node == null) return null
        // Without a viewId, role+package match dozens of sibling Groups (the
        // toolbar title Group would masquerade as a row label). Only attempt
        // a same-widget lookup when the viewId actually narrows it down.
        if (remembered.viewId.isNotBlank()) {
            val snap = snapOf(node, displayName(node))
            if (A11yGrounding.sameIdentity(remembered, snap)) return snap
        }
        for (i in 0 until node.childCount) {
            findSameIdentity(node.getChild(i), remembered)?.let { return it }
        }
        return null
    }

    private fun findByTextOrDesc(
        node: AccessibilityNodeInfo?, target: String, contains: Boolean,
        maxDepth: Int, depth: Int, out: MutableList<AccessibilityNodeInfo>,
    ) {
        if (node == null || depth > maxDepth) return
        // Password fields match by label only; their value is not searchable
        // (and the reply redacts it anyway).
        val t = if (node.isPassword) null else node.text?.toString()
        val d = node.contentDescription?.toString()
        val match = if (contains)
            (t != null && t.contains(target)) || (d != null && d.contains(target))
        else
            t == target || d == target
        if (match) out.add(node)
        for (i in 0 until node.childCount) findByTextOrDesc(node.getChild(i), target, contains, maxDepth, depth + 1, out)
    }

    private fun tapId(args: OffloadArgs): NativeOffloadResult {
        val svc = svcOrThrow()
        val rid = args.positional.getOrNull(2)
            ?: return NativeOffloadResult(2, "$TOOL tap id: missing <resourceId>\n")
        val matches = ArrayList<AccessibilityNodeInfo>()
        for (root in svc.rootNodes()) findByResourceId(root, rid, 30, 0, matches)
        // A bare `android:id/title` exists in system windows too; prefer the
        // app the user is looking at.
        val n = preferForeground(svc, matches).firstOrNull()
            ?: return err(args, "NODE_NOT_FOUND", "no node with resource-id=$rid")
        val before = probeBefore(svc, args)
        val beforeLabels = captureLabelsIfNeeded(svc, args)
        val target = targetJson(n)
        val (clicked, via) = performTapOnNode(svc, n, args)
        if (!clicked) {
            return err(args, "ACTION_FAILED", "click failed on resource-id=$rid and coordinate fallback")
        }
        val out = finishAction(
            svc, args, "tap.id", before,
            JSONObject().put("resourceId", rid).put("via", via).put("target", target),
            target,
        )
        return finalizeTap(svc, args, out, beforeLabels)
    }

    private fun findByResourceId(
        node: AccessibilityNodeInfo?, rid: String,
        maxDepth: Int, depth: Int, out: MutableList<AccessibilityNodeInfo>,
    ) {
        if (node == null || depth > maxDepth) return
        if (node.viewIdResourceName == rid) out.add(node)
        for (i in 0 until node.childCount) findByResourceId(node.getChild(i), rid, maxDepth, depth + 1, out)
    }

    /**
     * Prefer nodes owned by the foreground app. The status bar (system UI) is
     * a separate window whose labels ("WLAN", "蓝牙", "电量") often precede the
     * app window in [MinisAccessibilityService.rootNodes] order, so a naive
     * `tap text WLAN` can hit the status bar instead of the settings row.
     */
    private fun preferForeground(
        svc: MinisAccessibilityService,
        matches: List<AccessibilityNodeInfo>,
    ): List<AccessibilityNodeInfo> {
        if (matches.size <= 1) return matches
        val pkg = try { svc.foregroundPackage().first } catch (_: Throwable) { null }
        if (pkg.isNullOrBlank()) return matches
        val preferred = matches.filter { it.packageName?.toString() == pkg }
        return if (preferred.isNotEmpty()) preferred else matches
    }

    // ── post-action verification ──────────────────────────────────────────

    /**
     * The visible labels of the current screen, or null when the caller did
     * not ask for a diff — collecting them costs a tree walk, so it must stay
     * opt-in.
     */
    private fun captureLabelsIfNeeded(svc: MinisAccessibilityService, args: OffloadArgs): List<String>? {
        if (!args.hasFlag("diff")) return null
        return A11yLabels.labels(svc.rootNodes())
    }

    /**
     * Checks the action's effect at the *content* level and reports the
     * tree diff.
     *
     * `changed` only says "the tree looks different"; it cannot say the
     * click did what was meant. `--expect-text` / `--expect-gone` name the
     * text that must (or must no longer) be on screen, and `--diff` lists
     * the labels that appeared and disappeared — the Android-native
     * equivalent of OpenSky's pixel-block comparison, and far more precise.
     *
     * The expectation is checked against the screen *after* the action has
     * settled, so a navigation that takes a moment is not a false failure.
     */
    private fun finalizeTap(
        svc: MinisAccessibilityService,
        args: OffloadArgs,
        data: JSONObject,
        beforeLabels: List<String>?,
    ): NativeOffloadResult {
        if (beforeLabels != null) {
            val diff = A11yGrounding.diff(beforeLabels, A11yLabels.labels(svc.rootNodes()))
            data.put("diff", JSONObject()
                .put("added", org.json.JSONArray(diff.added))
                .put("removed", org.json.JSONArray(diff.removed)))
        }
        val expectText = args.get("expect-text")
        val expectGone = args.get("expect-gone")
        if (expectText == null && expectGone == null) return ok(args, data)

        val timeout = (args.getLong("expect-timeout") ?: 2_000L).coerceIn(100L, 15_000L)
        val deadline = SystemClock.uptimeMillis() + timeout
        var satisfied = false
        while (SystemClock.uptimeMillis() < deadline) {
            satisfied = when {
                expectText != null -> textPresent(svc, expectText)
                else -> !textPresent(svc, expectGone!!)
            }
            if (satisfied) break
            Thread.sleep(120L)
        }
        val actual = screenTexts(svc)
        if (!satisfied) {
            val expected = expectText ?: expectGone!!
            val mode = if (expectText != null) "appear" else "disappear"
            return errData(
                args, "EXPECT_FAILED",
                "expected \"$expected\" to $mode within ${timeout}ms after the action",
                JSONObject()
                    .put("expected", expected)
                    .put("mode", mode)
                    .put("actual", actual)
                    .put("changed", data.optBoolean("changed")),
            )
        }
        data.put("expect", JSONObject()
            .put("text", expectText ?: expectGone)
            .put("mode", if (expectText != null) "appear" else "disappear")
            .put("satisfied", true))
        return ok(args, data)
    }

    /**
     * The live fingerprint of a node, re-read from the window.
     *
     * [AccessibilityNodeInfo.refresh] asks the framework for the node's
     * current state. A recycled list row keeps the same id but now describes
     * a different view, and the refresh is what makes that visible — without
     * it the stale snapshot would still answer with the old text.
     *
     * Returns null when the node is gone: the framework cannot refresh it.
     */
    private fun liveFingerprint(n: AccessibilityNodeInfo): String? {
        val refreshed = try { n.refresh() } catch (_: Throwable) { false }
        if (!refreshed) return null
        return A11yGrounding.fingerprint(liveSnap(n))
    }

    private fun liveSnap(n: AccessibilityNodeInfo): A11yGrounding.NodeSnap =
        snapOf(n, displayName(n))

    /** Human-readable difference between the remembered and the live shape. */
    private fun staleDetail(
        remembered: A11yGrounding.NodeSnap,
        current: A11yGrounding.NodeSnap,
    ): String = A11yGrounding.staleDiff(remembered, current).detail

    // ── input ────────────────────────────────────────────────────────────

    private fun inputSub(args: OffloadArgs): NativeOffloadResult {
        return when (args.positional.getOrNull(1)) {
            null    -> NativeOffloadResult(2, INPUT_HELP)
            "text"  -> inputText(args)
            "clear" -> inputClear(args)
            "key"   -> inputKey(args)
            else    -> NativeOffloadResult(2, "$TOOL input: unknown action\n$INPUT_HELP")
        }
    }

    private fun inputText(args: OffloadArgs): NativeOffloadResult {
        val svc = svcOrThrow()
        val text = args.positional.getOrNull(2)
            ?: return NativeOffloadResult(2, "$TOOL input text: missing <text>\n")
        val node = resolveTargetEditable(svc, args)
            ?: return err(args, "NODE_NOT_FOUND", "no editable focus and no --node specified")
        val base = if (args.hasFlag("append")) node.text?.toString() ?: "" else ""
        val finalText = base + text
        val before = probeBefore(svc, args)
        val target = targetJson(node)
        val via = args.get("via")?.lowercase().orEmpty()
        if (via.isNotEmpty() && via != "auto" && via != "node" && via != "paste") {
            return err(args, "INVALID_ARGS", "--via must be auto, node or paste")
        }
        val attempt = setAndVerify(svc, node, finalText, forcePaste = via == "paste")
        if (!attempt.accepted) {
            val why = if (via == "paste") "ACTION_PASTE failed (node may not be editable)"
                      else "ACTION_SET_TEXT failed (node may not be editable)"
            return errData(
                args, "ACTION_FAILED", why,
                JSONObject().put("verified", false).put("tried", org.json.JSONArray(attempt.tried)),
            )
        }
        if (!attempt.verified) {
            return errData(
                args, "INPUT_NOT_VERIFIED",
                "the field accepted the input but does not read back as expected; not reporting success",
                verifyJson(node, finalText, attempt),
            )
        }
        val data = JSONObject()
            .put("chars", finalText.length)
            .put("action", "setText")
            .put("via", attempt.via)
            .put("target", target)
            .put("verified", true)
        if (node.isPassword) {
            data.put("password", true).put("readbackChars", attempt.actual?.length ?: 0)
        } else {
            data.put("readback", if (attempt.hint) "" else attempt.actual.orEmpty())
        }
        return ok(args, finishAction(
            svc, args, "input.text", before, data, target, chars = finalText.length,
        ))
    }

    private fun inputClear(args: OffloadArgs): NativeOffloadResult {
        val svc = svcOrThrow()
        val node = resolveTargetEditable(svc, args)
            ?: return err(args, "NODE_NOT_FOUND", "no editable focus and no --node specified")
        val before = probeBefore(svc, args)
        val target = targetJson(node)
        if (!svc.setNodeText(node, "")) {
            return err(args, "ACTION_FAILED", "ACTION_SET_TEXT('') failed")
        }
        val rb = awaitReadBack(node) { A11yInputVerify.clearMatches(it.text, it.hint) }
        if (!A11yInputVerify.clearMatches(rb.text, rb.hint)) {
            return errData(
                args, "INPUT_NOT_VERIFIED", "clear was accepted but the field still has text",
                JSONObject().put("verified", false).put("actualChars", rb.text?.length ?: -1),
            )
        }
        val data = JSONObject()
            .put("action", "clear")
            .put("via", "node")
            .put("target", target)
            .put("verified", true)
        return ok(args, finishAction(svc, args, "input.clear", before, data, target))
    }

    private class ReadBack(val text: String?, val hint: Boolean)

    private class InputAttempt(
        val accepted: Boolean,
        val verified: Boolean,
        val via: String,
        val actual: String?,
        val hint: Boolean,
        val tried: List<String>,
    )

    /** Re-reads the live field until [match] accepts it. Never throws. */
    private fun awaitReadBack(node: AccessibilityNodeInfo, match: (ReadBack) -> Boolean): ReadBack =
        A11yInputVerify.pollUntil(READBACK_TIMEOUT_MS, READBACK_POLL_MS, { readBack(node) }, match)

    /** Re-reads the live field. Never throws: an unreadable field reads as unknown. */
    private fun readBack(node: AccessibilityNodeInfo): ReadBack = try {
        node.refresh()
        ReadBack(node.text?.toString(), node.isShowingHintText)
    } catch (_: Throwable) {
        ReadBack(null, false)
    }

    /**
     * Writes [expected] into [node] and reads it back. Channels run in order and
     * stop at the first whose read-back matches:
     * 1. ACTION_SET_TEXT
     * 2. ACTION_FOCUS, then ACTION_SET_TEXT again
     * 3. clear, then clipboard paste (ACTION_PASTE)
     * `--via paste` skips 1 and 2 and runs only 3.
     * A channel that is accepted but does not read back is not a success.
     */
    private fun setAndVerify(
        svc: MinisAccessibilityService,
        node: AccessibilityNodeInfo,
        expected: String,
        forcePaste: Boolean = false,
    ): InputAttempt {
        val tried = mutableListOf<String>()
        var accepted = false
        var last = ReadBack(null, false)

        fun settle(channel: String): Boolean {
            tried += channel
            last = awaitReadBack(node) { A11yInputVerify.textMatches(expected, it.text, it.hint) }
            return A11yInputVerify.textMatches(expected, last.text, last.hint)
        }

        if (!forcePaste) {
            if (svc.setNodeText(node, expected)) {
                accepted = true
                if (settle("set-text")) return InputAttempt(true, true, "node", last.text, last.hint, tried)
            } else {
                tried += "set-text:refused"
            }

            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            if (svc.setNodeText(node, expected)) {
                accepted = true
                if (settle("focus+set-text")) return InputAttempt(true, true, "node-refocus", last.text, last.hint, tried)
            } else {
                tried += "focus+set-text:refused"
            }
        }

        if (pasteViaClipboard(node, expected)) {
            accepted = true
            if (settle("clipboard-paste")) return InputAttempt(true, true, "clipboard-paste", last.text, last.hint, tried)
        } else {
            tried += "clipboard-paste:refused"
        }

        return InputAttempt(accepted, false, "none", last.text, last.hint, tried)
    }

    /**
     * Clipboard paste channel. Paste inserts at the caret, so the field is
     * emptied first and [text] is pasted whole. Android only honours the
     * clipboard write while the app is in the foreground, so this can be
     * refused; the read-back decides whether it worked.
     */
    private fun pasteViaClipboard(node: AccessibilityNodeInfo, text: String): Boolean = try {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, android.os.Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
        })
        cm.setPrimaryClip(android.content.ClipData.newPlainText("minis-a11y", text))
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
    } catch (_: Throwable) {
        false
    }

    /** Error body for a failed read-back. Password values are never echoed. */
    private fun verifyJson(node: AccessibilityNodeInfo, expected: String, attempt: InputAttempt): JSONObject {
        val redact = try { node.isPassword } catch (_: Throwable) { false }
        return JSONObject()
            .put("verified", false)
            .put("expectedChars", expected.length)
            .put("actualChars", attempt.actual?.length ?: -1)
            .put("actualPreview", if (redact) "<redacted>" else A11yInputVerify.preview(attempt.actual, attempt.hint))
            .put("tried", org.json.JSONArray(attempt.tried))
    }

    /** Error reply that carries structured data alongside ok:false. */
    private fun errData(args: OffloadArgs, code: String, message: String, data: JSONObject, exit: Int = 1): NativeOffloadResult {
        val body = JSONObject().put("ok", false).put("error",
            JSONObject().put("code", code).put("message", message).put("data", data)).toString()
        return NativeOffloadResult(exit, OffloadOutput.formatBody(body, args) + "\n")
    }

    /**
     * [m-20270101-003] 把记录的应用拉到前台（重放前）。返回 false 表示应用
     * 未安装或启动失败 —— 调用方回退原路径，不把步骤落到错误的应用上。
     * （与 LocalCapabilityExecutor 的 appLaunch 同一原语。）
     */
    private fun launchPackage(packageName: String): Boolean {
        val intent = runCatching {
            context.packageManager.getLaunchIntentForPackage(packageName)
        }.getOrNull() ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    /** [m-20270101-003] 等目标应用成为前台（最多 [timeoutMs]）。重放前确认应用已就绪。 */
    private fun waitForForeground(
        svc: MinisAccessibilityService,
        packageName: String,
        timeoutMs: Long,
    ): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (svc.foregroundPackage().first == packageName) return true
            Thread.sleep(200L)
        }
        return svc.foregroundPackage().first == packageName
    }

    // ── seq: several steps in one call, stop at the first failure ─────────

    private fun seqSub(args: OffloadArgs): NativeOffloadResult {
        val svc = svcOrThrow()
        // [m-20270101-003] 记录的包名取流程开始时的前台（流程可能跨应用、在 B 里
        // 结束；重放从 A 触发，包名必须对得上开始时的 A）。结束时的屏幕签名
        // （fingerprint）仍取结束值，那个本来就是“命中指纹”的含义。
        val startPkg = svc.foregroundPackage().first.orEmpty()
        val name = args.get("name")?.trim().orEmpty()
        val wantRecord = args.hasFlag("record")
        val raw = args.get("steps")
        // [m-20270101-003] A2: 只有 --name、没有 --steps 时是重放模式：按目标语义 +
        // 开始时前台包名找记录，命中就按序重放记录里的步骤；没有记录时返回 NO_PLAN，
        // 调用方回退原路径（重新推理），而不是在这里现编步骤。
        // 聊天里发消息时前台是 MiniPilot 自己，包名门一定拦住 —— 此时先把记录的
        // 应用拉到前台（用户亲口要的就是这个流程），等它就绪后再重放。
        val steps: org.json.JSONArray
        var replayedPlan: A11yPlan? = null
        if (raw == null) {
            if (name.isEmpty()) {
                return NativeOffloadResult(2, "$TOOL seq: missing --steps '<json array>'\n$SEQ_HELP")
            }
            var plan = A11yPlanStore.find(context, name, startPkg)
            if (plan == null) {
                val byGoal = A11yPlanStore.findByGoal(context, name)
                if (byGoal != null && byGoal.appPackage != startPkg) {
                    AppLogger.info(TAG, "seq replay: foreground is $startPkg, launching ${byGoal.appPackage} for goal=\"${name.take(60)}\"")
                    if (launchPackage(byGoal.appPackage) &&
                        waitForForeground(svc, byGoal.appPackage, LAUNCH_WAIT_MS)
                    ) {
                        plan = byGoal
                    } else {
                        AppLogger.info(TAG, "seq replay: ${byGoal.appPackage} did not come to foreground in ${LAUNCH_WAIT_MS}ms")
                    }
                }
            }
            if (plan == null) {
                val body = JSONObject()
                    .put("goal", name)
                    .put("package", startPkg)
                AppLogger.info(TAG, "seq replay: no plan for goal=\"${name.take(60)}\" package=$startPkg")
                return errData(args, "NO_PLAN", "no recorded plan for goal \"$name\" in $startPkg; fall back to the normal path", body)
            }
            replayedPlan = plan
            steps = plan.steps
            AppLogger.info(TAG, "seq replay: hit plan id=${plan.id} goal=\"${name.take(60)}\" package=${plan.appPackage} steps=${steps.length()} successCount=${plan.successCount}")
        } else {
            steps = try {
                org.json.JSONArray(raw)
            } catch (e: Throwable) {
                return err(args, "INVALID_ARGS", "--steps must be a JSON array: ${e.message}")
            }
        }
        val t0 = SystemClock.uptimeMillis()
        val report = org.json.JSONArray()
        // [m-20270102-004] P1-2：两级 stall 判定（重复动作+结果 且 屏幕内容不变）。
        // --stall-warn / --stall-stop 可调；旧参数 --stall-k 作为 --stall-stop 别名。
        val stallWarnAt = (args.getInt("stall-warn") ?: StallTracker.DEFAULT_WARN_AT).coerceIn(1, 20)
        val stallStopAt = (args.getInt("stall-stop")
            ?: args.getInt("stall-k")
            ?: StallTracker.DEFAULT_STOP_AT).coerceIn(stallWarnAt, 40)
        // 豁免：用户明确要求重复/轮询（--repeat-ok 或目标语句里写明），
        // 或后台任务（子 agent / 后台 job）正在进行中。
        val stallExemptReason: String? = when {
            args.hasFlag("repeat-ok") || (name.isNotEmpty() && StallTracker.isRepeatRequested(name)) ->
                "user-repeat-request"
            com.openminis.app.agent.jobs.AgentJobRegistry.list().any { it.isActive } ->
                "background-task-running"
            else -> null
        }
        val tracker = StallTracker(
            warnAt = stallWarnAt,
            stopAt = stallStopAt,
            exempt = stallExemptReason != null,
            exemptReason = stallExemptReason,
        )
        if (stallExemptReason != null) {
            AppLogger.info(TAG, "seq stall detection exempt: reason=$stallExemptReason (warnAt=$stallWarnAt stopAt=$stallStopAt)")
        }
        val stallWarnings = org.json.JSONArray()
        var prevSig: String? = null
        // [m-20270101-001] A flow that starts on a blind screen must report
        // it at step 1 instead of polling empty frames until a timeout.
        // (Skipped for an empty step list: there is nothing to run.)
        if (steps.length() > 0) when (val baseline = screenSig(svc)) {
            is ScreenSig.Blind -> {
                val body = JSONObject()
                    .put("failedStep", 1)
                    .put("failedOp", steps.optJSONObject(0)?.optString("op").orEmpty())
                    .put("reason", "a11y blind zone: foreground ${baseline.packageName} exposes no accessibility nodes")
                    .put("screenText", screenTexts(svc))
                    .put("steps", report)
                    .put("suggestion", "ui screenshot")
                    .put("totalMs", SystemClock.uptimeMillis() - t0)
                A11yScreenHealth.recordBlind(baseline.packageName)
                AppLogger.info(TAG, "seq A11Y_BLIND at step 1: foreground ${baseline.packageName} exposes no nodes")
                return errData(args, "A11Y_BLIND", "step 1: a11y blind zone in ${baseline.packageName.ifBlank { "unknown" }}; use `ui screenshot`", body)
            }
            is ScreenSig.Ok -> prevSig = baseline.hash
            ScreenSig.Unknown -> { /* Transient (no windows yet): judge from the first action step. */ }
        }
        for (i in 0 until steps.length()) {
            val step = steps.optJSONObject(i)
            val op = step?.optString("op").orEmpty()
            val s0 = SystemClock.uptimeMillis()
            val result: Pair<Boolean, String> = if (step == null) {
                Pair(false, "step is not a JSON object")
            } else {
                runSeqStep(svc, op, step)
            }
            val ms = SystemClock.uptimeMillis() - s0
            report.put(JSONObject().put("step", i + 1).put("op", op)
                .put("ok", result.first).put("ms", ms).put("detail", result.second))
            if (!result.first) {
                // [m-20270102-004] P1-2：失败步只进错误计数（errors）并打断重复链，
                // 无变化步数与错误计数各自独立；trace 里两组计数分开显示。
                when (val sig = screenSig(svc)) {
                    is ScreenSig.Ok -> {
                        val changed = prevSig == null || sig.hash != prevSig
                        prevSig = sig.hash
                        tracker.observe(
                            StallTracker.Step(
                                actionHash = StallTracker.hash(seqActionSignature(op, step)),
                                resultHash = StallTracker.hash("fail:" + result.second.take(160)),
                                screenHash = sig.hash,
                                changed = changed,
                                ok = false,
                            ),
                        )
                    }
                    else -> tracker.observe(
                        StallTracker.Step(
                            actionHash = StallTracker.hash(seqActionSignature(op, step)),
                            resultHash = StallTracker.hash("fail:" + result.second.take(160)),
                            screenHash = "",
                            changed = false,
                            ok = false,
                        ),
                    )
                }
                val snap = tracker.snapshot()
                val body = JSONObject()
                    .put("failedStep", i + 1)
                    .put("failedOp", op)
                    .put("reason", result.second)
                    .put("screenText", screenTexts(svc))
                    .put("steps", report)
                    .put("errorCount", snap.errors)
                    .put("repeats", snap.repeats)
                    .put("unchangedStreak", snap.unchangedStreak)
                    .put("totalMs", SystemClock.uptimeMillis() - t0)
                AppLogger.info(
                    TAG,
                    "seq STEP_FAILED at step ${i + 1} ($op): ${result.second.take(120)} | ${tracker.countersLine()}",
                )
                return errData(args, "STEP_FAILED", "step ${i + 1} ($op) failed: ${result.second}", body)
            }
            // [m-20270102-004] P1-2 Stall detection: only action steps feed it.
            // Observation steps (waitText / assertText / assertGone / sleep)
            // neither reset nor advance the counter, so a slow load is never
            // mistaken for a stall.
            if (op in StallTracker.ACTION_OPS) {
                when (val sig = screenSig(svc)) {
                    is ScreenSig.Blind -> {
                        val body = JSONObject()
                            .put("failedStep", i + 1)
                            .put("failedOp", op)
                            .put("reason", "a11y blind zone: foreground ${sig.packageName} exposes no accessibility nodes")
                            .put("screenText", screenTexts(svc))
                            .put("steps", report)
                            .put("suggestion", "ui screenshot")
                            .put("totalMs", SystemClock.uptimeMillis() - t0)
                        A11yScreenHealth.recordBlind(sig.packageName)
                        AppLogger.info(TAG, "seq A11Y_BLIND at step ${i + 1} ($op): foreground ${sig.packageName} exposes no nodes")
                        return errData(args, "A11Y_BLIND", "step ${i + 1} ($op): a11y blind zone in ${sig.packageName.ifBlank { "unknown" }}; use `ui screenshot`", body)
                    }
                    is ScreenSig.Ok -> {
                        val changed = prevSig == null || sig.hash != prevSig
                        prevSig = sig.hash
                        val verdict = tracker.observe(
                            StallTracker.Step(
                                actionHash = StallTracker.hash(seqActionSignature(op, step)),
                                resultHash = StallTracker.hash(seqResultSignature(result)),
                                screenHash = sig.hash,
                                changed = changed,
                                ok = true,
                            ),
                        )
                        when (verdict) {
                            StallTracker.Verdict.OK -> Unit
                            StallTracker.Verdict.WARN -> {
                                // 第 2 次重复：只警告不中断（给换招机会），记进结果。
                                val snap = tracker.snapshot()
                                stallWarnings.put(
                                    JSONObject()
                                        .put("step", i + 1)
                                        .put("op", op)
                                        .put("repeats", snap.repeats)
                                        .put("message", "repeated action with unchanged screen — consider switching tactics"),
                                )
                                AppLogger.info(
                                    TAG,
                                    "seq STALL_WARN at step ${i + 1} ($op): repeated action with unchanged screen | ${tracker.countersLine()}",
                                )
                            }
                            StallTracker.Verdict.STALLED -> {
                                val snap = tracker.snapshot()
                                val body = JSONObject()
                                    .put("failedStep", i + 1)
                                    .put("failedOp", op)
                                    .put("reason", "same action repeated ${snap.repeats} times with unchanged screen (warn at $stallWarnAt, stop at $stallStopAt)")
                                    .put("screenText", screenTexts(svc))
                                    .put("steps", report)
                                    .put("stallWarn", stallWarnAt)
                                    .put("stallStop", stallStopAt)
                                    .put("stallK", stallStopAt)
                                    .put("repeats", snap.repeats)
                                    .put("unchangedStreak", snap.unchangedStreak)
                                    .put("errorCount", snap.errors)
                                    .put("warnings", snap.warnings)
                                    .put("stallWarnings", stallWarnings)
                                    .put("nodeCount", sig.nodeCount)
                                    .put("totalMs", SystemClock.uptimeMillis() - t0)
                                A11yScreenHealth.recordStalled(
                                    svc.foregroundPackage().first.orEmpty().ifBlank { startPkg },
                                )
                                AppLogger.info(
                                    TAG,
                                    "seq STALLED at step ${i + 1} ($op): same action repeated ${snap.repeats} times with unchanged screen | ${tracker.countersLine()}",
                                )
                                return errData(args, "STALLED", "step ${i + 1} ($op): stalled — same action repeated ${snap.repeats} times with unchanged screen", body)
                            }
                        }
                    }
                    ScreenSig.Unknown -> {
                        // Cannot observe: repeat judgement needs a screen hash, so skip
                        // repeats for this step but keep counting unchanged steps.
                        tracker.observe(
                            StallTracker.Step(
                                actionHash = StallTracker.hash(seqActionSignature(op, step)),
                                resultHash = StallTracker.hash(seqResultSignature(result)),
                                screenHash = "",
                                changed = prevSig == null,
                                ok = true,
                                screenKnown = false,
                            ),
                        )
                    }
                }
            }
        }
        val totalMs = SystemClock.uptimeMillis() - t0
        // [m-20270102-003] P0-1 R2: 整条 seq 成功 → 这个包名的屏幕恢复健康。
        A11yScreenHealth.recordHealthy(
            replayedPlan?.appPackage?.takeIf { it.isNotBlank() }
                ?: svc.foregroundPackage().first.orEmpty().ifBlank { startPkg },
        )
        // [m-20270101-003] A1: --name + --record 且本次成功执行 → 落一条记录。
        // 只在成功后记录；失败的运行不沉淀（失败的步骤序列不能当模板）。
        // 重放成功只刷新使用计数，不改模板。
        if (replayedPlan != null) {
            A11yPlanStore.markUsed(context, replayedPlan, totalMs)
        } else if (name.isNotEmpty() && wantRecord) {
            val endSig = screenSig(svc)
            val fingerprint = (endSig as? ScreenSig.Ok)?.hash
            A11yPlanStore.record(context, name, startPkg, steps, fingerprint, totalMs)
        }
        val done = JSONObject()
            .put("stepCount", steps.length())
            .put("steps", report)
            .put("totalMs", totalMs)
            .put("replayed", replayedPlan != null)
            .put("planId", replayedPlan?.id ?: JSONObject.NULL)
            .put("goal", if (name.isNotEmpty()) name else JSONObject.NULL)
        if (stallWarnings.length() > 0) done.put("stallWarnings", stallWarnings)
        val snap = tracker.snapshot()
        if (snap.repeats > 0 || snap.unchangedStreak > 0 || snap.errors > 0 || snap.warnings > 0) {
            done.put(
                "stallCounters",
                JSONObject()
                    .put("repeats", snap.repeats)
                    .put("unchangedStreak", snap.unchangedStreak)
                    .put("errors", snap.errors)
                    .put("warnings", snap.warnings),
            )
        }
        if (stallExemptReason != null) done.put("stallExempt", stallExemptReason)
        return ok(args, done)
    }

    /** [m-20270102-004] P1-2：一次动作步骤的规范化签名（op + 参数，决定「是不是同一个动作」）。 */
    private fun seqActionSignature(op: String, step: JSONObject?): String = buildString {
        append(op)
        if (step != null) {
            for (key in listOf("text", "fingerprint", "node", "contains", "append", "ordinal", "via")) {
                if (step.has(key)) append('|').append(key).append('=').append(step.opt(key).toString())
            }
        }
    }

    /**
     * [m-20270102-004] P1-2：一步动作的结果签名（成败 + 结果详情，去掉 settleMs
     * 这类每次都不同的耗时字段）。两个签名都相同的连续步骤才算「重复动作」。
     */
    private fun seqResultSignature(result: Pair<Boolean, String>): String {
        val raw = result.second
        val normalized = runCatching {
            val o = JSONObject(raw)
            o.optJSONObject("data")?.remove("settleMs")
            o.toString()
        }.getOrDefault(raw)
        return (if (result.first) "ok:" else "fail:") + normalized.take(400)
    }

    private fun runSeqStep(svc: MinisAccessibilityService, op: String, step: JSONObject): Pair<Boolean, String> {
        return try {
            when (op) {
                "waitText" -> {
                    val text = step.optString("text")
                    val timeout = step.optLong("timeout", 10_000L).coerceIn(100L, 60_000L)
                    val deadline = SystemClock.uptimeMillis() + timeout
                    var found = textPresent(svc, text)
                    while (!found && SystemClock.uptimeMillis() < deadline) {
                        Thread.sleep(200L)
                        found = textPresent(svc, text)
                    }
                    if (found) Pair(true, "found \"$text\"")
                    else Pair(false, "timed out after ${timeout}ms waiting for \"$text\"")
                }
                "assertText" -> {
                    val text = step.optString("text")
                    if (textPresent(svc, text)) Pair(true, "contains \"$text\"")
                    else Pair(false, "text \"$text\" not on screen")
                }
                // [T-android-a11y-fingerprint] The opposite of assertText: the
                // step succeeds only when the text is gone. A tap that opened
                // a dialog is not proven by "something changed" — the dialog
                // title has to have disappeared.
                "assertGone" -> {
                    val text = step.optString("text")
                    if (!textPresent(svc, text)) Pair(true, "\"$text\" is gone")
                    else Pair(false, "text \"$text\" is still on screen")
                }
                "tapText" -> {
                    val argv = mutableListOf("tap", "text", step.optString("text"))
                    if (step.optBoolean("contains")) argv += "--contains"
                    if (step.has("ordinal")) argv += listOf("--ordinal", step.optString("ordinal"))
                    val r = tapText(OffloadArgs(argv, setOf("contains")))
                    Pair(r.exitCode == 0, outputDetail(r))
                }
                // [T-android-a11y-fingerprint] Tap by the content fingerprint
                // a previous dump reported, so the step cannot land on a
                // recycled row.
                "tapFingerprint" -> {
                    val argv = mutableListOf("tap", "fingerprint", step.optString("fingerprint"))
                    if (step.has("ordinal")) argv += listOf("--ordinal", step.optString("ordinal"))
                    val r = tapFingerprint(OffloadArgs(argv, emptySet()))
                    Pair(r.exitCode == 0, outputDetail(r))
                }
                "inputText" -> {
                    val argv = mutableListOf("input", "text", step.optString("text"))
                    if (step.has("node")) argv += listOf("--node", step.optString("node"))
                    if (step.optBoolean("append")) argv += "--append"
                    if (step.has("via")) argv += listOf("--via", step.optString("via"))
                    val r = inputText(OffloadArgs(argv, setOf("append")))
                    Pair(r.exitCode == 0, outputDetail(r))
                }
                "sleep" -> {
                    Thread.sleep(step.optLong("ms", 0L).coerceIn(0L, 10_000L))
                    Pair(true, "slept")
                }
                else -> Pair(false, "unknown op '$op' (use waitText|assertText|assertGone|tapText|tapFingerprint|inputText|sleep)")
            }
        } catch (e: NotRunning) {
            throw e
        } catch (e: Throwable) {
            Pair(false, "${e.javaClass.simpleName}: ${e.message ?: ""}")
        }
    }

    private fun outputDetail(r: NativeOffloadResult): String = r.output.trim().take(300)

    private fun textPresent(svc: MinisAccessibilityService, text: String): Boolean {
        val matches = ArrayList<AccessibilityNodeInfo>()
        for (root in svc.rootNodes()) findByTextOrDesc(root, text, contains = true, 30, 0, matches)
        return matches.isNotEmpty()
    }

    private fun screenTexts(svc: MinisAccessibilityService): org.json.JSONArray {
        val out = mutableListOf<String>()
        for (root in svc.rootNodes()) collectTexts(root, out, 0)
        return org.json.JSONArray(out.distinct().take(40))
    }

    private fun collectTexts(node: AccessibilityNodeInfo?, out: MutableList<String>, depth: Int) {
        if (node == null || depth > 30 || out.size > 200) return
        val t = if (node.isPassword) null else node.text?.toString()
        if (!t.isNullOrBlank()) out += t.take(120)
        for (i in 0 until node.childCount) collectTexts(node.getChild(i), out, depth + 1)
    }

    /**
     * [m-20270101-001] What one screen-signature observation says.
     *
     * Ok: the screen exposed nodes; the hash covers the sorted text set plus
     * the sorted fingerprint set (sha1), so any content change moves it.
     * Blind: windows exist but no visible node — a self-drawn surface that
     * accessibility cannot see (e.g. WeChat Channels comments). Must never
     * be mistaken for "empty screen" or for "no change".
     * Unknown: no windows at all (transient — activity starting, screen
     * off). Callers skip stall observation for Unknown instead of judging it.
     */
    private sealed interface ScreenSig {
        data class Ok(val hash: String, val nodeCount: Int) : ScreenSig
        data class Blind(val packageName: String, val windowCount: Int) : ScreenSig
        data object Unknown : ScreenSig
    }

    private fun screenSig(svc: MinisAccessibilityService): ScreenSig {
        // A stale node can throw mid-walk (displayName / getChild / bounds);
        // a failed signature degrades to Unknown instead of turning the
        // whole seq/dump call into INTERNAL.
        return try {
            screenSigUnsafe(svc)
        } catch (_: Throwable) {
            ScreenSig.Unknown
        }
    }

    private fun screenSigUnsafe(svc: MinisAccessibilityService): ScreenSig {
        val roots = svc.rootNodes()
        if (roots.isEmpty()) return ScreenSig.Unknown
        val texts = sortedSetOf<String>()
        val fps = sortedSetOf<String>()
        val remaining = intArrayOf(SIG_NODE_CAP)
        var nodes = 0
        for (root in roots) nodes += collectSig(root, 0, texts, fps, remaining)
        if (nodes == 0) {
            val (pkg, _) = svc.foregroundPackage()
            return ScreenSig.Blind(pkg ?: "", roots.size)
        }
        val digest = MessageDigest.getInstance("SHA-1")
        val joined = (texts + fps).joinToString("\n")
        val hash = digest.digest(joined.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        return ScreenSig.Ok(hash, nodes)
    }

    /**
     * Walks one root collecting the visible texts and node fingerprints
     * that make up a screen signature. Mirrors [walkNode]'s visibility rule
     * (invisible parents can still have visible children) and stops after
     * [SIG_NODE_CAP] nodes so a huge tree cannot stall the caller.
     * Returns the number of visible nodes counted.
     */
    private fun collectSig(
        node: AccessibilityNodeInfo?,
        depth: Int,
        texts: MutableSet<String>,
        fps: MutableSet<String>,
        remaining: IntArray,
    ): Int {
        if (node == null || depth > SIG_MAX_DEPTH || remaining[0] <= 0) return 0
        var count = 0
        if (node.isVisibleToUser) {
            remaining[0]--
            count = 1
            val name = displayName(node)
            if (name.isNotBlank()) texts += name.take(120)
            try {
                val fp = A11yGrounding.fingerprint(snapOf(node, name))
                fps += fp
                // [m-20270101-001] State-only changes must move the
                // signature too: a CheckBox/Switch flips isChecked without
                // changing any text, and a password field never exposes its
                // content — only its length (same rule as A11yLabels).
                if (node.isCheckable || node.isSelected) {
                    fps += "state:$fp:c=${node.isChecked}:s=${node.isSelected}"
                }
                if (node.isPassword) {
                    fps += "pwlen:$fp:${node.text?.length ?: 0}"
                }
            } catch (_: Throwable) {
                // A node that cannot be fingerprinted still counts as present.
            }
        }
        for (i in 0 until node.childCount) {
            if (remaining[0] <= 0) break
            count += collectSig(node.getChild(i), depth + 1, texts, fps, remaining)
        }
        return count
    }

    private fun inputKey(args: OffloadArgs): NativeOffloadResult {
        val svc = svcOrThrow()
        val keyName = args.positional.getOrNull(2)
            ?: return NativeOffloadResult(2, "$TOOL input key: missing <keycode>\n")
        val action = when (keyName.uppercase()) {
            "BACK" -> AccessibilityService.GLOBAL_ACTION_BACK
            "HOME" -> AccessibilityService.GLOBAL_ACTION_HOME
            "RECENTS" -> AccessibilityService.GLOBAL_ACTION_RECENTS
            "NOTIFICATIONS" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            else -> return err(args, "INVALID_ARGS",
                "key '$keyName' not supported via accessibility (try BACK/HOME/RECENTS/NOTIFICATIONS; " +
                    "for ENTER/DPAD use shizuku-cli `input keyevent`)")
        }
        val before = probeBefore(svc, args)
        if (!svc.performGlobalAction(action)) {
            return err(args, "ACTION_FAILED", "performGlobalAction($keyName) returned false")
        }
        return ok(args, finishAction(
            svc, args, "input.key", before,
            JSONObject().put("key", keyName.uppercase()).put("via", "global"),
        ))
    }

    private fun resolveTargetEditable(svc: MinisAccessibilityService, args: OffloadArgs): AccessibilityNodeInfo? {
        args.get("node")?.let { id -> return svc.nodeRegistry.get(id) }
        for (root in svc.rootNodes()) {
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focused != null && focused.isEditable) return focused
        }
        // 华为快应用里的输入框常常不报 FOCUS_INPUT（EditText 被容器包了一层），
        // 于是 input text 一律 ACTION_SET_TEXT failed。退回"树里唯一的可编辑节点"，
        // 与流程驱动 writeText(target=null) 用的是同一条规则。
        // 这条退路在契约降级观察时是刚需：没有它，只能看不能动。
        val editables = mutableListOf<AccessibilityNodeInfo>()
        for (root in svc.rootNodes()) collectEditable(root, editables, 0)
        return editables.singleOrNull()
    }

    private fun collectEditable(
        node: AccessibilityNodeInfo,
        out: MutableList<AccessibilityNodeInfo>,
        depth: Int,
    ) {
        if (depth > MAX_EDITABLE_DEPTH || out.size > 1) return
        if (node.isEditable && node.isVisibleToUser) {
            out += node
            return
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectEditable(child, out, depth + 1)
        }
    }

    // ── scroll ───────────────────────────────────────────────────────────

    private fun scrollSub(args: OffloadArgs): NativeOffloadResult {
        return when (args.positional.getOrNull(1)) {
            null      -> NativeOffloadResult(2, SCROLL_HELP)
            "node"    -> scrollNode(args)
            "xy"      -> scrollXY(args)
            "to-text" -> scrollToText(args)
            else      -> NativeOffloadResult(2, "$TOOL scroll: unknown action\n$SCROLL_HELP")
        }
    }

    private fun scrollNode(args: OffloadArgs): NativeOffloadResult {
        val svc = svcOrThrow()
        val nodeId = args.positional.getOrNull(2)
            ?: return NativeOffloadResult(2, "$TOOL scroll node: missing <nodeId>\n")
        val n = svc.nodeRegistry.get(nodeId)
            ?: return err(args, "NODE_NOT_FOUND", "no live node with id=$nodeId")
        val direction = args.get("direction") ?: "down"
        val times = args.getInt("times") ?: 1
        val action = when (direction) {
            "down", "right" -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            "up", "left"    -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            else -> return err(args, "INVALID_ARGS", "--direction must be up|down|left|right")
        }
        // A list row is usually the node the model has an id for, but the
        // scrollable RecyclerView is its ancestor. Try the row first (cheap),
        // then the nearest scrollable ancestor/descendant.
        val scrollable = when {
            n.isScrollable -> n
            else -> scrollableAncestor(n) ?: firstScrollable(n, 20, 0) ?: n
        }
        val before = probeBefore(svc, args)
        val target = targetJson(scrollable)
        var done = 0
        repeat(times) { if (scrollable.performAction(action)) done++ }
        var via = if (scrollable === n) "node" else "scrollable"
        if (done == 0) {
            // The node refused ACTION_SCROLL (common for custom lists). A
            // gesture over its bounds is the reliable fallback.
            val r = Rect(); scrollable.getBoundsInScreen(r)
            val distance = (r.height() / 3).coerceIn(200, 600)
            if (dispatchScrollGesture(svc, r.centerX(), r.centerY(), direction, distance, 300L)) {
                done = 1
                via = "coordinate"
            }
        }
        val data = JSONObject()
            .put("scrolled", done)
            .put("direction", direction)
            .put("via", via)
            .put("target", target)
        if (done == 0) data.put("note", "no scroll action accepted; try scroll xy with explicit coordinates")
        return ok(args, finishAction(svc, args, "scroll.node", before, data, target))
    }

    private fun scrollableAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var cur = try { node.parent } catch (_: Throwable) { null }
        var depth = 0
        while (cur != null && depth < 20) {
            if (cur.isScrollable) return cur
            cur = try { cur.parent } catch (_: Throwable) { null }
            depth++
        }
        return null
    }

    private fun dispatchScrollGesture(
        svc: MinisAccessibilityService,
        x: Int, y: Int, direction: String, distance: Int, duration: Long,
    ): Boolean {
        val (dx, dy) = when (direction) {
            "down"  -> 0 to -distance
            "up"    -> 0 to distance
            "left"  -> distance to 0
            "right" -> -distance to 0
            else -> return false
        }
        val path = Path().apply {
            moveTo(x.toFloat(), y.toFloat())
            lineTo((x + dx).toFloat(), (y + dy).toFloat())
        }
        return svc.dispatchSimpleGesture(path, 0L, duration)
    }

    private fun scrollXY(args: OffloadArgs): NativeOffloadResult {
        val svc = svcOrThrow()
        val x = args.positional.getOrNull(2)?.toIntOrNull()
            ?: return NativeOffloadResult(2, "$TOOL scroll xy: missing <x>\n")
        val y = args.positional.getOrNull(3)?.toIntOrNull()
            ?: return NativeOffloadResult(2, "$TOOL scroll xy: missing <y>\n")
        val direction = args.get("direction") ?: "down"
        val distance = args.getInt("distance") ?: 500
        val duration = args.getLong("duration") ?: 300L
        val (dx, dy) = when (direction) {
            "down"  -> 0 to -distance
            "up"    -> 0 to distance
            "left"  -> distance to 0
            "right" -> -distance to 0
            else -> return err(args, "INVALID_ARGS", "--direction must be up|down|left|right")
        }
        val before = probeBefore(svc, args)
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()); lineTo((x + dx).toFloat(), (y + dy).toFloat()) }
        if (!svc.dispatchSimpleGesture(path, 0L, duration)) {
            return err(args, "GESTURE_FAILED", "scroll gesture cancelled")
        }
        return ok(args, finishAction(
            svc, args, "scroll.xy", before,
            JSONObject().put("direction", direction).put("distance", distance).put("via", "coordinate"),
        ))
    }

    private fun scrollToText(args: OffloadArgs): NativeOffloadResult {
        val svc = svcOrThrow()
        val text = args.positional.getOrNull(2)
            ?: return NativeOffloadResult(2, "$TOOL scroll to-text: missing <text>\n")
        val maxScrolls = args.getInt("max-scrolls") ?: 10
        val direction = args.get("direction") ?: "down"
        val containerId = args.get("container")
        val container: AccessibilityNodeInfo? = containerId?.let { svc.nodeRegistry.get(it) }
        val action = when (direction) {
            "down", "right" -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            "up", "left"    -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            else -> return err(args, "INVALID_ARGS", "--direction must be up|down|left|right")
        }
        val before = probeBefore(svc, args)
        repeat(maxScrolls) {
            val matches = ArrayList<AccessibilityNodeInfo>()
            for (root in svc.rootNodes()) findByTextOrDesc(root, text, contains = true, 30, 0, matches)
            val hit = preferForeground(svc, matches).firstOrNull()
            if (hit != null) {
                val target = targetJson(hit)
                return ok(args, finishAction(
                    svc, args, "scroll.to-text", before,
                    JSONObject().put("found", true)
                        .put("node", nodeToJson(svc.nodeRegistry, hit, 0, compact = true))
                        .put("target", target),
                    target,
                ))
            }
            val scrolled = container?.performAction(action) ?: run {
                var any = false
                for (root in svc.rootNodes()) {
                    val s = firstScrollable(root, 30, 0)
                    if (s != null) { any = s.performAction(action); break }
                }
                any
            }
            if (!scrolled) {
                return ok(args, finishAction(
                    svc, args, "scroll.to-text", before,
                    JSONObject().put("found", false).put("reason", "scroll_action_rejected"),
                ))
            }
            Thread.sleep(400)
        }
        return ok(args, finishAction(
            svc, args, "scroll.to-text", before,
            JSONObject().put("found", false).put("exhausted", true),
        ))
    }

    private fun firstScrollable(node: AccessibilityNodeInfo?, maxDepth: Int, depth: Int): AccessibilityNodeInfo? {
        if (node == null || depth > maxDepth) return null
        if (node.isScrollable) return node
        for (i in 0 until node.childCount) firstScrollable(node.getChild(i), maxDepth, depth + 1)?.let { return it }
        return null
    }

    // ── gesture ──────────────────────────────────────────────────────────

    private fun gestureSub(args: OffloadArgs): NativeOffloadResult {
        return when (args.positional.getOrNull(1)) {
            null    -> NativeOffloadResult(2, GESTURE_HELP)
            "swipe" -> gestureSwipe(args)
            "pinch" -> gesturePinch(args)
            "path"  -> gesturePath(args)
            else    -> NativeOffloadResult(2, "$TOOL gesture: unknown action\n$GESTURE_HELP")
        }
    }

    private fun gestureSwipe(args: OffloadArgs): NativeOffloadResult {
        val svc = svcOrThrow()
        val x1 = args.positional.getOrNull(2)?.toIntOrNull() ?: return NativeOffloadResult(2, "$TOOL gesture swipe: missing <x1>\n")
        val y1 = args.positional.getOrNull(3)?.toIntOrNull() ?: return NativeOffloadResult(2, "$TOOL gesture swipe: missing <y1>\n")
        val x2 = args.positional.getOrNull(4)?.toIntOrNull() ?: return NativeOffloadResult(2, "$TOOL gesture swipe: missing <x2>\n")
        val y2 = args.positional.getOrNull(5)?.toIntOrNull() ?: return NativeOffloadResult(2, "$TOOL gesture swipe: missing <y2>\n")
        val duration = args.getLong("duration") ?: 300L
        val before = probeBefore(svc, args)
        val path = Path().apply { moveTo(x1.toFloat(), y1.toFloat()); lineTo(x2.toFloat(), y2.toFloat()) }
        if (!svc.dispatchSimpleGesture(path, 0L, duration)) {
            return err(args, "GESTURE_FAILED", "swipe cancelled")
        }
        return ok(args, finishAction(
            svc, args, "gesture.swipe", before,
            JSONObject().put("from", JSONArray().put(x1).put(y1))
                .put("to", JSONArray().put(x2).put(y2))
                .put("via", "coordinate"),
        ))
    }

    private fun gesturePinch(args: OffloadArgs): NativeOffloadResult {
        val svc = svcOrThrow()
        val cx = args.positional.getOrNull(2)?.toFloatOrNull() ?: return NativeOffloadResult(2, "$TOOL gesture pinch: missing <cx>\n")
        val cy = args.positional.getOrNull(3)?.toFloatOrNull() ?: return NativeOffloadResult(2, "$TOOL gesture pinch: missing <cy>\n")
        val scale = args.getDouble("scale")?.toFloat() ?: 0.5f
        val duration = args.getLong("duration") ?: 300L
        val before = probeBefore(svc, args)
        if (!svc.dispatchPinch(cx, cy, scale, duration)) {
            return err(args, "GESTURE_FAILED", "pinch cancelled")
        }
        return ok(args, finishAction(
            svc, args, "gesture.pinch", before,
            JSONObject().put("center", JSONArray().put(cx).put(cy))
                .put("scale", scale)
                .put("via", "coordinate"),
        ))
    }

    private fun gesturePath(args: OffloadArgs): NativeOffloadResult {
        val svc = svcOrThrow()
        val pointsStr = args.positional.getOrNull(2)
            ?: return NativeOffloadResult(2, "$TOOL gesture path: missing <points>\n")
        val pts = pointsStr.split(":").map {
            val xy = it.split(","); if (xy.size != 2) return err(args, "INVALID_ARGS", "bad points: $it")
            xy[0].toFloat() to xy[1].toFloat()
        }
        if (pts.size < 2) return err(args, "INVALID_ARGS", "need >= 2 points")
        val path = Path().apply {
            moveTo(pts[0].first, pts[0].second)
            for (i in 1 until pts.size) lineTo(pts[i].first, pts[i].second)
        }
        val duration = args.getLong("duration") ?: (pts.size * 100L)
        val before = probeBefore(svc, args)
        if (!svc.dispatchSimpleGesture(path, 0L, duration)) {
            return err(args, "GESTURE_FAILED", "path cancelled")
        }
        return ok(args, finishAction(
            svc, args, "gesture.path", before,
            JSONObject().put("points", pts.size).put("via", "coordinate"),
        ))
    }

    // ── wait ─────────────────────────────────────────────────────────────

    private fun waitSub(args: OffloadArgs): NativeOffloadResult {
        return when (args.positional.getOrNull(1)) {
            null         -> NativeOffloadResult(2, WAIT_HELP)
            "appear"     -> waitAppear(args, present = true)
            "disappear"  -> waitAppear(args, present = false)
            "stable"     -> waitStable(args)
            "activity"   -> waitActivity(args)
            else         -> NativeOffloadResult(2, "$TOOL wait: unknown action\n$WAIT_HELP")
        }
    }

    private fun waitAppear(args: OffloadArgs, present: Boolean): NativeOffloadResult {
        val svc = svcOrThrow()
        val timeout = args.getLong("timeout") ?: 10_000L
        val deadline = System.currentTimeMillis() + timeout
        val targetText = args.get("text") ?: args.get("text-contains")
        val containsOnly = args.get("text-contains") != null
        val targetId = args.get("id")
        val targetClass = args.get("class")
        while (System.currentTimeMillis() < deadline) {
            val matches = ArrayList<AccessibilityNodeInfo>()
            for (root in svc.rootNodes()) {
                if (targetText != null) findByTextOrDesc(root, targetText, contains = containsOnly, 30, 0, matches)
                if (targetId != null) findByResourceId(root, targetId, 30, 0, matches)
                if (targetClass != null) findByClassName(root, targetClass, 30, 0, matches)
            }
            val preferred = preferForeground(svc, matches)
            val found = preferred.isNotEmpty()
            if (found == present) {
                return if (present) ok(args, JSONObject().put("found", true)
                    .put("node", nodeToJson(svc.nodeRegistry, preferred.first(), 0, compact = true)))
                else ok(args, JSONObject().put("disappeared", true))
            }
            Thread.sleep(200)
        }
        return ok(args, JSONObject().put("found", false).put("timedOut", true))
    }

    private fun findByClassName(node: AccessibilityNodeInfo?, cls: String, maxDepth: Int, depth: Int, out: MutableList<AccessibilityNodeInfo>) {
        if (node == null || depth > maxDepth) return
        if (node.className?.toString() == cls) out.add(node)
        for (i in 0 until node.childCount) findByClassName(node.getChild(i), cls, maxDepth, depth + 1, out)
    }

    private fun waitStable(args: OffloadArgs): NativeOffloadResult {
        val svc = svcOrThrow()
        val interval = args.getLong("interval") ?: 200L
        val stableDuration = args.getLong("duration") ?: 500L
        val timeout = args.getLong("timeout") ?: 8000L
        val start = System.currentTimeMillis()
        val deadline = start + timeout
        var lastSig = treeSignature(svc)
        var stableSince = System.currentTimeMillis()
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(interval)
            val sig = treeSignature(svc)
            if (sig != lastSig) { lastSig = sig; stableSince = System.currentTimeMillis() }
            else if (System.currentTimeMillis() - stableSince >= stableDuration) {
                return ok(args, JSONObject().put("stable", true).put("waitedMs", System.currentTimeMillis() - start))
            }
        }
        return ok(args, JSONObject().put("stable", false).put("timedOut", true))
    }

    private fun treeSignature(svc: MinisAccessibilityService): Int {
        var h = 0
        for (root in svc.rootNodes()) {
            h = h * 31 + (root.text?.hashCode() ?: 0)
            h = h * 31 + root.childCount
            h = h * 31 + root.windowId
        }
        val (pkg, cls) = svc.foregroundPackage()
        h = h * 31 + (pkg?.hashCode() ?: 0)
        h = h * 31 + (cls?.hashCode() ?: 0)
        return h
    }

    private fun waitActivity(args: OffloadArgs): NativeOffloadResult {
        val svc = svcOrThrow()
        val timeout = args.getLong("timeout") ?: 10_000L
        val pkg = args.get("package")
        val act = args.get("activity")
        val deadline = System.currentTimeMillis() + timeout
        while (System.currentTimeMillis() < deadline) {
            val (p, c) = svc.foregroundPackage()
            val pkgOk = pkg == null || p == pkg
            val actOk = act == null || c == act || (act.startsWith(".") && (c?.endsWith(act) == true))
            if (pkgOk && actOk) return ok(args, JSONObject().put("packageName", p ?: "").put("activityName", c ?: ""))
            Thread.sleep(200)
        }
        return ok(args, JSONObject().put("timedOut", true))
    }

    // ── event / notify / dialog ──────────────────────────────────────────

    private fun eventSub(args: OffloadArgs): NativeOffloadResult {
        return when (args.positional.getOrNull(1)) {
            null    -> NativeOffloadResult(2, EVENT_HELP)
            "watch" -> eventWatch(args, once = false)
            "once"  -> eventWatch(args, once = true)
            else    -> NativeOffloadResult(2, "$TOOL event: unknown action\n$EVENT_HELP")
        }
    }

    private fun eventWatch(args: OffloadArgs, once: Boolean): NativeOffloadResult {
        val svc = svcOrThrow()
        val duration = if (once) (args.getLong("timeout") ?: 30_000L)
                       else (args.getLong("duration") ?: 30_000L)
        val typeFilter = args.get("type")?.split(",")?.map(String::trim)?.toSet()
        val pkgFilter = args.get("package")
        val textContains = args.get("text-contains")
        val sb = StringBuilder()
        val deadline = System.currentTimeMillis() + duration.coerceAtMost(120_000L)
        val collected = java.util.concurrent.ConcurrentLinkedQueue<MinisAccessibilityService.RecordedEvent>()
        val listener: (MinisAccessibilityService.RecordedEvent) -> Unit = { collected.offer(it) }
        svc.addEventListener(listener)
        try {
            while (System.currentTimeMillis() < deadline) {
                while (true) {
                    val ev = collected.poll() ?: break
                    val typeName = ev.type.lowercase().removePrefix("typeview").removePrefix("type")
                    if (typeFilter != null && typeFilter.none { typeName.contains(it.lowercase()) }) continue
                    if (pkgFilter != null && ev.packageName != pkgFilter) continue
                    if (textContains != null && (ev.text?.contains(textContains) != true)) continue
                    val obj = JSONObject()
                        .put("type", typeName)
                        .put("packageName", ev.packageName ?: "")
                        .put("className", ev.className ?: "")
                        .put("text", ev.text ?: "")
                        .put("timestamp", ev.timestamp)
                    sb.append(obj.toString()).append('\n')
                    if (once) return NativeOffloadResult(0, sb.toString())
                }
                Thread.sleep(50)
            }
        } finally {
            svc.removeEventListener(listener)
        }
        return NativeOffloadResult(0, sb.toString())
    }

    private fun notifySub(args: OffloadArgs): NativeOffloadResult {
        val sub = args.positional.getOrNull(1)
        if (sub != "watch" && sub != "once") {
            return NativeOffloadResult(2, "$TOOL notify: unknown action\n$NOTIFY_HELP")
        }
        // Reuse eventWatch with forced type filter.
        val newArgv = mutableListOf("event", sub)
        args.get("package")?.let { newArgv += listOf("--package", it) }
        args.get("text-contains")?.let { newArgv += listOf("--text-contains", it) }
        args.get("duration")?.let { newArgv += listOf("--duration", it) }
        args.get("timeout")?.let { newArgv += listOf("--timeout", it) }
        newArgv += listOf("--type", "notification_state_changed")
        if (args.hasFlag("compact")) newArgv += "--compact"
        return eventWatch(OffloadArgs(newArgv), once = sub == "once")
    }

    private fun dialogSub(args: OffloadArgs): NativeOffloadResult {
        return when (args.positional.getOrNull(1)) {
            null      -> NativeOffloadResult(2, DIALOG_HELP)
            "detect"  -> dialogDetect(args)
            "dismiss" -> dialogDismiss(args)
            "watch"   -> err(args, "NOT_IMPLEMENTED", "dialog watch: not implemented in v1; poll `dialog detect` instead")
            else      -> NativeOffloadResult(2, "$TOOL dialog: unknown action\n$DIALOG_HELP")
        }
    }

    private fun dialogDetect(args: OffloadArgs): NativeOffloadResult {
        val svc = svcOrThrow()
        var dialog: AccessibilityNodeInfo? = null
        for (root in svc.rootNodes()) {
            dialog = findFirstByClassNameContains(root, "Dialog", 30, 0)
            if (dialog != null) break
        }
        if (dialog == null) return ok(args, JSONObject().put("hasDialog", false))
        val buttons = JSONArray()
        collectClickableTexts(dialog, 10, 0, buttons, svc.nodeRegistry)
        val msg = StringBuilder()
        collectText(dialog, 5, 0, msg)
        return ok(args, JSONObject()
            .put("hasDialog", true)
            .put("type", "app_dialog")
            .put("title", "")
            .put("message", msg.toString().trim())
            .put("buttons", buttons))
    }

    private fun findFirstByClassNameContains(node: AccessibilityNodeInfo?, frag: String, maxDepth: Int, depth: Int): AccessibilityNodeInfo? {
        if (node == null || depth > maxDepth) return null
        if (node.className?.toString()?.contains(frag) == true) return node
        for (i in 0 until node.childCount) findFirstByClassNameContains(node.getChild(i), frag, maxDepth, depth + 1)?.let { return it }
        return null
    }

    private fun collectClickableTexts(node: AccessibilityNodeInfo?, maxDepth: Int, depth: Int, out: JSONArray, registry: NodeRegistry) {
        if (node == null || depth > maxDepth) return
        val t = if (node.isPassword) null else node.text?.toString()
        if (node.isClickable && !t.isNullOrEmpty()) {
            out.put(JSONObject().put("text", t).put("nodeId", registry.put(node)))
        }
        for (i in 0 until node.childCount) collectClickableTexts(node.getChild(i), maxDepth, depth + 1, out, registry)
    }

    private fun collectText(node: AccessibilityNodeInfo?, maxDepth: Int, depth: Int, out: StringBuilder) {
        if (node == null || depth > maxDepth) return
        if (!node.isPassword) {
            node.text?.toString()?.takeIf { it.isNotBlank() }?.let { out.append(it).append(' ') }
        }
        for (i in 0 until node.childCount) collectText(node.getChild(i), maxDepth, depth + 1, out)
    }

    private fun dialogDismiss(args: OffloadArgs): NativeOffloadResult {
        val svc = svcOrThrow()
        val confirm = args.hasFlag("confirm")
        val deny = args.hasFlag("deny")
        val explicit = args.get("button")
        val candidates = when {
            explicit != null -> listOf(explicit)
            confirm -> listOf("确认", "确定", "允许", "好", "是", "OK", "Allow", "Confirm", "Yes")
            deny    -> listOf("拒绝", "取消", "否", "不允许", "Cancel", "Deny", "No")
            else    -> listOf("取消", "关闭", "否", "Cancel", "Close")
        }
        val before = probeBefore(svc, args)
        for (label in candidates) {
            val matches = ArrayList<AccessibilityNodeInfo>()
            for (root in svc.rootNodes()) findByTextOrDesc(root, label, contains = false, 30, 0, matches)
            val preferred = preferForeground(svc, matches)
            val btn = preferred.firstOrNull { it.isClickable } ?: preferred.firstOrNull()
            if (btn != null) {
                val target = targetJson(btn)
                val (clicked, via) = performTapOnNode(svc, btn, args)
                if (clicked) {
                    return ok(args, finishAction(
                        svc, args, "dialog.dismiss", before,
                        JSONObject().put("dismissed", true).put("button", label)
                            .put("via", via).put("target", target),
                        target,
                    ))
                }
            }
        }
        return err(args, "NODE_NOT_FOUND", "no matching dismiss button found (looked for: ${candidates.joinToString()})")
    }

    // ── extract ──────────────────────────────────────────────────────────

    private fun extractSub(args: OffloadArgs): NativeOffloadResult {
        return when (args.positional.getOrNull(1)) {
            null    -> NativeOffloadResult(2, EXTRACT_HELP)
            "text"  -> extractText(args)
            "list"  -> extractList(args)
            "table" -> err(args, "NOT_IMPLEMENTED", "extract table: not implemented in v1")
            "form"  -> extractForm(args)
            else    -> NativeOffloadResult(2, "$TOOL extract: unknown action\n$EXTRACT_HELP")
        }
    }

    private fun extractText(args: OffloadArgs): NativeOffloadResult {
        val svc = svcOrThrow()
        val nodeId = args.get("node")
        val sep = args.get("separator") ?: "\n"
        val roots = if (nodeId != null) listOfNotNull(svc.nodeRegistry.get(nodeId)) else svc.rootNodes()
        if (roots.isEmpty()) return err(args, "NODE_NOT_FOUND", "no roots / node=$nodeId")
        val arr = JSONArray()
        val sb = StringBuilder()
        for (root in roots) collectVisibleText(root, 50, 0, arr, sb, sep)
        return if (args.get("format") == "json")
            ok(args, JSONObject().put("count", arr.length()).put("data", arr))
        else NativeOffloadResult(0, sb.toString())
    }

    private fun collectVisibleText(node: AccessibilityNodeInfo?, maxDepth: Int, depth: Int, arr: JSONArray, sb: StringBuilder, sep: String) {
        if (node == null || depth > maxDepth) return
        if (node.isVisibleToUser && !node.isPassword) {
            val t = node.text?.toString()
            if (!t.isNullOrBlank()) {
                val r = Rect(); node.getBoundsInScreen(r)
                arr.put(JSONObject().put("text", t).put("bounds", JSONObject()
                    .put("left", r.left).put("top", r.top).put("right", r.right).put("bottom", r.bottom)))
                sb.append(t).append(sep)
            }
        }
        for (i in 0 until node.childCount) collectVisibleText(node.getChild(i), maxDepth, depth + 1, arr, sb, sep)
    }

    private fun extractList(args: OffloadArgs): NativeOffloadResult {
        val svc = svcOrThrow()
        val nodeId = args.get("node")
        val maxItems = args.getInt("max-items") ?: 100
        val autoScroll = args.hasFlag("auto-scroll")
        val container: AccessibilityNodeInfo = (nodeId?.let { svc.nodeRegistry.get(it) }) ?: run {
            var found: AccessibilityNodeInfo? = null
            for (root in svc.rootNodes()) { found = firstScrollable(root, 30, 0); if (found != null) break }
            found ?: return err(args, "NODE_NOT_FOUND", "no scrollable container; pass --node")
        }
        val items = LinkedHashMap<String, JSONObject>()
        var iter = 0
        do {
            for (i in 0 until container.childCount) {
                val child = container.getChild(i) ?: continue
                val sb = StringBuilder()
                collectText(child, 5, 0, sb)
                val text = sb.toString().trim()
                if (text.isNotEmpty()) {
                    items.putIfAbsent(text, JSONObject().put("text", text).put("nodeId", svc.nodeRegistry.put(child)))
                }
                if (items.size >= maxItems) break
            }
            if (!autoScroll || items.size >= maxItems) break
            val scrolled = container.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            if (!scrolled) break
            Thread.sleep(400)
            iter++
        } while (iter < 30)
        val arr = JSONArray()
        for (v in items.values) arr.put(v)
        return ok(args, JSONObject().put("count", arr.length()).put("data", arr))
    }

    private fun extractForm(args: OffloadArgs): NativeOffloadResult {
        val svc = svcOrThrow()
        val nodeId = args.get("node")
        val roots = if (nodeId != null) listOfNotNull(svc.nodeRegistry.get(nodeId)) else svc.rootNodes()
        val arr = JSONArray()
        for (root in roots) collectFormFields(root, 30, 0, arr, svc.nodeRegistry)
        return ok(args, JSONObject().put("count", arr.length()).put("data", arr))
    }

    private fun collectFormFields(node: AccessibilityNodeInfo?, maxDepth: Int, depth: Int, arr: JSONArray, registry: NodeRegistry) {
        if (node == null || depth > maxDepth) return
        if (node.isEditable || node.isCheckable) {
            val password = node.isPassword
            val obj = JSONObject().put("nodeId", registry.put(node))
                .put("type", node.className?.toString() ?: "")
                .put("label", node.contentDescription?.toString() ?: node.hintText?.toString() ?: "")
                .put("password", password)
            if (node.isEditable && !password) obj.put("value", node.text?.toString() ?: "")
            if (node.isCheckable) obj.put("checked", node.isChecked)
            arr.put(obj)
        }
        for (i in 0 until node.childCount) collectFormFields(node.getChild(i), maxDepth, depth + 1, arr, registry)
    }

    // ── action loop: probe → act → verify ─────────────────────────────────

    /**
     * Fingerprint of the visible tree, used to answer "did the action do
     * anything?". [A11yLabels.signature] walks up to 300 nodes and includes
     * text, bounds and checked/selected/focused, so a checkbox toggle, a list
     * scroll and a full screen change all register.
     */
    private fun screenSignature(svc: MinisAccessibilityService): Int? = try {
        var h = 17
        h = h * 31 + A11yLabels.signature(svc.rootNodes())
        val (pkg, _) = svc.foregroundPackage()
        h = h * 31 + (pkg?.hashCode() ?: 0)
        h
    } catch (_: Throwable) {
        null
    }

    private fun probeBefore(svc: MinisAccessibilityService, args: OffloadArgs): Int? =
        if (args.hasFlag("no-verify")) null else screenSignature(svc)

    /**
     * Attach the action's observed outcome. Never fails the action: a missing
     * fingerprint or a stale node degrades to `changed:null`.
     */
    private fun finishAction(
        svc: MinisAccessibilityService,
        args: OffloadArgs,
        action: String,
        before: Int?,
        data: JSONObject,
        target: JSONObject? = null,
        chars: Int? = null,
    ): JSONObject {
        val pkg = try { svc.foregroundPackage().first } catch (_: Throwable) { null }
        if (pkg != null) data.put("foregroundPackage", pkg)

        var observed: Boolean? = null
        if (!args.hasFlag("no-verify")) {
            if (before == null) {
                data.put("changed", JSONObject.NULL)
                data.put("verify", "unavailable")
            } else {
                val timeout = (args.getLong("verify-timeout") ?: 1_000L).coerceIn(100L, 5_000L)
                val start = SystemClock.uptimeMillis()
                var changed = false
                while (SystemClock.uptimeMillis() - start < timeout) {
                    Thread.sleep(120L)
                    val after = screenSignature(svc)
                    if (after != null && after != before) {
                        changed = true
                        break
                    }
                }
                observed = changed
                data.put("changed", changed)
                data.put("settleMs", SystemClock.uptimeMillis() - start)
                if (!changed) {
                    data.put("note", "no visible change within ${timeout}ms; re-dump before retrying")
                }
            }
        }

        A11yJournal.append(
            context = context,
            sessionId = requestSessionId.get(),
            action = action,
            packageName = pkg,
            target = target,
            via = data.optString("via").takeIf { it.isNotBlank() },
            changed = observed,
            chars = chars,
        )
        return data
    }

    private fun targetJson(n: AccessibilityNodeInfo): JSONObject = try {
        val r = Rect(); n.getBoundsInScreen(r)
        JSONObject()
            .put("label", A11yLabels.labelOf(n))
            .put("role", A11yLabels.roleOf(n.className?.toString()))
            .put("viewId", n.viewIdResourceName ?: "")
            .put("packageName", n.packageName?.toString() ?: "")
            .put("password", n.isPassword)
            .put("center", JSONObject().put("x", r.centerX()).put("y", r.centerY()))
    } catch (_: Throwable) {
        JSONObject().put("label", "")
    }

    /**
     * Pilot's landing order, adapted: the node itself, then up to
     * [TAP_ANCESTOR_DEPTH] clickable ancestors (a list row owns the click
     * handler while the text lives in a filtered child), then a coordinate
     * gesture. The reply names the path that worked, so a coordinate miss is
     * visible instead of silently "successful".
     */
    private fun performTapOnNode(
        svc: MinisAccessibilityService,
        node: AccessibilityNodeInfo,
        args: OffloadArgs,
    ): Pair<Boolean, String> {
        val long = args.hasFlag("long")
        val action = if (long) AccessibilityNodeInfo.ACTION_LONG_CLICK
                     else AccessibilityNodeInfo.ACTION_CLICK
        var cur: AccessibilityNodeInfo? = node
        var level = 0
        while (cur != null && level <= TAP_ANCESTOR_DEPTH) {
            val clicked = try {
                (level == 0 || cur.isClickable || long) && cur.performAction(action)
            } catch (_: Throwable) {
                false
            }
            if (clicked) return true to if (level == 0) "node" else "ancestor$level"
            cur = try { cur.parent } catch (_: Throwable) { null }
            level++
        }
        val r = Rect()
        try { node.getBoundsInScreen(r) } catch (_: Throwable) { return false to "none" }
        val ok = dispatchTap(svc, r.centerX(), r.centerY(), args)
        return ok to if (ok) "coordinate" else "none"
    }

    private fun dispatchTap(
        svc: MinisAccessibilityService, x: Int, y: Int, args: OffloadArgs,
    ): Boolean {
        val duration = args.getLong("duration") ?: if (args.hasFlag("long")) 1_000L else 50L
        val path = Path().apply {
            moveTo(x.toFloat(), y.toFloat())
            lineTo(x.toFloat() + 0.1f, y.toFloat() + 0.1f)
        }
        val ok = svc.dispatchSimpleGesture(path, 0L, duration)
        if (ok && args.hasFlag("double")) {
            Thread.sleep(80)
            return svc.dispatchSimpleGesture(path, 0L, duration)
        }
        return ok
    }

    private fun journalSub(args: OffloadArgs): NativeOffloadResult {
        return when (args.positional.getOrNull(1)) {
            null -> NativeOffloadResult(2, JOURNAL_HELP)
            "tail" -> {
                val limit = (args.getInt("limit") ?: 20).coerceIn(1, 200)
                val entries = A11yJournal.tail(context, limit)
                ok(args, JSONObject().put("count", entries.length()).put("entries", entries))
            }
            "clear" -> ok(args, JSONObject().put("cleared", A11yJournal.clear(context)))
            else -> NativeOffloadResult(2, "$TOOL journal: unknown action\n$JOURNAL_HELP")
        }
    }

    // ── helpers ──────────────────────────────────────────────────────────

    private class NotRunning(msg: String) : RuntimeException(msg)

    private fun svcOrThrow(): MinisAccessibilityService =
        MinisAccessibilityService.getInstance()
            ?: throw NotRunning("Accessibility service is not running. Enable MiniPilot under Settings → Accessibility.")

    private fun ok(args: OffloadArgs, data: Any): NativeOffloadResult {
        val body = JSONObject().put("ok", true).put("data", data).toString()
        return NativeOffloadResult(0, OffloadOutput.formatBody(body, args) + "\n")
    }

    private fun err(args: OffloadArgs, code: String, message: String, exit: Int = 1): NativeOffloadResult {
        val body = JSONObject().put("ok", false).put("error",
            JSONObject().put("code", code).put("message", message)).toString()
        return NativeOffloadResult(exit, OffloadOutput.formatBody(body, args) + "\n")
    }

    /**
     * [T-bg-overlay phase 2 fix] Human-readable sub-action status surfaced
     * to the background overlay + FGS notification while the a11y CLI is
     * running. Format mirrors the CLI's own subcommand vocabulary so a
     * developer reading logs sees the same thing the agent ran.
     *
     * Examples:
     *   ui dump           → "a11y_cli: dumping UI tree"
     *   tap by-text Login → "a11y_cli: tap \"Login\""
     *   input set --text X → "a11y_cli: input text"
     *   scroll forward    → "a11y_cli: scroll forward"
     *   event watch       → "a11y_cli: watching events"
     */
    private fun statusForSubAction(sub: String, verb: String?, args: OffloadArgs): String {
        val v = verb ?: ""
        val target = args.positional.getOrNull(2)?.takeIf { it.isNotBlank() }
        return when (sub) {
            "ui" -> when (v) {
                "dump"       -> "a11y_cli: dumping UI tree"
                "find"       -> "a11y_cli: finding ${target ?: "element"}"
                "info"       -> "a11y_cli: reading UI info"
                "node"       -> "a11y_cli: reading node ${target ?: ""}".trim()
                "screenshot" -> "a11y_cli: capturing screenshot"
                else         -> "a11y_cli: ui"
            }
            "tap" -> when (v) {
                "by-text"     -> "a11y_cli: tap \"${target ?: ""}\""
                "by-id"       -> "a11y_cli: tap #${target ?: ""}"
                "by-node"     -> "a11y_cli: tap node ${target ?: ""}"
                "at"          -> "a11y_cli: tap at ($target)"
                else          -> "a11y_cli: tap"
            }
            "input" -> when (v) {
                "set"   -> "a11y_cli: input text"
                "clear" -> "a11y_cli: clearing input"
                else    -> "a11y_cli: input"
            }
            "scroll" -> when (v) {
                "forward", "backward", "up", "down" -> "a11y_cli: scroll $v"
                "to-text"                            -> "a11y_cli: scrolling to \"${target ?: ""}\""
                else                                 -> "a11y_cli: scroll"
            }
            "gesture"  -> "a11y_cli: gesture${v.takeIf { it.isNotBlank() }?.let { " $it" } ?: ""}"
            "wait"     -> "a11y_cli: waiting for ${v.ifBlank { "condition" }}"
            "event"    -> if (v == "watch") "a11y_cli: watching events" else "a11y_cli: event $v"
            "notify"   -> if (v == "watch") "a11y_cli: watching notifications" else "a11y_cli: notify $v"
            "dialog"   -> "a11y_cli: dialog $v"
            "extract"  -> "a11y_cli: extracting ${v.ifBlank { "text" }}"
            "journal"  -> if (v == "clear") "a11y_cli: clearing action journal" else "a11y_cli: reading action journal"
            "service"  -> "a11y_cli: service $v"
            else       -> "Running: a11y_cli $sub"
        }
    }

}
