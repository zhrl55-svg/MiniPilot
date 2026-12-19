package com.openminis.app.agent.guard

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * [self-improve 2026-12-19] Guard must judge commands semantically:
 *  - `rm -f <file>` is a targeted delete, not the recursive "rm -rf" red line
 *    (cards 2026-12-11-35c09080-4 / 2026-12-13-87d4deec-1);
 *  - a money word inside quoted data / a heredoc script or alongside a
 *    non-tap a11y command is not a money action (cards 2026-12-08-7b3e2e64-1 /
 *    2026-12-10-35c09080-3).
 */
class GuardClassificationTest {

    private fun shell(command: String): RiskVerdict =
        Guard.classify("shell_execute", JSONObject().put("command", command).toString())

    @Test
    fun `rm -f on an explicit file is not the rm -rf red line`() {
        val v = shell("rm -f state.json")
        assertNotEquals("rm -rf", v.rule)
        assertEquals(RiskLevel.NONE, v.level)
        assertEquals(RiskLevel.NONE, shell("rm -f /tmp/x.json && echo done").level)
    }

    @Test
    fun `recursive rm still hits the irreversible rule`() {
        assertEquals(RiskLevel.IRREVERSIBLE, shell("rm -rf /tmp/x").level)
        assertEquals("rm -rf", shell("rm -rf /tmp/x").rule)
        assertEquals(RiskLevel.IRREVERSIBLE, shell("rm -f -r ./build").level)
        assertEquals(RiskLevel.IRREVERSIBLE, shell("rm --recursive ./build").level)
    }

    @Test
    fun `money words in quoted data or a heredoc are not a money action`() {
        assertEquals(RiskLevel.NONE, shell("echo \"¥100\"").level)
        assertEquals(RiskLevel.NONE, shell("printf '%s' '付款 ¥99' | cat").level)
        assertEquals(RiskLevel.NONE, shell("cat <<'EOF'\n支付\n付款\ninput()\nEOF").level)
    }

    @Test
    fun `a11y read-only commands mentioning a currency are not a money action`() {
        assertEquals(RiskLevel.NONE, shell("android-a11y-cli dump | grep ¥").level)
        assertEquals(RiskLevel.NONE, shell("android-a11y-cli find --text 付款").level)
    }

    @Test
    fun `tapping a pay control is still a money action`() {
        assertEquals(RiskLevel.MONEY, shell("android-a11y-cli tap text 支付").level)
        assertEquals(RiskLevel.MONEY, shell("android-a11y-cli tap xy 100 200 && echo 付款").level)
        assertEquals(RiskLevel.MONEY, shell("input tap 500 900 # ¥").level)
    }

    @Test
    fun `stripQuotesAndHeredocs keeps unquoted command words`() {
        val stripped = Guard.stripQuotesAndHeredocs("echo 'rm -rf' && tap 支付\ncat <<EOF\n付款\nEOF")
        assert(!stripped.contains("rm -rf"))
        assert(!stripped.contains("付款"))
        assert(stripped.contains("tap 支付"))
    }
}
