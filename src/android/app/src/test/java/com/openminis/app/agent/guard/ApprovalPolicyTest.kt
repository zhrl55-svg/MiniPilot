package com.openminis.app.agent.guard

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-guard-auto-approve] The pure policy: command families, the read-only
 * test, per-mode decisions, and the rule identity "always allow" persists.
 */
class ApprovalPolicyTest {

    // ── Command family ──────────────────────────────────────────────────────

    @Test
    fun familyIsTheFirstWord() {
        assertEquals("ls", ApprovalPolicy.commandFamily("ls -la /sdcard"))
        assertEquals("echo", ApprovalPolicy.commandFamily("  echo hi"))
        assertNull(ApprovalPolicy.commandFamily("   "))
    }

    @Test
    fun familyKeepsTheSubcommandOfMultiplexers() {
        assertEquals("git push", ApprovalPolicy.commandFamily("git push origin main"))
        assertEquals("pm list", ApprovalPolicy.commandFamily("pm list packages -f"))
        assertEquals("settings get", ApprovalPolicy.commandFamily("settings get global airplane_mode_on"))
        assertEquals("kubectl get", ApprovalPolicy.commandFamily("kubectl get pods"))
    }

    @Test
    fun familyOfAdbShellIncludesTheAndroidCommand() {
        assertEquals("adb shell dumpsys", ApprovalPolicy.commandFamily("adb shell dumpsys meminfo"))
        assertEquals("adb shell getprop", ApprovalPolicy.commandFamily("adb -s ELS-AN00 shell getprop ro.build.version"))
        assertEquals("adb install", ApprovalPolicy.commandFamily("adb install -r app.apk"))
        assertEquals("adb shell", ApprovalPolicy.commandFamily("adb shell"))
    }

    @Test
    fun familySkipsLeadingEnvironmentAssignments() {
        assertEquals("rm", ApprovalPolicy.commandFamily("FOO=bar rm -rf /tmp/x"))
    }

    @Test
    fun familyOfAbsoluteBinaryStripsThePath() {
        assertEquals("sh", ApprovalPolicy.commandFamily("/system/bin/sh -c id"))
    }

    // ── Read-only shell ─────────────────────────────────────────────────────

    @Test
    fun readOnlyAcceptsObservationCommands() {
        assertTrue(ApprovalPolicy.isReadOnlyShell("ls -la /sdcard"))
        assertTrue(ApprovalPolicy.isReadOnlyShell("dumpsys meminfo"))
        assertTrue(ApprovalPolicy.isReadOnlyShell("getprop ro.build.version"))
        assertTrue(ApprovalPolicy.isReadOnlyShell("pm list packages"))
        assertTrue(ApprovalPolicy.isReadOnlyShell("settings get global airplane_mode_on"))
        assertTrue(ApprovalPolicy.isReadOnlyShell("adb shell dumpsys meminfo"))
        assertTrue(ApprovalPolicy.isReadOnlyShell("adb devices"))
        assertTrue(ApprovalPolicy.isReadOnlyShell("cat a.txt | grep token"))
    }

    @Test
    fun readOnlyRejectsAnythingThatCanWrite() {
        assertFalse(ApprovalPolicy.isReadOnlyShell("rm -rf /sdcard/x"))
        assertFalse(ApprovalPolicy.isReadOnlyShell("ls > out.txt"))
        assertFalse(ApprovalPolicy.isReadOnlyShell("cat a && rm b"))
        assertFalse(ApprovalPolicy.isReadOnlyShell("echo $(reboot)"))
        assertFalse(ApprovalPolicy.isReadOnlyShell("find . -delete"))
        assertFalse(ApprovalPolicy.isReadOnlyShell("sed -i s/a/b/ f"))
        assertFalse(ApprovalPolicy.isReadOnlyShell("adb shell rm -rf /sdcard/x"))
        assertFalse(ApprovalPolicy.isReadOnlyShell("adb shell pm uninstall com.x"))
        assertFalse(ApprovalPolicy.isReadOnlyShell("pm uninstall com.x"))
        assertFalse(ApprovalPolicy.isReadOnlyShell("curl https://example.com"))
        assertFalse(ApprovalPolicy.isReadOnlyShell(""))
    }

