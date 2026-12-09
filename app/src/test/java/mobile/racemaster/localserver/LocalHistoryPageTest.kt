package mobile.racemaster.localserver

import mobile.racemaster.mule.SyncRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalHistoryPageTest {

    private fun record(lineNumber: Long) = SyncRecord(
        action = "Finish",
        bibNumber = null,
        splitTime = 90,
        splitNumber = 1,
        lineNumber = lineNumber,
        note = null,
        timestampMillis = 0L,
    )

    private val pageSize = LocalServerTuning.HISTORY_PAGE_RECORDS

    @Test
    fun aShortHistoryIsReturnedWholeWithNothingMore() {
        val page = historyPage((1L..5L).map { record(it) }, pageSize)

        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), page.records.map { it.lineNumber })
        assertFalse(page.more)
    }

    @Test
    fun aHistoryExactlyOnePageLongHasNothingMore() {
        val page = historyPage((1L..pageSize.toLong()).map { record(it) }, pageSize)

        assertEquals(pageSize, page.records.size)
        assertFalse(page.more)
    }

    @Test
    fun oneRecordOverAPageSetsMore() {
        val page = historyPage((1L..(pageSize + 1).toLong()).map { record(it) }, pageSize)

        assertEquals(pageSize, page.records.size)
        assertTrue(page.more)
    }

    @Test
    fun aLongHistoryIsCutToOnePageOfTheLowestLinesAndSaysThereIsMore() {
        val page = historyPage((1L..400L).map { record(it) }, pageSize)

        assertEquals((1L..pageSize.toLong()).toList(), page.records.map { it.lineNumber })
        assertTrue(page.more)
    }

    @Test
    fun noHistoryIsAnEmptyPageWithNothingMore() {
        val page = historyPage(emptyList(), pageSize)

        assertTrue(page.records.isEmpty())
        assertFalse(page.more)
    }

    @Test
    fun theLowestLinesWinEvenWhenTheInputIsOutOfOrder() {
        // The web app resumes from the highest line it receives, so a page that dropped a lower
        // line in favour of a higher one would lose it for good.
        val page = historyPage(listOf(9L, 2L, 7L, 1L, 5L, 3L).map { record(it) }, 3)

        assertEquals(listOf(1L, 2L, 3L), page.records.map { it.lineNumber })
        assertTrue(page.more)
    }

    @Test
    fun followingTheMoreMarkerFromTheHighestLineReceivedDrainsABacklogWithNothingSkipped() {
        val backlog = (1L..1000L).map { record(it) }
        val received = mutableListOf<Long>()
        var since = 0L
        var pulls = 0

        // What the web app does: pull, remember the highest line, and pull again at once while `more`.
        do {
            val page = historyPage(backlog.filter { it.lineNumber > since }, pageSize)
            received += page.records.map { it.lineNumber }
            if (page.records.isNotEmpty()) since = page.records.maxOf { it.lineNumber }
            pulls++
        } while (page.more && pulls < 100)

        assertEquals((1L..1000L).toList(), received)
        assertEquals(7, pulls) // 1000 records at 150 a page
    }
}
