package com.openminis.app.assistant.execution

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GoodNightRoutineTest {

    private val greeting = "晚安，辛苦了一天，祝你今晚好梦，睡个好觉。"

    private fun makeHooks(
        events: MutableList<String>,
        playResults: List<MusicAttempt> = listOf(MusicAttempt("scene", "助眠", true, true)),
        failVolume: Boolean = false,
        failFirstPlay: Boolean = false,
    ): GoodNightHooks {
        var playCalls = 0
        return GoodNightHooks(
            setVolume = { pct ->
                if (failVolume) throw IllegalStateException("volume boom")
                events += "volume:$pct"
                true
            },
            playMusic = { kind, query ->
                val idx = playCalls++
                events += "music:$kind/$query"
                if (failFirstPlay && idx == 0) throw IllegalStateException("music boom")
                playResults.getOrElse(minOf(idx, playResults.lastIndex)) { playResults.last() }
            },
            scheduleStop = { ms -> events += "timer:$ms" },
            enableDnd = {
                events += "dnd"
                true
            },
        )
    }

    @Test
    fun `greeting constant is exact approved sentence`() {
        assertEquals(greeting, GoodNightRoutine.GREETING)
        assertEquals(1, GoodNightRoutine.GREETING.count { it == '。' })
    }

    @Test
    fun `executes volume music timer dnd in exact order once`() = runTest(UnconfinedTestDispatcher()) {
        val events = mutableListOf<String>()
        val routine = GoodNightRoutine(this, makeHooks(events))

        val token = routine.onGreetingReady()
        assertEquals(emptyList<String>(), events)

        routine.onGreetingFinished(token)
        advanceUntilIdle()
        assertEquals(
            listOf("volume:50", "music:scene/助眠", "timer:900000", "dnd"),
            events,
        )

        // 再次回调或推进时间都不重复执行
        routine.onGreetingFinished(token)
        advanceTimeBy(60_000)
        advanceUntilIdle()
        assertEquals(1, events.count { it == "dnd" })
        assertEquals(1, events.count { it == "volume:50" })
    }

    @Test
    fun `fallback timer runs routine if announcement callback never arrives`() = runTest(UnconfinedTestDispatcher()) {
        val events = mutableListOf<String>()
        val fallbackMs = 20_000L
        val routine = GoodNightRoutine(this, makeHooks(events), fallbackDelayMs = fallbackMs)

        routine.onGreetingReady()
        advanceTimeBy(fallbackMs - 1)
        runCurrent()
        assertEquals(emptyList<String>(), events)

        advanceTimeBy(2)
        advanceUntilIdle()
        assertEquals(
            listOf("volume:50", "music:scene/助眠", "timer:900000", "dnd"),
            events,
        )
    }

    @Test
    fun `playlist fallback chain retries while nothing starts playing`() = runTest(UnconfinedTestDispatcher()) {
        val events = mutableListOf<String>()
        val results = listOf(
            MusicAttempt("scene", "助眠", foundPlaylist = false, startedTrack = false),
            MusicAttempt("scene", "睡眠", foundPlaylist = true, startedTrack = true),
            MusicAttempt("genre", "轻音乐", foundPlaylist = true, startedTrack = true),
        )
        val routine = GoodNightRoutine(this, makeHooks(events, results))

        val token = routine.onGreetingReady()
        routine.onGreetingFinished(token)
        advanceUntilIdle()

        assertEquals(
            listOf(
                "volume:50",
                "music:scene/助眠",
                "music:scene/睡眠",
                "timer:900000",
                "dnd",
            ),
            events,
        )
    }

    @Test
    fun `once a track starts even via chart fallback do not restart with next candidate`() = runTest(UnconfinedTestDispatcher()) {
        val events = mutableListOf<String>()
        val results = listOf(
            MusicAttempt("scene", "助眠", foundPlaylist = false, startedTrack = true),
            MusicAttempt("scene", "睡眠", foundPlaylist = true, startedTrack = true),
        )
        val routine = GoodNightRoutine(this, makeHooks(events, results))

        val token = routine.onGreetingReady()
        routine.onGreetingFinished(token)
        advanceUntilIdle()

        assertEquals(
            listOf("volume:50", "music:scene/助眠", "timer:900000", "dnd"),
            events,
        )
    }

    @Test
    fun `all candidates fail to start any track still schedules safety stop timer and dnd`() = runTest(UnconfinedTestDispatcher()) {
        val events = mutableListOf<String>()
        val results = listOf(
            MusicAttempt("scene", "助眠", foundPlaylist = false, startedTrack = false),
            MusicAttempt("scene", "睡眠", foundPlaylist = false, startedTrack = false),
            MusicAttempt("genre", "轻音乐", foundPlaylist = false, startedTrack = false),
        )
        val routine = GoodNightRoutine(this, makeHooks(events, results))

        val token = routine.onGreetingReady()
        routine.onGreetingFinished(token)
        advanceUntilIdle()

        assertEquals(3, events.count { it.startsWith("music:") })
        assertEquals(listOf("timer:900000"), events.filter { it.startsWith("timer:") })
        assertEquals("dnd", events.last())
    }

    @Test
    fun `default fallback delay exceeds announce delay and announce timeout`() {
        assertTrue(GoodNightRoutine.DEFAULT_FALLBACK_DELAY_MS >= 75_000L)
    }

    @Test
    fun `superseding greeting cancels an in-flight older routine run`() = runTest(UnconfinedTestDispatcher()) {
        val events = mutableListOf<String>()
        var firstRun = true
        val hooks = GoodNightHooks(
            setVolume = { pct ->
                events += "volume:$pct"
                true
            },
            playMusic = { kind, query ->
                events += "music-start:$kind/$query"
                if (firstRun) {
                    firstRun = false
                    kotlinx.coroutines.delay(120_000)
                }
                MusicAttempt(kind, query, foundPlaylist = true, startedTrack = true)
            },
            scheduleStop = { ms -> events += "timer:$ms" },
            enableDnd = {
                events += "dnd"
                true
            },
        )
        val routine = GoodNightRoutine(this, hooks)

        val t1 = routine.onGreetingReady()
        routine.onGreetingFinished(t1)
        assertEquals(listOf("volume:50", "music-start:scene/助眠"), events)

        // 第二次晚安开始：旧执行体被取消，不能再挂 timer 或开 dnd
        val t2 = routine.onGreetingReady()
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(listOf("volume:50", "music-start:scene/助眠"), events)

        routine.onGreetingFinished(t2)
        advanceUntilIdle()
        assertEquals(2, events.count { it == "music-start:scene/助眠" })
        assertEquals(listOf("timer:900000"), events.filter { it.startsWith("timer:") })
        assertEquals(1, events.count { it == "dnd" })
    }

    @Test
    fun `newer greeting token invalidates older one`() = runTest(UnconfinedTestDispatcher()) {
        val events = mutableListOf<String>()
        val routine = GoodNightRoutine(this, makeHooks(events))

        val t1 = routine.onGreetingReady()
        val t2 = routine.onGreetingReady()
        routine.onGreetingFinished(t1)
        assertEquals(emptyList<String>(), events)

        routine.onGreetingFinished(t2)
        advanceUntilIdle()
        assertEquals(1, events.count { it == "dnd" })

        advanceTimeBy(60_000)
        advanceUntilIdle()
        assertEquals(1, events.count { it == "dnd" })
    }

    @Test
    fun `hook exceptions do not break subsequent steps`() = runTest(UnconfinedTestDispatcher()) {
        val events = mutableListOf<String>()
        val results = listOf(
            MusicAttempt("scene", "睡眠", foundPlaylist = true, startedTrack = true),
        )
        val routine = GoodNightRoutine(
            this,
            makeHooks(events, results, failVolume = true, failFirstPlay = true),
        )

        val token = routine.onGreetingReady()
        routine.onGreetingFinished(token)
        advanceUntilIdle()

        // 第一个音乐候选抛异常也继续尝试后续候选，DND 与 timer 不被打断
        assertEquals(2, events.count { it.startsWith("music:") })
        assertEquals(listOf("timer:900000"), events.filter { it.startsWith("timer:") })
        assertEquals("dnd", events.last())
    }
}
