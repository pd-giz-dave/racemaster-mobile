package mobile.racemaster.mule

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MuleSyncPolicyTest {

    private fun record(lineNumber: Long, action: String = "Finish") = SyncRecord(
        action = action,
        bibNumber = null,
        splitTime = 90,
        splitNumber = 1,
        lineNumber = lineNumber,
        note = null,
        timestampMillis = 0L,
    )

    private fun lines(from: Long, to: Long) = (from..to).map { record(it) }

    // splitPushIntoChunks

    @Test
    fun noRecordsMakeNoChunks() {
        assertTrue(splitPushIntoChunks(emptyMap(), 150).isEmpty())
        assertTrue(splitPushIntoChunks(mapOf("quiet-thicket" to emptyList()), 150).isEmpty())
    }

    @Test
    fun aPushWithinTheCapIsOneChunkUnchanged() {
        val chunks = splitPushIntoChunks(mapOf("quiet-thicket" to lines(1, 150)), 150)

        assertEquals(1, chunks.size)
        assertEquals((1L..150L).toList(), chunks[0].getValue("quiet-thicket").map { it.lineNumber })
    }

    @Test
    fun oneRecordOverTheCapMakesASecondChunk() {
        val chunks = splitPushIntoChunks(mapOf("quiet-thicket" to lines(1, 151)), 150)

        assertEquals(listOf(150, 1), chunks.map { it.getValue("quiet-thicket").size })
    }

    @Test
    fun aDeviceSplitAcrossChunksStaysInAscendingOrderWithNothingRepeatedOrMissing() {
        val chunks = splitPushIntoChunks(mapOf("quiet-thicket" to lines(1, 400)), 150)

        assertEquals(listOf(150, 150, 100), chunks.map { it.getValue("quiet-thicket").size })
        assertEquals((1L..400L).toList(), chunks.flatMap { it.getValue("quiet-thicket") }.map { it.lineNumber })
    }

    @Test
    fun unsortedRecordsAreSentLowestLineFirst() {
        val shuffled = listOf(5L, 1L, 4L, 2L, 3L).map { record(it) }

        val chunks = splitPushIntoChunks(mapOf("quiet-thicket" to shuffled), 2)

        assertEquals(listOf(listOf(1L, 2L), listOf(3L, 4L), listOf(5L)), chunks.map { c -> c.getValue("quiet-thicket").map { it.lineNumber } })
    }

    @Test
    fun theCapCountsRecordsAcrossDevicesNotPerDevice() {
        val chunks = splitPushIntoChunks(
            mapOf("quiet-thicket" to lines(1, 100), "brave-reef" to lines(1, 100)),
            150,
        )

        assertEquals(2, chunks.size)
        assertEquals(150, chunks[0].values.sumOf { it.size })
        assertEquals(50, chunks[1].values.sumOf { it.size })
        // The second device straddles the boundary: 50 in the first chunk, 50 in the second.
        assertEquals(listOf(50, 50), chunks.map { it.getValue("brave-reef").size })
        assertEquals((1L..100L).toList(), chunks.flatMap { it["brave-reef"].orEmpty() }.map { it.lineNumber })
    }

    @Test
    fun aDevicesOpeningNewRaceLeadsItsFirstChunk() {
        // The server treats a batch holding the NewRace as a new generation and replaces what it
        // holds, so it must arrive first, with the rest merging in after it.
        val history = listOf(record(1, "NewRace")) + lines(2, 300)

        val chunks = splitPushIntoChunks(mapOf("quiet-thicket" to history.reversed()), 150)

        assertEquals("NewRace", chunks[0].getValue("quiet-thicket").first().action)
        assertTrue(chunks.drop(1).none { c -> c.values.flatten().any { it.action == "NewRace" } })
    }

    @Test
    fun everyChunkIsWithinTheCap() {
        val chunks = splitPushIntoChunks(
            mapOf("a" to lines(1, 333), "b" to lines(1, 7), "c" to lines(1, 1000)),
            150,
        )

        assertTrue(chunks.all { c -> c.values.sumOf { it.size } <= 150 })
        assertEquals(333 + 7 + 1000, chunks.sumOf { c -> c.values.sumOf { it.size } })
    }

    @Test(expected = IllegalArgumentException::class)
    fun aNonPositiveCapIsRefused() {
        splitPushIntoChunks(mapOf("quiet-thicket" to lines(1, 3)), 0)
    }

    // --- serverCheckDue: a quiet race is not asked about the server every push tick (mobile data) ---

    private val backstop = MuleTuning.SERVER_RECONCILE_BACKSTOP.inWholeMilliseconds

    @Test
    fun aRaceWithAnUnconfirmedRowIsCheckedAtOnce() {
        assertTrue(serverCheckDue(force = false, hasUnconfirmed = true, lastCheckAtMillis = 10_000L, nowMillis = 10_001L))
    }

    @Test
    fun aFullyConfirmedRaceIsLeftAloneUntilTheBackstop() {
        assertEquals(false, serverCheckDue(force = false, hasUnconfirmed = false, lastCheckAtMillis = 10_000L, nowMillis = 10_000L + backstop - 1))
        assertTrue(serverCheckDue(force = false, hasUnconfirmed = false, lastCheckAtMillis = 10_000L, nowMillis = 10_000L + backstop))
    }

    @Test
    fun aRaceNeverCheckedIsDueEvenWhenConfirmed() {
        assertTrue(serverCheckDue(force = false, hasUnconfirmed = false, lastCheckAtMillis = null, nowMillis = 1L))
    }

    @Test
    fun aForcedSyncAlwaysChecks() {
        assertTrue(serverCheckDue(force = true, hasUnconfirmed = false, lastCheckAtMillis = 10_000L, nowMillis = 10_001L))
    }
}
