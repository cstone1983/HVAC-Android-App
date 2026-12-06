package com.example

import com.example.api.HaAuthRefusedException
import com.example.api.PollResult
import com.example.api.StatePoller
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The REST poll on a fake clock: how often it asks Home Assistant when it is down (restarting),
 * that a refusal ends it, and that rotation, resume or a second screen never make a second loop.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StatePollerTest {

    private fun TestScope.poller(
        times: MutableList<Long>,
        result: () -> PollResult = { PollResult.OK },
        live: () -> Boolean = { false },
        canSend: () -> Boolean = { true },
        fetchTakesMs: Long = 0L
    ) = StatePoller(
        scope = backgroundScope,
        fetch = {
            times += testScheduler.currentTime
            if (fetchTakesMs > 0) delay(fetchTakesMs)
            result()
        },
        isLive = live,
        canSend = canSend,
        now = { testScheduler.currentTime }
    )

    @Test
    fun `while Home Assistant is down the poll backs off 2, 5, 15, 30, then 60 seconds`() = runTest {
        val times = mutableListOf<Long>()
        val p = poller(times, result = { PollResult.FAILED })
        p.start()
        advanceTimeBy(172_001)
        assertEquals(listOf(0L, 2_000L, 7_000L, 22_000L, 52_000L, 112_000L, 172_000L), times)
        p.stop()
    }

    @Test
    fun `it goes back to every 8 seconds once Home Assistant answers again`() = runTest {
        val times = mutableListOf<Long>()
        var calls = 0
        val p = poller(times, result = { if (++calls <= 2) PollResult.FAILED else PollResult.OK })
        p.start()
        advanceTimeBy(23_001)
        // Failed at 0 and 2 s, answered at 7 s, then every 8 s.
        assertEquals(listOf(0L, 2_000L, 7_000L, 15_000L, 23_000L), times)
        p.stop()
    }

    @Test
    fun `a refusal ends the loop after one request`() = runTest {
        val times = mutableListOf<Long>()
        val p = poller(times, result = { throw HaAuthRefusedException("refused") })
        p.start()
        advanceTimeBy(300_000)
        assertEquals(1, times.size)
        assertFalse(p.isRunning)
    }

    @Test
    fun `nothing is sent without a token`() = runTest {
        val times = mutableListOf<Long>()
        val p = poller(times, canSend = { false })
        p.start()
        advanceTimeBy(300_000)
        assertEquals(0, times.size)
        assertEquals(PollResult.STOPPED, p.fetchNow(userAsked = true))
        assertEquals(0, times.size)
    }

    @Test
    fun `starting again, or a second poller, never makes a second loop`() = runTest {
        val first = mutableListOf<Long>()
        val second = mutableListOf<Long>()
        val a = poller(first)
        val b = poller(second)
        a.start()
        runCurrent()
        a.start() // rotation / resume on the same screen
        b.start() // a second screen: takes over, the first stops
        b.start()
        advanceTimeBy(80_001)
        assertEquals(1, first.size)
        assertEquals((0..10).map { it * 8_000L }, second)
        assertFalse(a.isRunning)
        assertTrue(b.isRunning)
        assertTrue(StatePoller.anyRunning())
        b.stop()
        assertFalse(StatePoller.anyRunning())
    }

    @Test
    fun `a resume while a read is on its way does not send another`() = runTest {
        val times = mutableListOf<Long>()
        val p = poller(times, fetchTakesMs = 5_000)
        p.start()
        advanceTimeBy(1_000)
        var resumed: PollResult? = null
        backgroundScope.launch { resumed = p.fetchNow(userAsked = false) }
        runCurrent()
        assertEquals(PollResult.SKIPPED, resumed)
        assertEquals(1, times.size)
        p.stop()
    }

    @Test
    fun `during a back-off the app waits but a refresh tap is one request`() = runTest {
        val times = mutableListOf<Long>()
        val p = poller(times, result = { PollResult.FAILED })
        p.start()
        runCurrent()
        assertEquals(1, times.size)
        assertEquals(PollResult.SKIPPED, p.fetchNow(userAsked = false))
        assertEquals(1, times.size)
        assertEquals(PollResult.FAILED, p.fetchNow(userAsked = true))
        assertEquals(2, times.size)
        p.stop()
    }

    @Test
    fun `while the WebSocket is live the poll sends nothing after the first read`() = runTest {
        val times = mutableListOf<Long>()
        val p = poller(times, live = { true })
        p.start()
        advanceTimeBy(600_000)
        assertEquals(listOf(0L), times)
        p.stop()
    }
}