    // ── Decisions ───────────────────────────────────────────────────────────

    @Test
    fun autoFreesEverythingExceptTheRedLines() {
        val auto = ApprovalPolicy.Mode.AUTO
        assertEquals(ApprovalPolicy.Outcome.AUTO_ALLOWED, p(auto, RiskLevel.NONE))
        assertEquals(ApprovalPolicy.Outcome.AUTO_ALLOWED, p(auto, RiskLevel.EXTERNAL))
        assertEquals(ApprovalPolicy.Outcome.ASK, p(auto, RiskLevel.SENSITIVE))
        assertEquals(ApprovalPolicy.Outcome.ASK, p(auto, RiskLevel.IRREVERSIBLE))
        assertEquals(ApprovalPolicy.Outcome.ASK, p(auto, RiskLevel.MONEY))
    }

    @Test
    fun smartFreesOnlyReadOnlyCalls() {
        val smart = ApprovalPolicy.Mode.SMART
        assertEquals(ApprovalPolicy.Outcome.AUTO_ALLOWED, p(smart, RiskLevel.NONE, readOnly = true))
        assertEquals(ApprovalPolicy.Outcome.ASK, p(smart, RiskLevel.NONE, readOnly = false))
        assertEquals(ApprovalPolicy.Outcome.ASK, p(smart, RiskLevel.EXTERNAL, readOnly = true))
    }

    @Test
    fun askModeAlwaysAsks() {
        val ask = ApprovalPolicy.Mode.ASK
        assertEquals(ApprovalPolicy.Outcome.ASK, p(ask, RiskLevel.NONE, readOnly = true))
        assertEquals(ApprovalPolicy.Outcome.ASK, p(ask, RiskLevel.EXTERNAL))
    }

    @Test
    fun aRuleNeverCoversARedLine() {
        assertEquals(
            ApprovalPolicy.Outcome.ALWAYS_RULE,
            p(ApprovalPolicy.Mode.ASK, RiskLevel.EXTERNAL, hasRule = true),
        )
        assertEquals(
            ApprovalPolicy.Outcome.ASK,
            p(ApprovalPolicy.Mode.ASK, RiskLevel.MONEY, hasRule = true),
        )
        assertEquals(
            ApprovalPolicy.Outcome.ASK,
            p(ApprovalPolicy.Mode.ASK, RiskLevel.IRREVERSIBLE, hasRule = true, session = true),
        )
        assertEquals(
            ApprovalPolicy.Outcome.ASK,
            p(ApprovalPolicy.Mode.AUTO, RiskLevel.SENSITIVE, hasRule = true),
        )
    }

    @Test
    fun sessionGrantAlsoCoversOrdinaryCallsOnly() {
        assertEquals(
            ApprovalPolicy.Outcome.SESSION_GRANT,
            p(ApprovalPolicy.Mode.ASK, RiskLevel.EXTERNAL, session = true),
        )
        assertEquals(
            ApprovalPolicy.Outcome.ASK,
            p(ApprovalPolicy.Mode.AUTO, RiskLevel.SENSITIVE, session = true),
        )
    }

    @Test
    fun safeCleanupIsTheOnlyIrreversibleException() {
        val auto = ApprovalPolicy.Mode.AUTO
        assertEquals(
            ApprovalPolicy.Outcome.AUTO_ALLOWED,
            p(auto, RiskLevel.IRREVERSIBLE, safeCleanup = true),
        )
        assertEquals(
            ApprovalPolicy.Outcome.ASK,
            p(ApprovalPolicy.Mode.SMART, RiskLevel.IRREVERSIBLE, safeCleanup = true),
        )
        assertEquals(
            ApprovalPolicy.Outcome.ASK,
            p(ApprovalPolicy.Mode.ASK, RiskLevel.IRREVERSIBLE, safeCleanup = true),
        )
        assertEquals(
            ApprovalPolicy.Outcome.ASK,
            p(auto, RiskLevel.MONEY, safeCleanup = true),
        )
        assertEquals(
            ApprovalPolicy.Outcome.ASK,
            p(auto, RiskLevel.SENSITIVE, safeCleanup = true),
        )
    }

