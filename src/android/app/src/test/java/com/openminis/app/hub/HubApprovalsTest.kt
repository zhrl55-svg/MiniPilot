package com.openminis.app.hub

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-minis-hub] The answer side of the approval round trip.
 *
 * Two regressions motivated this file, both of which compiled clean and only
 * showed up on the wire:
 *
 *  1. `JSONArray(resultJson)` — the card's result is an OBJECT with a
 *     "results" array, so every answer threw and was swallowed into "deny".
 *  2. `var allow` declared twice, the inner one shadowing the outer — Kotlin
 *     only warns, so "允许一次" kept sending allow=false.
 *
 * These vectors are the shapes UserAskResultEntry.encode() actually produces.
 */
class HubApprovalsTest {

    /** One entry of the results array, as UserAskResultEntry.toJson() writes it. */
    private fun entry(status: String, vararg answer: String): JSONObject =
        JSONObject().put("status", status).put("answer", JSONArray(answer.toList()))

    private fun results(vararg entries: JSONObject): String =
        JSONObject().put("results", JSONArray(entries.toList())).toString()

    @Test
    fun `choosing the allow option allows`() {
        assertTrue(HubApprovals.parseAllow(results(entry("answered", "允许一次"))))
    }

    @Test
    fun `choosing the deny option denies`() {
        assertFalse(HubApprovals.parseAllow(results(entry("answered", "拒绝"))))
    }

    /**
     * The card can carry several questions; the first answered one decides.
     * An explicit denial anywhere in the payload still wins.
     */
    @Test
    fun `a denial later in the payload wins over an earlier allow`() {
        assertFalse(
            HubApprovals.parseAllow(
                results(entry("answered", "允许一次"), entry("answered", "拒绝")),
            ),
        )
    }

    /**
     * A card nobody answered must never be read as a yes, even though its
     * stored payload is well-formed.
     */
    @Test
    fun `a timeout is a no`() {
        assertFalse(HubApprovals.parseAllow(results(entry("timeout"))))
    }

    @Test
    fun `a dismissal is a no`() {
        assertFalse(HubApprovals.parseAllow(results(entry("dismissed"))))
    }

    @Test
    fun `an unanswered card with empty answers is a no`() {
        assertFalse(HubApprovals.parseAllow(results(entry("answered"))))
    }

    /**
     * The exact bug: a bare array (the old assumption) must not throw its way
     * into a silent deny that looks like a working path. It is still a deny —
     * but for the right reason, and the allow path is exercised above.
     */
    @Test
    fun `a bare array is a no rather than an exception`() {
        assertFalse(HubApprovals.parseAllow(JSONArray().put(entry("answered", "允许一次")).toString()))
    }

    @Test
    fun `garbage is a no`() {
        assertFalse(HubApprovals.parseAllow(""))
        assertFalse(HubApprovals.parseAllow("not json"))
        assertFalse(HubApprovals.parseAllow("{\"results\":null}"))
    }

    @Test
    fun `session and always scopes are carried back with the rule`() {
        val both = setOf(HubApprovals.Scope.SESSION, HubApprovals.Scope.ALWAYS)
        val session = HubApprovals.parseAnswer(
            results(entry("answered", "10 分钟内允许这类")), "ap-1", "shell:git push", "git push *", both,
        )
        assertTrue(session.allow)
        assertEquals(HubApprovals.Scope.SESSION, session.scope)
        assertEquals("shell:git push", session.ruleKey)

        val always = HubApprovals.parseAnswer(
            results(entry("answered", "总是允许这类")), "ap-2", "shell:git push", "git push *", both,
        )
        assertEquals(HubApprovals.Scope.ALWAYS, always.scope)
    }

    @Test
    fun `a lasting scope needs a rule key from the PC card`() {
        val answer = HubApprovals.parseAnswer(
            results(entry("answered", "总是允许这类")), "ap-3", null, null, emptySet(),
        )
        assertTrue(answer.allow)
        assertEquals(HubApprovals.Scope.ONCE, answer.scope)
        assertNull(answer.ruleKey)
    }

    /**
     * The regression behind the "只有允许一次和拒绝" complaint: a shell card is
     * labelled high risk as a whole, and the card used to treat that as "no
     * lasting rule". The PC already withholds `rule_key` for the red lines,
     * so risk must not be a second gate.
     */
    @Test
    fun `a high risk card still offers always when the PC sent a rule`() {
        val card = JSONObject()
            .put("risk", "high")
            .put("scopes", JSONArray(listOf("once", "session", "always")))
            .put("rule_key", "shell:git")
            .put("rule_display", "git *")
        val offers = HubApprovals.offers(card)
        assertTrue(offers.session)
        assertTrue(offers.always)
        assertEquals("git *", offers.ruleDisplay)
    }

    @Test
    fun `a red line card without a rule key offers no lasting option`() {
        val card = JSONObject()
            .put("risk", "high")
            .put("scopes", JSONArray(listOf("once", "always")))
            .put("rule_key", "")
            .put("rule_display", "")
        val offers = HubApprovals.offers(card)
        assertFalse(offers.always)
        assertFalse(offers.session)
        assertEquals(emptySet<HubApprovals.Scope>(), offers.scopes)
    }

    /** mode.set offers a persistent rule but never the 10-minute session one. */
    @Test
    fun `mode set offers always but not session`() {
        val card = JSONObject()
            .put("scopes", JSONArray(listOf("once", "always")))
            .put("rule_key", "mode:set")
            .put("rule_display", "切换审批模式")
        val offers = HubApprovals.offers(card)
        assertTrue(offers.always)
        assertFalse(offers.session)
        assertEquals(setOf(HubApprovals.Scope.ALWAYS), offers.scopes)
    }

    /** A scope the card did not offer collapses to allow-once. */
    @Test
    fun `an unoffered session label collapses to once`() {
        val answer = HubApprovals.parseAnswer(
            results(entry("answered", "10 分钟内允许这类")), "ap-4", "mode:set", "切换审批模式",
            setOf(HubApprovals.Scope.ALWAYS),
        )
        assertTrue(answer.allow)
        assertEquals(HubApprovals.Scope.ONCE, answer.scope)
        assertNull(answer.ruleKey)
    }
}
