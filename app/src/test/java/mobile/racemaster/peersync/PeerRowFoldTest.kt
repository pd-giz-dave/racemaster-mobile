package mobile.racemaster.peersync

import mobile.racemaster.entrylog.HistoryMode
import org.junit.Assert.assertEquals
import org.junit.Test

class PeerRowFoldTest {
    private var nextId = 1L

    private fun row(
        origin: String,
        line: Long,
        action: String,
        bib: Int? = null,
        ref: Long? = null,
        note: String? = null,
        at: Long = line * 1_000,
    ) = PeerSeenRecordEntity(
        id = nextId++, raceGroupId = "g", mode = HistoryMode.BIBS, originDeviceId = origin, originDeviceName = origin,
        lineNumber = line, action = action, bibNumber = bib, note = note, timestampMillis = at, refLineNumber = ref,
    )

    private fun lines(rows: List<PeerSeenRecordEntity>) = rows.map { it.originDeviceId to it.lineNumber }.sortedBy { it.second }

    @Test
    fun anEditEchoReplacesTheRowItEdits() {
        val folded = foldPeerRows(listOf(row("a", 1, "Location", note = "Start"), row("a", 2, "Start", 805), row("a", 3, "Start", 805, ref = 2, at = 9_000)))
        assertEquals(listOf("a" to 1L, "a" to 3L), lines(folded))
        assertEquals(9_000L, folded.single { it.lineNumber == 3L }.timestampMillis)
    }

    @Test
    fun aRetagReplacesTheOldBib() {
        val folded = foldPeerRows(listOf(row("a", 1, "Location", note = "Start"), row("a", 2, "Start", 805), row("a", 3, "Start", 806, ref = 2)))
        assertEquals(listOf(806), folded.mapNotNull { it.bibNumber })
    }

    @Test
    fun anUndoHidesTheRowItTargets() {
        val folded = foldPeerRows(listOf(row("a", 1, "Location", note = "Start"), row("a", 2, "Start", 805), row("a", 3, "Undo", ref = 2)))
        assertEquals(listOf("a" to 1L), lines(folded))
    }

    @Test
    fun onlyTheOriginsCurrentLocationIsKept() {
        val folded = foldPeerRows(
            listOf(
                row("a", 1, "Location", note = "Start"), row("a", 2, "Start", 805),
                row("a", 3, "Location", note = "Finish"), row("a", 4, "Finish", 805),
            ),
        )
        assertEquals(listOf(3L, 4L), folded.map { it.lineNumber }.sorted())
    }

    @Test
    fun aResetClosesItsVisit() {
        val folded = foldPeerRows(
            listOf(row("a", 1, "Location", note = "Start"), row("a", 2, "Start", 805), row("a", 3, "Reset", ref = 1)),
        )
        assertEquals(emptyList<PeerSeenRecordEntity>(), folded)
    }

    @Test
    fun originsAreFoldedIndependentlyEvenWhenTheirLineNumbersCollide() {
        val folded = foldPeerRows(
            listOf(
                row("a", 1, "Location", note = "Start"), row("a", 2, "Start", 805),
                row("b", 1, "Location", note = "Start"), row("b", 2, "Start", 806), row("b", 3, "Undo", ref = 2),
            ),
        )
        assertEquals(listOf(805), folded.mapNotNull { it.bibNumber })
    }

    @Test
    fun rowsWithoutReferencesFoldToThemselves() {
        val rows = listOf(row("a", 1, "Start", 801), row("a", 2, "Start", 802))
        assertEquals(listOf(1L, 2L), foldPeerRows(rows).map { it.lineNumber }.sorted())
    }

    @Test
    fun latestOriginByBibIgnoresAnUndoneEntry() {
        val rows = listOf(row("a", 1, "Location", note = "Start"), row("a", 2, "Start", 805), row("a", 3, "Undo", ref = 2))
        assertEquals(emptyMap<Int, String>(), PeerSyncRepository.latestOriginByBib(rows))
    }
}
