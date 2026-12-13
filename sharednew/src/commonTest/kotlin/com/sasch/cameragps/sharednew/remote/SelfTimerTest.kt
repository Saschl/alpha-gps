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
    fun stoppingBeforeTheDeadlineHoldsTheShutterBack() = runTest {
        val published = mutableListOf<Int>()
        val timer = SelfTimerDelay(5, published::add, testScheduler.timeSource)
        val fired = async { timer.countDown() }
        runCurrent()
        timer.stop()
        timer.stop()
        assertFalse(fired.await())
        assertEquals(0, published.last())
        advanceTimeBy(5_000)
        assertEquals(0, published.last())
    }
}
