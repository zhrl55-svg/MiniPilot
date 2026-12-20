package com.openminis.app.proactive

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TopicTrackerTest {

    private val now = 1_800_000_000_000L

    @Test
    fun `extractor skips generic titles and keeps existing topics first`() {
        val existing = listOf(
            TrackedTopic("topic:a", "Kotlin 协程", "Kotlin 协程", "s-old", now - 5 * 86_400_000L, lastCheckedAt = 123L),
        )
        val sessions = listOf(
            TopicSessionInput("s1", "新对话", "你好", now - 3_600_000L),
            TopicSessionInput("s2", null, "帮我看看 Solana 生态最近怎么样\n第二行", now - 7_200_000L),
            TopicSessionInput("s3", "Kotlin 协程", null, now - 1000L),
            TopicSessionInput("s4", "很久以前的话题", null, now - 60 * 86_400_000L),
        )
        val topics = TopicExtractor.extract(sessions, now, existing)
        assertEquals(2, topics.size)
        val kotlin = topics.first { it.id == "topic:a" }
        assertEquals(123L, kotlin.lastCheckedAt)
        val solana = topics.first { it.label.contains("Solana") }
        assertEquals("s2", solana.sourceSessionId)
        assertFalse(topics.any { it.label == "新对话" })
        assertFalse(topics.any { it.label.contains("很久以前") })
    }

    @Test
    fun `engine throttles per topic deduplicates urls and records check time`() = runBlocking {
        val topics = listOf(
            TrackedTopic("topic:a", "Solana", "Solana", "s1", now, lastCheckedAt = 0L),
            TrackedTopic("topic:b", "Rust", "Rust", "s2", now, lastCheckedAt = now - 1000L),
        )
        var calls = 0
        val first = TopicFollowUpEngine.refresh(
            topics = topics,
            existing = emptyList(),
            now = now,
            search = { query ->
                calls++
                listOf(
                    TopicSearchResult("$query 新闻一", "摘要一", "https://example.com/1", now - 1000L),
                    TopicSearchResult("$query 新闻二", null, "https://example.com/2", now - 2000L),
                )
            },
        )
        assertEquals(1, calls)
        assertEquals(1, first.checked)
        assertEquals(2, first.added)
        assertEquals(now, first.topics.first { it.id == "topic:a" }.lastCheckedAt)
        assertEquals(now - 1000L, first.topics.first { it.id == "topic:b" }.lastCheckedAt)

        // 同一话题在间隔内不会重查；强制刷新会跳过已存在的 URL 去重。
        val second = TopicFollowUpEngine.refresh(
            topics = first.topics,
            existing = first.followUps,
            now = now + 1000L,
            search = {
                calls++
                listOf(TopicSearchResult("重复", null, "https://example.com/1", now))
            },
        )
        assertEquals(1, calls)
        assertEquals(0, second.added)

        val forced = TopicFollowUpEngine.refresh(
            topics = first.topics,
            existing = first.followUps,
            now = now + 1000L,
            force = true,
            maxTopics = 1,
            search = {
                calls++
                listOf(TopicSearchResult("新内容", "新摘要", "https://example.com/3", now))
            },
        )
        assertEquals(2, calls)
        assertEquals(1, forced.added)
        assertTrue(forced.followUps.any { it.url == "https://example.com/3" })
    }

    @Test
    fun `search failure does not invent items and still records the check`() = runBlocking {
        val topics = listOf(TrackedTopic("topic:a", "冷门话题", "冷门话题", null, now))
        val outcome = TopicFollowUpEngine.refresh(
            topics = topics,
            existing = emptyList(),
            now = now,
            search = { throw IllegalStateException("offline") },
        )
        assertEquals(0, outcome.added)
        assertTrue(outcome.followUps.isEmpty())
        assertEquals(now, outcome.topics.single().lastCheckedAt)
    }

    @Test
    fun `existing topics survive when newer sessions fill the slots`() {
        val existing = (1..10).map {
            TrackedTopic("topic:e$it", "旧话题$it", "旧话题$it", null, now - it * 1000L)
        }
        val sessions = (1..10).map {
            TopicSessionInput("s$it", "新话题$it", null, now)
        }
        val topics = TopicExtractor.extract(sessions, now, existing)
        assertEquals(10, topics.size)
        assertTrue(topics.all { it.id.startsWith("topic:e") })
    }

    @Test
    fun `local follow-up links newer sessions that mention a tracked topic`() {
        val topic = TrackedTopic("topic:a", "Solana", "Solana", "s-source", now - 10_000L)
        val sessions = listOf(
            TopicSessionInput("s-source", "Solana 入门", null, now - 10_000L),
            TopicSessionInput("s-new", "Solana 生态周报", "看看 Solana 最近进展", now - 1000L),
            TopicSessionInput("s-unrelated", "晚饭吃什么", null, now - 500L),
        )
        val items = TopicLocalFollowUpBuilder.build(listOf(topic), sessions, now)
        val item = items.single()
        assertEquals("local:topic:a:s-new", item.id)
        assertEquals("s-new", item.sourceSessionId)
        assertTrue(item.title.contains("Solana 生态周报"))
        assertEquals("Solana", item.topicLabel)
    }

    @Test
    fun `topics and follow-ups round trip through json`() {
        val topics = listOf(
            TrackedTopic("topic:a", "Solana", "Solana 生态", "s1", now, 99L),
            TrackedTopic("topic:b", "Rust", "Rust", null, now - 10L, 0L),
        )
        assertEquals(topics, TopicTracker.decodeTopics(TopicTracker.encodeTopics(topics)))

        val followUps = listOf(
            TopicFollowUpInput(
                id = "f1", topicId = "topic:a", topicLabel = "Solana 生态",
                title = "新版本", detail = "摘要", url = "https://example.com",
                publishedAtMs = now, fetchedAtMs = now + 5, sourceSessionId = "s1",
            ),
        )
        assertEquals(followUps, TopicTracker.decodeFollowUps(TopicTracker.encodeFollowUps(followUps)))
        assertTrue(TopicTracker.decodeTopics("").isEmpty())
        assertTrue(TopicTracker.decodeFollowUps("not json").isEmpty())
    }
}
