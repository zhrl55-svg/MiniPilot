package com.openminis.app.assistant.routing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MorningBriefRouteTest {
    private val router = AssistantRouter()
    private fun route(text: String): RouteDecision = router.route(text, DefaultAssistantRoutes.all)

    @Test
    fun `greeting trigger words hit the local morning brief route`() {
        listOf("早上好", "早上好！", "早间播报", "早安", "晨报").forEach { text ->
            val d = route(text)
            assertTrue("expected local for $text, got $d", d is RouteDecision.Local)
            d as RouteDecision.Local
            assertEquals("morning_brief", d.capability)
            assertEquals("play", d.action)
            assertFalse(d.needsConfirmation)
            assertFalse(d.needsModelExtraction)
        }
    }

    @Test
    fun `discussion sentences stay in the cloud`() {
        listOf(
            "早上好，帮我写个晨报文案",
            "我们讨论一下晨报功能",
            "每天定时发早间播报的方案",
        ).forEach { text ->
            val d = route(text)
            assertFalse("must stay on cloud: $text -> $d", d is RouteDecision.Local && d.capability == "morning_brief")
        }
    }

    @Test
    fun `news and weather routes are not stolen`() {
        val news = route("今天有什么科技新闻") as RouteDecision.Local
        assertEquals("news_search", news.capability)
        val weather = route("今天天气怎么样") as RouteDecision.Local
        assertEquals("weather", weather.capability)
    }
}
