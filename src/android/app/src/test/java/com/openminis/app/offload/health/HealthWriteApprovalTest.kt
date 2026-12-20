package com.openminis.app.offload.health

import android.content.Context
import com.openminis.app.agent.userask.UserAskAnswer
import com.openminis.app.agent.userask.UserAskCenter
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [PLAN-health-connect v2 Step 6] The once/always write-confirmation state
 * machine (section 6.2): the pure card-result mapping, the persisted
 * "always" grant, and the three choices (once / always / deny) driven
 * end-to-end through the real [UserAskCenter] the same way
 * UserAskCenterTest drives `user_ask` itself.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HealthWriteApprovalTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("health_write_approval", Context.MODE_PRIVATE)
            .edit().clear().commit()
        UserAskCenter.resetForTest()
    }

    @After
    fun tearDown() = UserAskCenter.resetForTest()

    // ── Pure card-result mapping ─────────────────────────────────────────────────────\n
    private fun cardResult(answer: String, status: String = "answered"): String =
        JSONObject().put(
            "results",
            JSONArray().put(
                JSONObject().put("i", 0).put("status", status).put("answer", JSONArray().put(answer)),
            ),
        ).toString()

    @Test
    fun `once label maps to approved ONCE`() {
        val decision = HealthWriteApproval.decisionFromCardResult(cardResult("仅这次"))
        assertEquals(HealthWriteApproval.Choice.ONCE, decision.choice)
        assertTrue(decision.approved)
    }

    @Test
    fun `always label maps to approved ALWAYS`() {
        val decision = HealthWriteApproval.decisionFromCardResult(cardResult("以后都直接执行"))
        assertEquals(HealthWriteApproval.Choice.ALWAYS, decision.choice)
        assertTrue(decision.approved)
    }

    @Test
    fun `deny label maps to unapproved DENIED`() {
        val decision = HealthWriteApproval.decisionFromCardResult(cardResult("不写入"))
        assertEquals(HealthWriteApproval.Choice.DENIED, decision.choice)
        assertFalse(decision.approved)
    }

    @Test
    fun `an unrecognized answer denies rather than guessing approval`() {
        val decision = HealthWriteApproval.decisionFromCardResult(cardResult("something else entirely"))
        assertEquals(HealthWriteApproval.Choice.DENIED, decision.choice)
        assertFalse(decision.approved)
    }

    @Test
    fun `a timeout status maps to TIMED_OUT, not DENIED`() {
        val json = JSONObject().put(
            "results",
            JSONArray().put(JSONObject().put("i", 0).put("status", "timeout")),
        ).toString()
        val decision = HealthWriteApproval.decisionFromCardResult(json)
        assertEquals(HealthWriteApproval.Choice.TIMED_OUT, decision.choice)
        assertFalse(decision.approved)
    }

    @Test
    fun `unparsable or null result denies safely`() {
        assertEquals(HealthWriteApproval.Choice.DENIED, HealthWriteApproval.decisionFromCardResult(null).choice)
        assertEquals(HealthWriteApproval.Choice.DENIED, HealthWriteApproval.decisionFromCardResult("not json").choice)
    }

    // ── Persisted "always" grant ────────────────────────────────────────────────\n
    @Test
    fun `no grant by default, and revoke clears a persisted one`() {
        assertFalse(HealthWriteApproval.isAlwaysApproved(context, HealthMetric.WEIGHT))
        context.getSharedPreferences("health_write_approval", Context.MODE_PRIVATE)
            .edit().putBoolean("always_WEIGHT", true).apply()
        assertTrue(HealthWriteApproval.isAlwaysApproved(context, HealthMetric.WEIGHT))
        HealthWriteApproval.revokeAlways(context, HealthMetric.WEIGHT)
        assertFalse(HealthWriteApproval.isAlwaysApproved(context, HealthMetric.WEIGHT))
    }

    // ── End-to-end once/always state machine (via the real card) ────────────\n
    @Test
    fun `an existing always rule skips the card entirely`() = runBlocking {
        context.getSharedPreferences("health_write_approval", Context.MODE_PRIVATE)
            .edit().putBoolean("always_WEIGHT", true).apply()
        val decision = HealthWriteApproval.checkAndMaybeConfirm(
            context, HealthMetric.WEIGHT, "体重 70.0 kg", "sess-1", "tc-already-always",
        )
        assertEquals(HealthWriteApproval.Choice.ALWAYS_RULE, decision.choice)
        assertTrue(decision.approved)
        assertFalse(UserAskCenter.hasPendingAsk("sess-1"))
    }

    @Test
    fun `choosing once approves this call but does not persist`() = runBlocking {
        val call = async(start = CoroutineStart.UNDISPATCHED) {
            HealthWriteApproval.checkAndMaybeConfirm(context, HealthMetric.WEIGHT, "体重 70.0 kg", "sess-1", "tc-once")
        }
        val ask = UserAskCenter.ask(forToolUseId = "tc-once")!!
        // Options are [ONCE, ALWAYS, DENY] in that order (see HealthWriteApproval).
        UserAskCenter.updateAnswer(ask.requestId, 0, UserAskAnswer(selected = listOf(0)))
        UserAskCenter.submitQuestion(ask.requestId, 0)
        val decision = withTimeout(2_000) { call.await() }
        assertEquals(HealthWriteApproval.Choice.ONCE, decision.choice)
        assertTrue(decision.approved)
        assertFalse(HealthWriteApproval.isAlwaysApproved(context, HealthMetric.WEIGHT))
    }

    @Test
    fun `choosing always approves this call and the next one skips the card`() = runBlocking {
        val call = async(start = CoroutineStart.UNDISPATCHED) {
            HealthWriteApproval.checkAndMaybeConfirm(context, HealthMetric.WEIGHT, "体重 70.0 kg", "sess-1", "tc-always")
        }
        val ask = UserAskCenter.ask(forToolUseId = "tc-always")!!
        UserAskCenter.updateAnswer(ask.requestId, 0, UserAskAnswer(selected = listOf(1)))
        UserAskCenter.submitQuestion(ask.requestId, 0)
        val decision = withTimeout(2_000) { call.await() }
        assertEquals(HealthWriteApproval.Choice.ALWAYS, decision.choice)
        assertTrue(decision.approved)
        assertTrue(HealthWriteApproval.isAlwaysApproved(context, HealthMetric.WEIGHT))

        val second = HealthWriteApproval.checkAndMaybeConfirm(
            context, HealthMetric.WEIGHT, "体重 71.0 kg", "sess-1", "tc-always-2",
        )
        assertEquals(
            "a second write for the same metric must not show another card",
            HealthWriteApproval.Choice.ALWAYS_RULE,
            second.choice,
        )
    }

    @Test
    fun `choosing deny does not approve and does not persist`() = runBlocking {
        val call = async(start = CoroutineStart.UNDISPATCHED) {
            HealthWriteApproval.checkAndMaybeConfirm(context, HealthMetric.WEIGHT, "体重 70.0 kg", "sess-1", "tc-deny")
        }
        val ask = UserAskCenter.ask(forToolUseId = "tc-deny")!!
        UserAskCenter.updateAnswer(ask.requestId, 0, UserAskAnswer(selected = listOf(2)))
        UserAskCenter.submitQuestion(ask.requestId, 0)
        val decision = withTimeout(2_000) { call.await() }
        assertEquals(HealthWriteApproval.Choice.DENIED, decision.choice)
        assertFalse(decision.approved)
        assertFalse(HealthWriteApproval.isAlwaysApproved(context, HealthMetric.WEIGHT))
    }

    @Test
    fun `a timed-out card does not approve and does not persist`() = runBlocking {
        val call = async(start = CoroutineStart.UNDISPATCHED) {
            HealthWriteApproval.checkAndMaybeConfirm(context, HealthMetric.WEIGHT, "体重 70.0 kg", "sess-1", "tc-timeout")
        }
        val ask = UserAskCenter.ask(forToolUseId = "tc-timeout")!!
        UserAskCenter.tick(System.currentTimeMillis() + 3_600_000L)
        val decision = withTimeout(2_000) { call.await() }
        assertEquals(HealthWriteApproval.Choice.TIMED_OUT, decision.choice)
        assertFalse(decision.approved)
        assertFalse(HealthWriteApproval.isAlwaysApproved(context, HealthMetric.WEIGHT))
    }
}
