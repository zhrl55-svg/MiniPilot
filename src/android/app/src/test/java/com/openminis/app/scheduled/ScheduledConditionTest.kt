package com.openminis.app.scheduled

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [T-conditional-trigger] PLAN-conditional-trigger.md sec.8 acceptance tests
 * 6-8: [ConditionSpec] encode/decode round trips, and
 * [ScheduledConditionEvaluator.evaluate]'s pure continuous-state-vs-event
 * logic -- including the two scenarios the PLAN calls out explicitly as
 * easy to get wrong (sec.3.3): an AllOf of two continuous leaves fires
 * exactly once regardless of which one crosses last, and an AllOf mixing a
 * continuous leaf with an event leaf only fires at the event's instant, not
 * retroactively once the continuous leaf later becomes true.
 */
class ScheduledConditionTest {

    @Before
    fun reset() {
        ScheduledConditionEvaluator.resetForTest()
    }

    private val t0 = 1_800_000_000_000L

    private fun conditionalTask(id: String, spec: ConditionSpec, enabled: Boolean = true) = ScheduledTask(
        id = id, label = "cond", timeOfDayHour = 9, timeOfDayMinute = 0,
        repeatMode = ScheduledRepeatMode.ONCE, prompt = "p", enabled = enabled, createdAt = t0,
        triggerKind = ScheduledTriggerKind.CONDITIONAL, conditionSpec = spec.encode(),
    )

    // -- ConditionSpec encode/decode --------------------------------------

    @Test
    fun `every leaf type round trips through encode decode`() {
        val leaves = listOf(
            ConditionSpec.BatteryBelow(20),
            ConditionSpec.WifiSsidChanged("home"),
            ConditionSpec.WifiSsidChanged(null),
            ConditionSpec.GeoFence(39.9, 116.4, 200, ConditionSpec.GeoTransition.ENTER),
            ConditionSpec.GeoFence(39.9, 116.4, 200, ConditionSpec.GeoTransition.EXIT),
            ConditionSpec.NotificationKeyword("com.bank.app", "debit"),
            ConditionSpec.NotificationKeyword(null, "debit"),
            ConditionSpec.NotificationSemantic("com.bank.app", "a debit over 500 yuan"),
        )
        for (leaf in leaves) {
            assertEquals(leaf, ConditionSpec.decode(leaf.encode()))
        }
    }

    @Test
    fun `AllOf and AnyOf round trip, including one level of nesting`() {
        val tree = ConditionSpec.AllOf(
            listOf(
                ConditionSpec.BatteryBelow(20),
                ConditionSpec.AnyOf(
                    listOf(
                        ConditionSpec.WifiSsidChanged("home"),
                        ConditionSpec.WifiSsidChanged("office"),
                    ),
                ),
            ),
        )
        assertEquals(tree, ConditionSpec.decode(tree.encode()))
    }

    @Test
    fun `decode is null for malformed or unknown input`() {
        assertNull(ConditionSpec.decode(null))
        assertNull(ConditionSpec.decode(""))
        assertNull(ConditionSpec.decode("not json"))
        assertNull(ConditionSpec.decode("""{"type":"NoSuchLeaf"}"""))
        assertNull(ConditionSpec.decode("""{"type":"AllOf","children":[]}"""))
        assertNull(ConditionSpec.decode("""{"type":"BatteryBelow"}""")) // missing percent
    }

    @Test
    fun `leafId is stable and shared by structurally identical leaves across tasks`() {
        val a = ConditionSpec.BatteryBelow(20)
        val b = ConditionSpec.BatteryBelow(20)
        val c = ConditionSpec.BatteryBelow(21)
        assertEquals(a.leafId(), b.leafId())
        assertTrue(a.leafId() != c.leafId())
    }

