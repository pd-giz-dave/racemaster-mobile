package mobile.racemaster.bibsmode

import mobile.racemaster.entrylog.EntryLogUi
import mobile.racemaster.entrylog.GoState
import mobile.racemaster.entrylog.GoTarget
import mobile.racemaster.entrylog.HistoryAction
import mobile.racemaster.entrylog.HistoryLineEntity
import mobile.racemaster.entrylog.HistoryMode
import mobile.racemaster.entrylog.LineSyncState
import mobile.racemaster.peersync.PeerSeenRecordEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PeerEntriesTest {
    private var nextId = 1L

    private fun peerRow(line: Long, action: String, bib: Int? = null, at: Long = line * 1_000) = PeerSeenRecordEntity(
        id = nextId++, raceGroupId = "g", mode = HistoryMode.BIBS, originDeviceId = "wren", originDeviceName = "wily-wren",
        lineNumber = line, action = action, bibNumber = bib, timestampMillis = at,
    )

    private fun own(id: Long, bib: Int?, type: HistoryAction) = EntryLogUi(id, bib, null, type, null, emptyList(), LineSyncState.NOT_SYNCED)

    @Test
    fun `a peer's entries are listed read-only with its name, housekeeping rows left out`() {
        val shown = peerEntries(
            listOf(peerRow(1, "Clock"), peerRow(2, "Start", 801), peerRow(3, "Location"), peerRow(4, "Seniors")),
        ).map { it.uiRow }
        assertEquals(listOf(HistoryAction.START, HistoryAction.SENIORS), shown.map { it.type })
        assertTrue(shown.all { it.origin == "wily-wren" && it.id < 0 })
        assertEquals(801, shown.first().bibNumber)
    }

    @Test
    fun `peer entries interleave with this phone's by time and never reorder its own`() {
        val local = listOf(own(10, 5, HistoryAction.START) to 5_000L, own(9, 4, HistoryAction.START) to 2_000L)
        val peer = peerEntries(listOf(peerRow(1, "Start", 801, at = 4_000), peerRow(2, "Start", 802, at = 1_000)))
        val merged = mergeNewestFirst(local, peer)
        assertEquals(listOf(5, 801, 4, 802), merged.map { it.bibNumber })
    }

    @Test
    fun `a tie goes to this phone's own row`() {
        val merged = mergeNewestFirst(listOf(own(1, 5, HistoryAction.START) to 3_000L), peerEntries(listOf(peerRow(1, "Start", 801, at = 3_000))))
        assertEquals(listOf(5, 801), merged.map { it.bibNumber })
    }

    @Test
    fun `with no peer entries the list is this phone's own`() {
        val local = listOf(own(1, 5, HistoryAction.START) to 3_000L)
        assertEquals(listOf(5), mergeNewestFirst(local, emptyList()).map { it.bibNumber })
    }

    @Test
    fun `the count adds the peer's entries but counts a bib both phones recorded once`() {
        val local = listOf(own(1, 801, HistoryAction.START), own(2, 802, HistoryAction.START))
        val peer = peerEntries(listOf(peerRow(1, "Start", 801), peerRow(2, "Start", 803), peerRow(3, "Clock")))
        assertEquals(3, combinedEntryCount(local, peer) { it != HistoryAction.CLOCK })
    }

    @Test
    fun `a bib the peer finished is not outstanding here`() {
        assertEquals(setOf(801), peerAccountedForBibs(listOf(801 to HistoryAction.FINISH, 802 to HistoryAction.START, null to HistoryAction.SENIORS)))
        assertNull(peerEntries(listOf(peerRow(1, "Ping"))).firstOrNull())
    }
}

class GoFeedbackTest {
    private val wren = "wren"
    private fun row(line: Long, action: String = "Start", ref: Long? = null) = PeerSeenRecordEntity(
        id = line, raceGroupId = "g", mode = HistoryMode.BIBS, originDeviceId = wren, originDeviceName = "wily-wren",
        lineNumber = line, action = action, bibNumber = 801, timestampMillis = line * 1_000, refLineNumber = ref,
    )

    @Test
    fun `a paired phone's start is staged until a GO row names it`() {
        val staged = peerEntries(listOf(row(5)), emptySet(), showGo = true).single().uiRow
        val goed = peerEntries(listOf(row(5)), setOf(GoTarget(wren, 5)), showGo = true).single().uiRow
        assertEquals(GoState.STAGED, staged.go)
        assertEquals(GoState.GOED, goed.go)
    }

    @Test
    fun `an edited start is still named by its root line`() {
        val shown = peerEntries(listOf(row(9, ref = 5)), setOf(GoTarget(wren, 5)), showGo = true).single()
        assertEquals(GoState.GOED, shown.uiRow.go)
    }

    @Test
    fun `nothing is shown away from the Start location or for anything but a start`() {
        assertNull(peerEntries(listOf(row(5)), emptySet(), showGo = false).single().uiRow.go)
        assertNull(peerEntries(listOf(row(5, "Finish")), emptySet(), showGo = true).single().uiRow.go)
    }

    @Test
    fun `a reflected peer start never masks this phone's own staged start`() {
        val ownStaged = historyLine(id = 7, line = 3, at = 1_000, action = HistoryAction.START)
        // The paired phone's start is newer than this phone's own, and shown in the same list.
        peerEntries(listOf(row(5)), emptySet(), showGo = true).single()
        assertEquals(GoTargetUi(7, GoTarget("hare", 3)), ownGoCandidate(ownStaged, "hare", emptySet()))
    }

    @Test
    fun `the peer pressing GO for its own start leaves this phone's start staged and GO working`() {
        val ownStaged = historyLine(id = 7, line = 3, at = 1_000, action = HistoryAction.START)
        val peerGoed = setOf(GoTarget(wren, 5))
        assertEquals(GoState.GOED, peerEntries(listOf(row(5)), peerGoed, showGo = true).single().uiRow.go)
        assertEquals(GoState.STAGED, goStateOf(HistoryAction.START, GoTarget("hare", 3), peerGoed, showGo = true))
        // The caller passes only this phone's own GO rows to ownGoCandidate, so the peer's GO cannot spend it.
        assertEquals(GoTargetUi(7, GoTarget("hare", 3)), ownGoCandidate(ownStaged, "hare", emptySet()))
    }

    @Test
    fun `once this phone has GOd its own start GO is disabled whatever the peer has staged`() {
        val ownGoed = historyLine(id = 7, line = 3, at = 1_000, action = HistoryAction.START)
        assertNull(ownGoCandidate(ownGoed, "hare", setOf(GoTarget("hare", 3))))
        // an edit echo of the same entry is still the same entry
        val echo = historyLine(id = 9, line = 8, at = 2_000, action = HistoryAction.START, ref = 3)
        assertNull(ownGoCandidate(echo, "hare", setOf(GoTarget("hare", 3))))
    }

    @Test
    fun `GO does nothing when the newest own entry is not a start`() {
        val ownFinish = historyLine(id = 8, line = 6, at = 9_000, action = HistoryAction.FINISH)
        assertNull(ownGoCandidate(ownFinish, "hare", emptySet()))
        assertNull(ownGoCandidate(null, "hare", emptySet()))
    }

    private fun historyLine(id: Long, line: Long, at: Long, action: HistoryAction, ref: Long? = null) = HistoryLineEntity(
        id = id, raceId = 1, mode = HistoryMode.BIBS, action = action, bibNumber = 801, splitNumber = null,
        lineNumber = line, refLineNumber = ref, timestampMillis = at,
    )
}
