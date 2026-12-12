package tech.tequity.record.recorder.service

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HeartbeatSchedulerTest {

    @Test
    fun `scheduler invokes callback at least twice over 70 seconds of virtual time`() = runTest {
        var count = 0
        val scheduler = HeartbeatScheduler(intervalMs = 30_000, clock = { testScheduler.currentTime }, scope = this)
        scheduler.start { count++ }
        advanceTimeBy(70_000)
        assertTrue(count >= 2)
        scheduler.stop()
    }

    @Test
    fun `scheduler stop halts further ticks`() = runTest {
        var count = 0
        val scheduler = HeartbeatScheduler(intervalMs = 10_000, clock = { testScheduler.currentTime }, scope = this)
        scheduler.start { count++ }
        advanceTimeBy(15_000)
        scheduler.stop()
        val countAfterStop = count
        advanceTimeBy(50_000)
        assertEquals(countAfterStop, count)
    }
}