    @Test
    fun `collectLeaves flattens nested combinators`() {
        val tree = ConditionSpec.AllOf(
            listOf(
                ConditionSpec.BatteryBelow(20),
                ConditionSpec.AnyOf(listOf(ConditionSpec.WifiSsidChanged("home"), ConditionSpec.NotificationKeyword(null, "x"))),
            ),
        )
        val leaves = tree.collectLeaves()
        assertEquals(3, leaves.size)
        assertTrue(leaves.any { it is ConditionSpec.BatteryBelow })
        assertTrue(leaves.any { it is ConditionSpec.WifiSsidChanged })
        assertTrue(leaves.any { it is ConditionSpec.NotificationKeyword })
    }

    // -- ScheduledConditionEvaluator.evaluate() pure logic (PLAN sec.8 item 8) --

    @Test
    fun `evaluate - bare continuous leaf reads straight from snapshot`() {
        val spec = ConditionSpec.BatteryBelow(20)
        assertFalse(ScheduledConditionEvaluator.evaluate(spec, emptyMap(), null))
        assertTrue(ScheduledConditionEvaluator.evaluate(spec, mapOf(spec.leafId() to true), null))
    }

    @Test
    fun `evaluate - event leaf is true only when it is the fired leaf`() {
        val spec = ConditionSpec.NotificationKeyword(null, "debit")
        assertFalse(ScheduledConditionEvaluator.evaluate(spec, emptyMap(), null))
        assertFalse(ScheduledConditionEvaluator.evaluate(spec, emptyMap(), "some-other-leaf-id"))
        assertTrue(ScheduledConditionEvaluator.evaluate(spec, emptyMap(), spec.leafId()))
    }

    @Test
    fun `evaluate - AllOf all continuous true`() {
        val battery = ConditionSpec.BatteryBelow(20)
        val wifi = ConditionSpec.WifiSsidChanged("home")
        val spec = ConditionSpec.AllOf(listOf(battery, wifi))
        val fullTrue = mapOf(battery.leafId() to true, wifi.leafId() to true)
        val partial = mapOf(battery.leafId() to true, wifi.leafId() to false)
        assertTrue(ScheduledConditionEvaluator.evaluate(spec, fullTrue, null))
        assertFalse(ScheduledConditionEvaluator.evaluate(spec, partial, null))
        assertFalse(ScheduledConditionEvaluator.evaluate(spec, emptyMap(), null))
    }

    @Test
    fun `evaluate - AnyOf mixes continuous and event leaves freely`() {
        val battery = ConditionSpec.BatteryBelow(20)
        val keyword = ConditionSpec.NotificationKeyword(null, "debit")
        val spec = ConditionSpec.AnyOf(listOf(battery, keyword))
        // Neither true.
        assertFalse(ScheduledConditionEvaluator.evaluate(spec, emptyMap(), null))
        // Only the continuous leaf true.
        assertTrue(ScheduledConditionEvaluator.evaluate(spec, mapOf(battery.leafId() to true), null))
        // Only the event leaf fired (continuous leaf false/absent).
        assertTrue(ScheduledConditionEvaluator.evaluate(spec, emptyMap(), keyword.leafId()))
    }

    @Test
    fun `evaluate - AllOf mixing continuous and event is true only at the event instant`() {
        // PLAN sec.8 item 7: "a notification containing bank AND battery below 20%".
        val keyword = ConditionSpec.NotificationKeyword(null, "bank")
        val battery = ConditionSpec.BatteryBelow(20)
        val spec = ConditionSpec.AllOf(listOf(keyword, battery))

        // Battery above threshold when the matching notification arrives -> false.
        assertFalse(ScheduledConditionEvaluator.evaluate(spec, mapOf(battery.leafId() to false), keyword.leafId()))
        // Battery below threshold -> true, exactly at the event's instant.
        assertTrue(ScheduledConditionEvaluator.evaluate(spec, mapOf(battery.leafId() to true), keyword.leafId()))
        // Battery below threshold but NO notification event this instant -> false
        // (there is no "stays true because the event already happened" memory).
        assertFalse(ScheduledConditionEvaluator.evaluate(spec, mapOf(battery.leafId() to true), null))
    }

    // -- Edge-triggered firing via onContinuousLeafChanged (PLAN sec.8 item 6) --

