package com.sasch.cameragps.sharednew.remote

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SelfTimerTest {
    @Test
    fun countdownPublishesTheSecondsLeftAndFiresAtTheDeadline() = runTest {
        val published = mutableListOf<Int>()
        val timer = SelfTimerDelay(5, published::add, testScheduler.timeSource)
        val job = launch { timer.countDown() }
        runCurrent()
        assertEquals(5, published.last())
        advanceTimeBy(2200)
        runCurrent()
        assertEquals(3, published.last())
        advanceTimeBy(2_800)
        runCurrent()
        assertTrue(job.isCompleted)
        assertEquals(0, published.last())
    }

    @Test
    fun beepOffsetsUseDoubleTimeForTheFinalTwoSeconds() {
        assertEquals(listOf(0L, 500L), selfTimerBeepOffsetsMs(1))
        assertEquals(listOf(0L, 500L, 1_000L, 1_500L), selfTimerBeepOffsetsMs(2))
        assertEquals(
            listOf(0L, 1_000L, 1_500L, 2_000L, 2_500L),
            selfTimerBeepOffsetsMs(3),
        )
    }

    @Test
    fun countdownPlaysScheduledBeepsWithoutAnExtraFinalTick() = runTest {
        val tickTimes = mutableListOf<Long>()
        val timer = SelfTimerDelay(
            5, {}, testScheduler.timeSource,
            onTick = { tickTimes += testScheduler.currentTime },
        )
        val job = launch { timer.countDown() }
        runCurrent()
        advanceTimeBy(5_000)
        runCurrent()
        assertTrue(job.isCompleted)
        assertEquals(
            listOf(0L, 1_000L, 2_000L, 3_000L, 3_500L, 4_000L, 4_500L),
            tickTimes,
        )
    }

    @Test
    fun callbackWorkDoesNotDriftBeepCadence() = runTest {
        val tickTimes = mutableListOf<Long>()
        val timer = SelfTimerDelay(
            seconds = 3,
            publish = { testScheduler.advanceTimeBy(1) }, // Simulate work on every UI poll.
            timeSource = testScheduler.timeSource,
            onTick = { tickTimes += testScheduler.currentTime },
        )
        val job = launch { timer.countDown() }
        runCurrent()
        advanceTimeBy(3_000)
        runCurrent()
        assertTrue(job.isCompleted)
        assertEquals(listOf(0L, 1_000L, 1_500L, 2_000L, 2_500L), tickTimes)
    }

    @Test
    fun stoppingBeforeTheDeadlineHoldsTheShutterBack() = runTest {
        val published = mutableListOf<Int>()
        var ticks = 0
        val timer = SelfTimerDelay(
            5, published::add, testScheduler.timeSource, onTick = { ticks++ }
        )
        val fired = async { timer.countDown() }
        runCurrent()
        assertEquals(1, ticks)
        timer.stop()
        timer.stop()
        assertFalse(fired.await())
        assertEquals(0, published.last())
        advanceTimeBy(5_000)
        assertEquals(0, published.last())
        assertEquals(1, ticks)
    }
}