    @Test
    fun aConsentedCleanupRuleCoversSafeCleanupInAnyMode() {
        assertEquals(
            ApprovalPolicy.Outcome.ALWAYS_RULE,
            p(ApprovalPolicy.Mode.ASK, RiskLevel.IRREVERSIBLE, hasRule = true, safeCleanup = true),
        )
        assertEquals(
            ApprovalPolicy.Outcome.SESSION_GRANT,
            p(ApprovalPolicy.Mode.SMART, RiskLevel.IRREVERSIBLE, session = true, safeCleanup = true),
        )
    }

    private fun p(
        mode: ApprovalPolicy.Mode,
        level: RiskLevel,
        readOnly: Boolean = false,
        hasRule: Boolean = false,
        session: Boolean = false,
        safeCleanup: Boolean = false,
    ) = ApprovalPolicy.plan(mode, level, readOnly, hasRule, session, safeCleanup)

    // ── Rule identity ───────────────────────────────────────────────────────

    @Test
    fun ruleKeyForShellIsTheCommandFamily() {
        val (key, display) = ApprovalPolicy.ruleKey(
            "shell_execute",
            JSONObject().put("command", "adb shell dumpsys meminfo").toString(),
        )!!
        assertEquals("shell:adb shell dumpsys", key)
        assertEquals("adb shell dumpsys *", display)
    }

    @Test
    fun ruleKeyForFileWritesIsTheFolder() {
        val (key, display) = ApprovalPolicy.ruleKey(
            "file_write",
            JSONObject().put("path", "/sdcard/Download/a.txt").toString(),
        )!!
        assertEquals("file:/sdcard/Download", key)
        assertEquals("/sdcard/Download/*", display)
    }

    @Test
    fun ruleKeyForBrowsingIsTheHost() {
        val (key, display) = ApprovalPolicy.ruleKey(
            "browser_use",
            JSONObject().put("url", "https://example.com/path?q=1").toString(),
        )!!
        assertEquals("web:example.com", key)
        assertEquals("example.com", display)
    }

    @Test
    fun ruleKeyIsNullWhenTheToolHasNoFamily() {
        assertNull(ApprovalPolicy.ruleKey("memory_write", JSONObject().put("text", "x").toString()))
        assertNull(ApprovalPolicy.ruleKey("shell_execute", JSONObject().put("command", " ").toString()))
        assertNull(ApprovalPolicy.ruleKey("browser_use", JSONObject().put("url", "not a url").toString()))
    }

    @Test
    fun safeCleanupScopeAcceptsOnlyKnownTempAndBuildDirs() {
        assertEquals("build", ApprovalPolicy.safeCleanupScope("rm -rf ./build"))
        assertEquals("build", ApprovalPolicy.safeCleanupScope("rm -rf build/"))
        assertEquals("build", ApprovalPolicy.safeCleanupScope("rm -rf build/tmp/*"))
        assertEquals(".tmp-build", ApprovalPolicy.safeCleanupScope("rm -rf .tmp-build"))
        assertEquals("reports/tmp", ApprovalPolicy.safeCleanupScope("Remove-Item -Recurse -Force .\\reports\\tmp"))
        assertEquals("/tmp/minis-abc", ApprovalPolicy.safeCleanupScope("rm -rf /tmp/minis-abc"))
        assertEquals("/tmp/minis-*", ApprovalPolicy.safeCleanupScope("rm -rf /tmp/minis-*"))
    }

