package com.openminis.app.speech

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-readaloud-per-session] 朗读开关的按会话覆盖。
 *
 * 全局开关管所有会话；另外两张名单让单个会话单独开/关：
 *   • 全局关 + 本会话 allow → 只有这个会话说；
 *   • 全局开 + 本会话 deny  → 只有这个会话不说。
 * 静音（muted）仍全局生效。
 */
class ReadAloudSessionGateTest {

    private val sid = "sess-alpha"
    private val other = "sess-beta"

    @After
    fun reset() {
        forceFollow(sid)
        forceFollow(other)
        VoiceOutputState.setEnabled(false)
        VoiceOutputState.setMuted(false)
    }

    /** 把某个会话的覆盖循环回「跟随全局」，不依赖内部状态。 */
    private fun forceFollow(id: String) {
        repeat(3) {
            if (VoiceOutputState.sessionMode(id) != VoiceOutputState.SessionMode.FOLLOW) {
                VoiceOutputState.cycleSessionMode(id)
            }
        }
    }

    @Test
    fun `global off - toggling a session turns only that session on`() {
        VoiceOutputState.setEnabled(false)
        assertFalse(VoiceOutputState.canPlayFor(sid))

        VoiceOutputState.toggleForSession(sid)

        assertTrue("本会话开", VoiceOutputState.canPlayFor(sid))
        assertFalse("全局仍然是关", VoiceOutputState.canPlay)
        assertFalse("其它会话不受影响", VoiceOutputState.canPlayFor(other))
        assertEquals(VoiceOutputState.SessionMode.ALWAYS_ON, VoiceOutputState.sessionMode(sid))

        // 再点一次回到静音，且全局没被改动。
        VoiceOutputState.toggleForSession(sid)
        assertFalse(VoiceOutputState.canPlayFor(sid))
        assertFalse(VoiceOutputState.canPlay)
    }

    @Test
    fun `global on - toggling a session mutes only that session`() {
        VoiceOutputState.setEnabled(true)
        assertTrue(VoiceOutputState.canPlayFor(sid))

        VoiceOutputState.toggleForSession(sid)

        assertFalse("本会话被单独关掉", VoiceOutputState.canPlayFor(sid))
        assertTrue("全局仍然开着", VoiceOutputState.canPlay)
        assertTrue("其它会话照常朗读", VoiceOutputState.canPlayFor(other))
        assertEquals(VoiceOutputState.SessionMode.ALWAYS_OFF, VoiceOutputState.sessionMode(sid))

        // 再点一次只恢复本会话。
        VoiceOutputState.toggleForSession(sid)
        assertTrue(VoiceOutputState.canPlayFor(sid))
        assertTrue(VoiceOutputState.canPlay)
    }

    @Test
    fun `menu mode cycles follow - always on - always off - follow`() {
        VoiceOutputState.setEnabled(false)
        assertEquals(VoiceOutputState.SessionMode.FOLLOW, VoiceOutputState.sessionMode(sid))

        VoiceOutputState.cycleSessionMode(sid)
        assertEquals(VoiceOutputState.SessionMode.ALWAYS_ON, VoiceOutputState.sessionMode(sid))
        assertTrue(VoiceOutputState.canPlayFor(sid))

        VoiceOutputState.cycleSessionMode(sid)
        assertEquals(VoiceOutputState.SessionMode.ALWAYS_OFF, VoiceOutputState.sessionMode(sid))
        assertFalse(VoiceOutputState.canPlayFor(sid))

        VoiceOutputState.cycleSessionMode(sid)
        assertEquals(VoiceOutputState.SessionMode.FOLLOW, VoiceOutputState.sessionMode(sid))
        assertFalse(VoiceOutputState.canPlayFor(sid))
    }

    @Test
    fun `mute still wins over a session that is forced on`() {
        VoiceOutputState.setEnabled(false)
        VoiceOutputState.toggleForSession(sid)
        assertTrue(VoiceOutputState.canPlayFor(sid))

        VoiceOutputState.setMuted(true)
        assertFalse("静音是全局的，覆盖不了", VoiceOutputState.canPlayFor(sid))

        VoiceOutputState.setMuted(false)
        assertTrue(VoiceOutputState.canPlayFor(sid))
    }

    @Test
    fun `a draft id migration keeps the override on the real session`() {
        VoiceOutputState.setEnabled(false)
        val draft = "__new__draft-1234"
        val real = "real-session-5678"
        forceFollow(draft)
        forceFollow(real)

        VoiceOutputState.toggleForSession(draft)
        assertTrue(VoiceOutputState.canPlayFor(draft))

        VoiceOutputState.migrateSessionKeys(draft, real)

        assertTrue("真实 id 继承覆盖", VoiceOutputState.canPlayFor(real))
        assertFalse("草稿 id 上的覆盖已移走", VoiceOutputState.sessionMode(draft) == VoiceOutputState.SessionMode.ALWAYS_ON)
        assertEquals(VoiceOutputState.SessionMode.FOLLOW, VoiceOutputState.sessionMode(draft))
        assertFalse("其它会话仍然不受影响", VoiceOutputState.canPlayFor(other))
    }

    @Test
    fun `clearing all overrides returns every session to the global switch`() {
        VoiceOutputState.setEnabled(false)
        VoiceOutputState.toggleForSession(sid)
        VoiceOutputState.toggleForSession(other)
        assertTrue(VoiceOutputState.canPlayFor(sid))
        assertTrue(VoiceOutputState.canPlayFor(other))

        VoiceOutputState.clearAllSessionOverrides()

        assertFalse(VoiceOutputState.canPlayFor(sid))
        assertFalse(VoiceOutputState.canPlayFor(other))
        assertEquals(VoiceOutputState.SessionMode.FOLLOW, VoiceOutputState.sessionMode(sid))
        assertEquals(VoiceOutputState.SessionMode.FOLLOW, VoiceOutputState.sessionMode(other))
        assertTrue(VoiceOutputState.sessionAllow.value.isEmpty())
        assertTrue(VoiceOutputState.sessionDeny.value.isEmpty())
    }

    @Test
    fun `null session falls back to the global switch`() {
        VoiceOutputState.setEnabled(false)
        assertFalse(VoiceOutputState.canPlayFor(null))
        VoiceOutputState.setEnabled(true)
        assertTrue(VoiceOutputState.canPlayFor(null))
    }
}
