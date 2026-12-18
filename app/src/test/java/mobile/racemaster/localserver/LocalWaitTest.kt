package mobile.racemaster.localserver

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The held half of the web app's "wait" request: when it answers at once, when it waits for a new line, and
 *  when it gives up. Runs on virtual time, so a 10 s hold costs nothing. */
@OptIn(ExperimentalCoroutinesApi::class)
class LocalWaitTest {

    @Test
    fun answersAtOnceWhenTheRaceIsAlreadyPastSince() = runTest {
        val maxLine = MutableStateFlow<Long?>(7L)

        assertTrue(waitForNewLines(maxLine, since = 5L, holdMs = 10_000L))
        assertEquals(0L, testScheduler.currentTime) // no waiting at all
    }

    @Test
    fun waitsThenWakesWhenALineIsWritten() = runTest {
        val maxLine = MutableStateFlow<Long?>(5L)
        var woke = false
        val waiter = launch { woke = waitForNewLines(maxLine, since = 5L, holdMs = 10_000L) }

        testScheduler.advanceTimeBy(3_000L)
        assertFalse(woke) // still held, nothing new

        maxLine.value = 6L // the Close phone writes a CLOSE row
        testScheduler.runCurrent()
        waiter.join()

        assertTrue(woke)
        assertEquals(3_000L, testScheduler.currentTime) // woke when written, not when the hold ran out
    }

    @Test
    fun givesUpEmptyWhenTheHoldRunsOut() = runTest {
        val maxLine = MutableStateFlow<Long?>(5L)

        assertFalse(waitForNewLines(maxLine, since = 5L, holdMs = 10_000L))
        assertEquals(10_000L, testScheduler.currentTime)
    }

    @Test
    fun aRaceWithNoLinesYetIsNotAheadOfAnything() = runTest {
        val maxLine = MutableStateFlow<Long?>(null)

        assertFalse(waitForNewLines(maxLine, since = 0L, holdMs = 2_000L))
    }

    @Test
    fun aLineAtOrBelowSinceDoesNotWakeIt() = runTest {
        val maxLine = MutableStateFlow<Long?>(4L)
        var woke = false
        val waiter = launch { woke = waitForNewLines(maxLine, since = 5L, holdMs = 2_000L) }

        maxLine.value = 5L // not past since
        testScheduler.advanceTimeBy(1_000L)
        assertFalse(woke)

        waiter.join()
        assertFalse(woke) // timed out
    }

    @Test
    fun theHoldIsClampedToTheTuningBounds() {
        assertEquals(LocalServerTuning.WAIT_DEFAULT_HOLD_MS, clampWaitHoldMs(null))
        assertEquals(LocalServerTuning.WAIT_MIN_HOLD_MS, clampWaitHoldMs(0L))
        assertEquals(LocalServerTuning.WAIT_MIN_HOLD_MS, clampWaitHoldMs(-5L))
        assertEquals(LocalServerTuning.WAIT_MAX_HOLD_MS, clampWaitHoldMs(10_000_000L))
        assertEquals(10_000L, clampWaitHoldMs(10_000L))
    }
}
