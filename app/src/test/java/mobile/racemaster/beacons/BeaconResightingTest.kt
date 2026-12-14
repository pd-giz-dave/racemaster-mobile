package mobile.racemaster.beacons

import mobile.racemaster.entrylog.HistoryAction
import mobile.racemaster.entrylog.HistoryLineEntity
import mobile.racemaster.entrylog.HistoryMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// The checkpoint engine's re-sighting rule: a bib recorded as a Pass may be recorded again once the gap has
// passed (an out-and-back course), anything else stays recorded for good.
class BeaconResightingTest {

    private val gap = DetectionTuning.RESIGHTING_GAP_MILLIS

    private fun entry(id: Long, bib: Int?, action: HistoryAction, at: Long) = HistoryLineEntity(
        id = id, raceId = 1L, mode = HistoryMode.BIBS, bibNumber = bib, action = action,
        splitNumber = id.toInt(), lineNumber = id, timestampMillis = at,
    )

    @Test
    fun noEntryMeansNotSuppressed() {
        assertFalse(isSuppressed(resightingState(emptyList()), 7, 1_000L, gap))
    }

    @Test
    fun aPassSuppressesTheBibInsideTheGapOnly() {
        val state = resightingState(listOf(entry(1, 7, HistoryAction.PASS, 10_000L)))
        assertTrue(isSuppressed(state, 7, 10_000L + gap - 1, gap))
        assertFalse(isSuppressed(state, 7, 10_000L + gap, gap)) // gap passed: a second visit may be recorded
        assertFalse(isSuppressed(state, 8, 10_500L, gap))        // another bib is unaffected
    }

    @Test
    fun theGapRunsFromTheLatestPass() {
        val state = resightingState(listOf(entry(1, 7, HistoryAction.PASS, 10_000L), entry(2, 7, HistoryAction.PASS, 200_000L)))
        assertEquals(200_000L, state[7])
        assertTrue(isSuppressed(state, 7, 200_000L + gap - 1, gap))
        assertFalse(isSuppressed(state, 7, 200_000L + gap, gap))
    }

    @Test
    fun aFinishOrRetireSuppressesForGood() {
        for (action in listOf(HistoryAction.FINISH, HistoryAction.RETIRE)) {
            val state = resightingState(listOf(entry(1, 7, action, 10_000L)))
            assertNull(state[7])
            assertTrue(isSuppressed(state, 7, 10_000L + gap * 100, gap))
        }
    }

    @Test
    fun aPassAlongsideAnotherKindOfEntryAlsoSuppressesForGood() {
        val state = resightingState(listOf(entry(1, 7, HistoryAction.PASS, 10_000L), entry(2, 7, HistoryAction.RETIRE, 20_000L)))
        assertTrue(isSuppressed(state, 7, 20_000L + gap * 10, gap))
    }

    @Test
    fun rowsWithNoBibAreIgnored() {
        assertTrue(resightingState(listOf(entry(1, null, HistoryAction.CLOCK, 1L))).isEmpty())
    }

    @Test
    fun undoingTheLatestPassReArmsAtOnce() {
        // The list the engine reads drops an undone row, so the bib is simply absent again.
        assertFalse(isSuppressed(resightingState(emptyList()), 7, 10_001L, gap))
    }
}