    @Test
    fun `AllOf of two continuous leaves fires exactly once regardless of arrival order`() {
        val battery = ConditionSpec.BatteryBelow(20)
        val wifi = ConditionSpec.WifiSsidChanged("home")
        val spec = ConditionSpec.AllOf(listOf(battery, wifi))
        val task = conditionalTask("order-a", spec)
        ScheduledConditionEvaluator.primeTask(task)

        var fireCount = 0
        val onFire: (ScheduledTask, Boolean) -> Unit = { _, _ -> fireCount++ }

        // Wi-Fi connects first, then battery drops -- fires once, on the second update.
        ScheduledConditionEvaluator.onContinuousLeafChanged(wifi.leafId(), true, listOf(task), onFire)
        assertEquals(0, fireCount)
        ScheduledConditionEvaluator.onContinuousLeafChanged(battery.leafId(), true, listOf(task), onFire)
        assertEquals(1, fireCount)
        // A further unrelated re-report of an already-true leaf must not re-fire.
        ScheduledConditionEvaluator.onContinuousLeafChanged(wifi.leafId(), true, listOf(task), onFire)
        assertEquals(1, fireCount)
    }

    @Test
    fun `AllOf of two continuous leaves fires once with the opposite arrival order too`() {
        val battery = ConditionSpec.BatteryBelow(20)
        val wifi = ConditionSpec.WifiSsidChanged("home")
        val spec = ConditionSpec.AllOf(listOf(battery, wifi))
        val task = conditionalTask("order-b", spec)
        ScheduledConditionEvaluator.primeTask(task)

        var fireCount = 0
        val onFire: (ScheduledTask, Boolean) -> Unit = { _, _ -> fireCount++ }

        ScheduledConditionEvaluator.onContinuousLeafChanged(battery.leafId(), true, listOf(task), onFire)
        assertEquals(0, fireCount)
        ScheduledConditionEvaluator.onContinuousLeafChanged(wifi.leafId(), true, listOf(task), onFire)
        assertEquals(1, fireCount)
    }

    @Test
    fun `a task already satisfied when listening starts does not fire until the next transition`() {
        val battery = ConditionSpec.BatteryBelow(20)
        // Simulate the device already being below threshold before this task existed.
        ScheduledConditionEvaluator.onContinuousLeafChanged(battery.leafId(), true, emptyList()) { _, _ -> }

        val task = conditionalTask("already-true", battery)
        ScheduledConditionEvaluator.primeTask(task) // should NOT fire -- primed, not an edge.

        var fireCount = 0
        // Re-reporting the same (unchanged) true value is a no-op at the
        // ScheduledConditionTriggers layer, but even calling the evaluator
        // directly with the same value must not re-fire: priming already
        // recorded "true" as the last composed result.
        ScheduledConditionEvaluator.onContinuousLeafChanged(battery.leafId(), true, listOf(task)) { _, _ -> fireCount++ }
        assertEquals(0, fireCount)

        // It must still fire on a genuine false -> true transition after that.
        ScheduledConditionEvaluator.onContinuousLeafChanged(battery.leafId(), false, listOf(task)) { _, _ -> fireCount++ }
        ScheduledConditionEvaluator.onContinuousLeafChanged(battery.leafId(), true, listOf(task)) { _, _ -> fireCount++ }
        assertEquals(1, fireCount)
    }

    @Test
    fun `onEventLeafFired fires immediately on a true result and does not require a prior edge`() {
        val keyword = ConditionSpec.NotificationKeyword(null, "bank")
        val task = conditionalTask("event-only", keyword)
        ScheduledConditionEvaluator.primeTask(task)

        var fired: ScheduledTask? = null
        ScheduledConditionEvaluator.onEventLeafFired(task, keyword.leafId()) { fired = it }
        assertEquals(task.id, fired?.id)
    }

    @Test
    fun `onEventLeafFired does nothing for an unrelated task`() {
        val keyword = ConditionSpec.NotificationKeyword(null, "bank")
        val task = conditionalTask("event-unrelated", ConditionSpec.BatteryBelow(20))

        var fired = false
        ScheduledConditionEvaluator.onEventLeafFired(task, keyword.leafId()) { fired = true }
        assertFalse(fired)
    }
}
