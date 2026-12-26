package com.openminis.app.assistant.routing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GoodNightRouteTest {
    private val router = AssistantRouter()
    private fun route(text: String): RouteDecision = router.route(text, DefaultAssistantRoutes.all)

    @Test
    fun `greeting triggers hit the local good night route`() {
        listOf(
            "晚安", "晚安！", "晚安啦", "晚安，好梦", "晚安好梦", "晚安~",
            "good night", "Good Night!", "goodnight", "night",
        ).forEach { text ->
            val d = route(text)
            assertTrue("expected local for $text, got $d", d is RouteDecision.Local)
            d as RouteDecision.Local
            assertEquals("good_night", d.capability)
            assertEquals("play", d.action)
            assertFalse(d.needsConfirmation)
            assertFalse(d.needsModelExtraction)
        }
    }

    @Test
    fun `non command mentions stay out of good night route`() {
        listOf(
            "给我讲个晚安故事",
            "晚安文案怎么写",
            "我们讨论一下晚安功能",
            "晚安模式是什么",
            "每天定时说晚安",
            "他说晚安之后就挂了电话",
        ).forEach { text ->
            val d = route(text)
            assertFalse(
                "must not trigger good_night for: $text -> $d",
                d is RouteDecision.Local && d.capability == "good_night",
            )
        }
    }

    @Test
    fun `morning brief greeting is not stolen`() {
        val d = route("早上好")
        assertTrue(d is RouteDecision.Local && d.capability == "morning_brief")
    }

    @Test
    fun `migrate from 16 adds good night once and keeps existing routes`() {
        val without = DefaultAssistantRoutes.all.filter { it.id != "life.good-night" }
        val migrated = DefaultAssistantRoutes.migrate(without, 16)
        assertEquals(1, migrated.count { it.id == "life.good-night" })

        val twice = DefaultAssistantRoutes.migrate(migrated, 16)
        assertEquals(1, twice.count { it.id == "life.good-night" })
    }

    @Test
    fun `good_night is registered as an in-process capability`() {
        assertTrue(LocalCapabilityRegistry.supports("good_night", "play"))
        assertTrue("good_night" in LocalCapabilityRegistry.inProcessCapabilities)
    }
}