    @Test
    fun safeCleanupScopeRejectsDangerousOrExternalDeletes() {
        assertNull(ApprovalPolicy.safeCleanupScope("rm -rf /"))
        assertNull(ApprovalPolicy.safeCleanupScope("rm -rf .."))
        assertNull(ApprovalPolicy.safeCleanupScope("rm -rf ./src"))
        assertNull(ApprovalPolicy.safeCleanupScope("rm -rf build/../src"))
        assertNull(ApprovalPolicy.safeCleanupScope("rm -rf /tmp/hubtest"))
        assertNull(ApprovalPolicy.safeCleanupScope("rm -rf build && curl x"))
        assertNull(ApprovalPolicy.safeCleanupScope("Remove-Item -Recurse C:\\Windows"))
        assertNull(ApprovalPolicy.safeCleanupScope("rm -rf build2"))
    }

    @Test
    fun ruleKeyForASafeCleanupIsScopedToThatCleanup() {
        val (key, display) = ApprovalPolicy.ruleKey(
            "shell_execute",
            JSONObject().put("command", "rm -rf ./build").toString(),
        )!!
        assertEquals("cleanup:build", key)
        assertEquals("清理 build", display)
    }

    @Test
    fun modeParsingFallsBackToAuto() {
        assertEquals(ApprovalPolicy.Mode.AUTO, ApprovalPolicy.Mode.parse(null))
        assertEquals(ApprovalPolicy.Mode.AUTO, ApprovalPolicy.Mode.parse("garbage"))
        assertEquals(ApprovalPolicy.Mode.SMART, ApprovalPolicy.Mode.parse("smart"))
    }

    // ── Card result mapping ─────────────────────────────────────────────────

    private fun cardResult(answer: String, status: String = "answered"): String =
        JSONObject().put(
            "results",
            JSONArray().put(
                JSONObject().put("i", 0).put("status", status).put("answer", JSONArray().put(answer)),
            ),
        ).toString()

    @Test
    fun alwaysAllowMapsToAPersistedRule() {
        val r = Guard.approvalFrom(cardResult("总是允许这类"), "shell:ls", "ls *", offerGrants = true)
        assertEquals("always_granted", r.decision)
        assertTrue(r.approved)
        assertEquals(Guard.GrantKind.ALWAYS, r.grantKind)
        assertEquals("shell:ls", r.grantKey)
    }

    @Test
    fun timedAllowMapsToASessionGrant() {
        val r = Guard.approvalFrom(cardResult("10 分钟内允许这类"), "shell:git push", "git push *", offerGrants = true)
        assertEquals("session_granted", r.decision)
        assertTrue(r.approved)
        assertEquals(Guard.GrantKind.SESSION, r.grantKind)
    }

    @Test
    fun onceAndDenyMapToPlainApproval() {
        val once = Guard.approvalFrom(cardResult("允许一次"), "shell:ls", "ls *", offerGrants = true)
        assertEquals("asked_approved", once.decision)
        assertTrue(once.approved)
        assertEquals(Guard.GrantKind.NONE, once.grantKind)

        val deny = Guard.approvalFrom(cardResult("拒绝"), "shell:ls", "ls *", offerGrants = true)
        assertEquals("asked_denied", deny.decision)
        assertFalse(deny.approved)
    }

    @Test
    fun redLineCardsOfferNoGrantsEvenIfALabelArrives() {
        val r = Guard.approvalFrom(cardResult("总是允许这类"), "shell:pm uninstall", "pm uninstall *", offerGrants = false)
        // No grant was offered, so the answer is just an allowance, never a rule.
        assertEquals("asked_approved", r.decision)
        assertEquals(Guard.GrantKind.NONE, r.grantKind)
    }

    @Test
    fun unreadableAndTimeoutResultsAreDenials() {
        assertEquals("asked_denied", Guard.approvalFrom(null, null, null, true).decision)
        assertEquals("asked_timeout", Guard.approvalFrom(cardResult("", status = "timeout"), null, null, true).decision)
    }
}
