package mobile.racemaster.progress

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import mobile.racemaster.mule.ProgressPayload
import mobile.racemaster.serversync.MuleSyncClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// A plain in-memory stand-in for the real Room DAO — this module has no Robolectric (see
// app/build.gradle.kts), so a real Room database isn't available under plain JUnit; this is
// enough to exercise ProgressRepository's own write-through/read logic without one.
private class FakeProgressDao : ProgressDao {
    private val rows = MutableStateFlow<Map<Long, ProgressEntity>>(emptyMap())
    val logs = mutableMapOf<Pair<Long, String>, ProgressLogEntity>()

    override suspend fun upsert(entity: ProgressEntity) {
        rows.value = rows.value + (entity.raceId to entity)
    }

    override suspend fun getByRaceId(raceId: Long): ProgressEntity? = rows.value[raceId]

    override fun observeByRaceId(raceId: Long): Flow<ProgressEntity?> = rows.map { it[raceId] }

    override fun observeAll(): Flow<List<ProgressEntity>> = rows.map { it.values.sortedByDescending { e -> e.storedAtMillis } }

    override suspend fun deleteByRaceId(raceId: Long) {
        rows.value = rows.value - raceId
    }

    override suspend fun getLogs(raceId: Long): List<ProgressLogEntity> = logs.filterKeys { it.first == raceId }.values.toList()

    override suspend fun upsertLogs(entities: List<ProgressLogEntity>) {
        for (e in entities) logs[e.raceId to e.author] = e
    }

    override suspend fun deleteLogs(raceId: Long) {
        logs.keys.removeAll { it.first == raceId }
    }
}

// See FakeProgressDao's own doc for why this stand-in exists at all.
private class FakeTargetedProgressDao : TargetedProgressDao {
    private val rows = mutableMapOf<String, TargetedProgressEntity>()

    override suspend fun upsert(entity: TargetedProgressEntity) {
        rows[entity.targetDeviceId] = entity
    }

    override suspend fun getByTarget(targetDeviceId: String): TargetedProgressEntity? = rows[targetDeviceId]

    override suspend fun deleteByTarget(targetDeviceId: String) {
        rows.remove(targetDeviceId)
    }

    override suspend fun deleteViaTargets() {
        rows.keys.removeAll { "~via~" in it }
    }
}

private const val A = "aaaa0001"
private const val B = "bbbb0002"

private fun str(s: String) = JsonPrimitive(s)

private fun rec(line: Long, stamp: Long, bib: Int, vararg set: Pair<String, JsonPrimitive>) =
    ProgressRecord(line, stamp, bib, set = set.toMap())

private fun header(line: Long = 1) = rec(
    line, 1000 + line, PROGRESS_HEADER_BIB,
    "raceName" to str("Test Race"), "raceDate" to str("23/08/2026"), "course" to str("Seniors"), "timingMethod" to str("Beacons"),
)

/** A page of author [author]'s lines [from]+1.. : the header, then runners with the given bibs. */
private fun pageOf(author: String = A, from: Long = 0, vararg bibs: Int, beacons: Map<Int, Int> = emptyMap()): ProgressPage {
    val records = mutableListOf<ProgressRecord>()
    var line = from
    if (from == 0L) records += header(++line)
    for (bib in bibs) {
        line++
        records += if (bib in beacons) rec(line, 1000 + line, bib, "name" to str("Runner $bib"), "beaconNumber" to JsonPrimitive(beacons.getValue(bib)))
        else rec(line, 1000 + line, bib, "name" to str("Runner $bib"))
    }
    return ProgressPage(author, from, line, records)
}

// refreshFromServer's own network leg (constructing a live MuleSyncClient call) is deliberately
// not exercised here — no MuleSyncClientTest.kt exists in this codebase either. receivePages is
// what every transport funnels through, so this is exact coverage of the shared path.
class ProgressRepositoryTest {
    private val dao = FakeProgressDao()
    private val targetedDao = FakeTargetedProgressDao()
    private val repository = ProgressRepository(MuleSyncClient(), dao, targetedDao)

    @Test
    fun receivedPagesGiveTheCursorForThatRaceOnly() = runTest {
        repository.receivePages(1L, "race-a", listOf(pageOf(bibs = intArrayOf(1, 2))))

        assertEquals("$A.3", repository.vectorTextFor(1L))
        assertEquals("", repository.vectorTextFor(2L))
        assertEquals("", repository.vectorTextFor(null))
    }

    @Test
    fun nothingStoredMeansAnEmptyCursor() {
        assertEquals("", repository.vectorTextFor(1L))
    }

    @Test
    fun theViewIsFoldedFromTheLogsAndCarriesTheHeader() = runTest {
        repository.receivePages(1L, "race-a", listOf(pageOf(bibs = intArrayOf(2, 1))))

        val stored = repository.getStored(1L)!!
        assertEquals("race-a", stored.raceLabel)
        assertEquals("Test Race", stored.raceName)
        assertEquals("Seniors", stored.course)
        assertEquals("Beacons", stored.timingMethod)
        assertEquals(listOf(1, 2), stored.entries.map { it.bibNumber })
    }

    @Test
    fun aSecondPageContinuesTheLogAndAnOverlappingResendIsHarmless() = runTest {
        repository.receivePages(1L, "race-a", listOf(pageOf(bibs = intArrayOf(1, 2))))
        val next = ProgressPage(A, 3, 5, listOf(rec(4, 2000, 3, "name" to str("Runner 3")), rec(5, 2001, 4, "name" to str("Runner 4"))))

        val out = repository.receivePages(1L, "race-a", listOf(next))
        assertEquals(2, out.applied)
        val resend = repository.receivePages(1L, "race-a", listOf(next))
        assertEquals(0, resend.applied)
        assertEquals("$A.5", repository.vectorTextFor(1L))
        assertEquals(4, repository.getStored(1L)!!.entries.size)
    }

    @Test
    fun aPageThatWouldLeaveAHoleIsRejectedAndTheCursorStays() = runTest {
        repository.receivePages(1L, "race-a", listOf(pageOf(bibs = intArrayOf(1))))
        val hole = ProgressPage(A, 9, 10, listOf(rec(10, 3000, 9, "name" to str("x"))))

        val out = repository.receivePages(1L, "race-a", listOf(hole))

        assertEquals(1, out.rejected)
        assertEquals("$A.2", repository.vectorTextFor(1L))
        assertEquals(listOf(1), repository.getStored(1L)!!.entries.map { it.bibNumber })
    }

    @Test
    fun twoAuthorsMergeIntoOneView() = runTest {
        repository.receivePages(1L, "race-a", listOf(pageOf(A, 0, 1, 2)))
        repository.receivePages(1L, "race-a", listOf(ProgressPage(B, 0, 1, listOf(rec(1, 9000, 1, "name" to str("Renamed"))))))

        assertEquals("Renamed", repository.getStored(1L)!!.entries.first { it.bibNumber == 1 }.name)
        assertEquals("$A.3,$B.1", repository.vectorTextFor(1L))
    }

    @Test
    fun theCursorReportedIsCappedToTheFirstAuthorsInTheOrderASenderPagesThem() {
        val many = (1..9).associate { "aaaa000$it" to it.toLong() }
        val reported = parseVector(reportedVectorText(many))
        assertEquals(ProgressTuning.MAX_REPORTED_AUTHORS, reported.size)
        assertEquals(many.keys.sorted().take(ProgressTuning.MAX_REPORTED_AUTHORS).toSet(), reported.keys)
    }

    // A peer holding four authors reports three; a sender that took that at face value paged the
    // fourth author's first 25 pages to it on every visit (seen on real phones).
    @Test
    fun aPeerReportAtTheCapKeepsWhatWasRememberedOfTheAuthorsItLeftOut() {
        val reported = mapOf("aaaa0001" to 10L, "aaaa0002" to 20L, "aaaa0003" to 30L)
        val remembered = mapOf("aaaa0001" to 5L, "aaaa0003" to 25L, "aaaa0004" to 520L, "aaaa0009" to 7L)

        val peer = peerVectorFrom(reported, remembered)

        assertEquals(mapOf("aaaa0001" to 10L, "aaaa0002" to 20L, "aaaa0003" to 30L, "aaaa0004" to 520L, "aaaa0009" to 7L), peer)
    }

    @Test
    fun aCompleteReportStandsAloneSoAPeerThatLostItsLogsIsNotCreditedWithThem() {
        val reported = mapOf("aaaa0002" to 4L)
        val remembered = mapOf("aaaa0001" to 900L, "aaaa0002" to 100L, "aaaa0005" to 900L)

        assertEquals(reported, peerVectorFrom(reported, remembered))
        assertEquals(emptyMap<String, Long>(), peerVectorFrom(emptyMap(), remembered))
    }

    @Test
    fun anAuthorSortingBeforeTheLastReportedOneIsNeverCarriedOver() {
        // Truncation keeps the first authors in sorted order, so aaaa0001 cannot have been cut off:
        // a peer at the cap that does not list it does not hold it any more.
        val reported = mapOf("aaaa0002" to 1L, "aaaa0003" to 1L, "aaaa0004" to 1L)
        val remembered = mapOf("aaaa0001" to 50L, "aaaa0005" to 60L)

        assertEquals(mapOf("aaaa0002" to 1L, "aaaa0003" to 1L, "aaaa0004" to 1L, "aaaa0005" to 60L), peerVectorFrom(reported, remembered))
    }

    @Test
    fun clearIfRaceChangedWipesTheLiveCopyWhenTheActiveRaceDiffers() = runTest {
        repository.receivePages(1L, "race-a", listOf(pageOf(bibs = intArrayOf(1))))

        repository.clearIfRaceChanged(activeRaceId = 2L)

        assertEquals("", repository.vectorTextFor(1L))
        assertNull(repository.current.value)
    }

    @Test
    fun clearIfRaceChangedLeavesTheLiveCopyWhenTheActiveRaceStillMatches() = runTest {
        repository.receivePages(1L, "race-a", listOf(pageOf(bibs = intArrayOf(1))))

        repository.clearIfRaceChanged(activeRaceId = 1L)

        assertEquals("$A.2", repository.vectorTextFor(1L))
    }

    @Test
    fun clearIfRaceChangedNeverTouchesTheRoomBackedStore() = runTest {
        repository.receivePages(1L, "race-a", listOf(pageOf(bibs = intArrayOf(1))))

        repository.clearIfRaceChanged(activeRaceId = 2L)

        assertEquals(listOf(1), repository.getStored(1L)!!.entries.map { it.bibNumber })
    }

    @Test
    fun theCursorSurvivesAnAppRestartViaHeldFor() = runTest {
        repository.receivePages(1L, "race-a", listOf(pageOf(bibs = intArrayOf(1, 2))))

        val restarted = ProgressRepository(MuleSyncClient(), dao, targetedDao)
        assertEquals("", restarted.vectorTextFor(1L))
        val held = restarted.heldFor(1L, "race-a")!!
        assertEquals(mapOf(A to 3L), held.vector)
        assertEquals("$A.3", restarted.vectorTextFor(1L))
    }

    @Test
    fun heldForIgnoresLogsStoredUnderADifferentLabelOrRace() = runTest {
        repository.receivePages(1L, "race-a", listOf(pageOf(bibs = intArrayOf(1))))

        val restarted = ProgressRepository(MuleSyncClient(), dao, targetedDao)
        assertNull(restarted.heldFor(1L, "race-adopted-into"))
        assertNull(restarted.heldFor(2L, "race-a"))
    }

    @Test
    fun adoptingTheRaceIntoANewLabelDropsTheOldLogsInsteadOfMixingThem() = runTest {
        repository.receivePages(1L, "temporary-name", listOf(pageOf(A, 0, 1, 2)))

        repository.receivePages(1L, "the-real-race", listOf(pageOf(B, 0, 7)))

        assertEquals("$B.2", repository.vectorTextFor(1L))
        assertEquals(listOf(7), repository.getStored(1L)!!.entries.map { it.bibNumber })
        assertEquals("the-real-race", repository.getStored(1L)!!.raceLabel)
        assertEquals(listOf(B), dao.logs.keys.map { it.second })
    }

    @Test
    fun aRejectedFirstPageUnderANewLabelStillLeavesNoStaleCursorBehind() = runTest {
        repository.receivePages(1L, "temporary-name", listOf(pageOf(A, 0, 1, 2)))
        val hole = ProgressPage(B, 5, 6, listOf(rec(6, 9000, 1, "name" to str("x"))))

        repository.receivePages(1L, "the-real-race", listOf(hole))

        assertEquals("", repository.vectorTextFor(1L))
        assertNull(repository.getStored(1L))
        assertTrue(dao.logs.isEmpty())
    }

    @Test
    fun receivingStoresBothTheLogsAndTheView() = runTest {
        repository.receivePages(1L, "race-a", listOf(pageOf(bibs = intArrayOf(1))))

        assertEquals(setOf(1L to A), dao.logs.keys)
        assertEquals(2L, dao.logs.getValue(1L to A).upTo)
        assertEquals("race-a", dao.getByRaceId(1L)?.raceLabel)
    }

    @Test
    fun observeStoredListsEveryRaceEverStored() = runTest {
        repository.receivePages(1L, "race-a", listOf(pageOf(bibs = intArrayOf(1))))
        repository.receivePages(2L, "race-b", listOf(pageOf(bibs = intArrayOf(1))))

        assertEquals(setOf("race-a", "race-b"), repository.observeStored().first().map { it.raceLabel }.toSet())
    }

    @Test
    fun getStoredReturnsNullForARaceNeverStored() = runTest {
        assertNull(repository.getStored(99L))
    }

    @Test
    fun deleteRemovesLogsViewAndTheLiveCopyOfTheActiveRace() = runTest {
        repository.receivePages(1L, "race-a", listOf(pageOf(bibs = intArrayOf(1))))

        repository.delete(1L)

        assertNull(repository.getStored(1L))
        assertTrue(dao.logs.isEmpty())
        assertNull(repository.current.value)
        assertEquals("", repository.vectorTextFor(1L))
    }

    @Test
    fun deletingADifferentRaceLeavesTheLiveCopyAlone() = runTest {
        repository.receivePages(1L, "race-a", listOf(pageOf(bibs = intArrayOf(1))))
        repository.receivePages(2L, "race-b", listOf(pageOf(bibs = intArrayOf(1))))

        repository.delete(1L)

        assertEquals(2L, repository.current.value?.raceId)
    }

    // ---- targeted-relay inbox ----

    private fun targeted(pages: List<ProgressPage>, targetRaceLabel: String? = null) =
        ProgressPayload(pages = pages, targetDeviceId = "device-b", targetRaceLabel = targetRaceLabel)

    @Test
    fun cacheTargetedProgressThenPendingReturnsItForThatTargetOnly() = runTest {
        repository.cacheTargetedProgress("device-b", targeted(listOf(pageOf(bibs = intArrayOf(1)))))

        assertEquals(1, repository.pendingTargetedProgress("device-b", maxAgeDays = 2)?.pages?.size)
        assertNull(repository.pendingTargetedProgress("device-c", maxAgeDays = 2))
    }

    @Test
    fun purgingDropsProgressAnEarlierBuildCachedForAStagedCopyAndKeepsRealTargets() = runTest {
        targetedDao.upsert(TargetedProgressEntity(targetDeviceId = "wren-id~via~hare-id", payloadJson = "{}", receivedAtMillis = System.currentTimeMillis()))
        repository.cacheTargetedProgress("device-b", targeted(listOf(pageOf(bibs = intArrayOf(1)))))

        repository.purgeViaTargets()

        assertNull(repository.pendingTargetedProgress("wren-id~via~hare-id", maxAgeDays = 2))
        assertEquals(1, repository.pendingTargetedProgress("device-b", maxAgeDays = 2)?.pages?.size)
    }

    @Test
    fun twoPagesCachedForTheSameTargetBeforeHandoffAreJoinedNotReplaced() = runTest {
        repository.cacheTargetedProgress("device-b", targeted(listOf(pageOf(bibs = intArrayOf(1, 2)))))
        repository.cacheTargetedProgress(
            "device-b", targeted(listOf(ProgressPage(A, 3, 4, listOf(rec(4, 5000, 3, "name" to str("Runner 3")))))),
        )

        val waiting = repository.pendingTargetedProgress("device-b", maxAgeDays = 2)!!
        val page = waiting.pages.single()
        assertEquals(0L, page.from)
        assertEquals(4L, page.upTo)
        // and the joined page applies cleanly on an empty receiver
        assertEquals(0, applyPages(emptyMap(), waiting.pages).rejected)
    }

    @Test
    fun aTargetedPayloadForADifferentAdoptionReplacesTheWaitingOneInsteadOfMerging() = runTest {
        repository.cacheTargetedProgress("device-b", targeted(listOf(pageOf(A, 0, 1)), targetRaceLabel = "race-one"))
        repository.cacheTargetedProgress("device-b", targeted(listOf(pageOf(B, 0, 9)), targetRaceLabel = "race-two"))

        val waiting = repository.pendingTargetedProgress("device-b", maxAgeDays = 2)!!
        assertEquals("race-two", waiting.targetRaceLabel)
        assertEquals(listOf(B), waiting.pages.map { it.author })
    }

    @Test
    fun replaceTargetedProgressKeepsJustWhatIsStillToBeDelivered() = runTest {
        repository.cacheTargetedProgress("device-b", targeted(listOf(pageOf(bibs = intArrayOf(1, 2)))))
        repository.replaceTargetedProgress("device-b", targeted(listOf(ProgressPage(A, 2, 3, listOf(rec(3, 1500, 2, "name" to str("Runner 2")))))))

        assertEquals(2L, repository.pendingTargetedProgress("device-b", maxAgeDays = 2)?.pages?.single()?.from)
    }

    @Test
    fun evictTargetedProgressRemovesTheCachedEntry() = runTest {
        repository.cacheTargetedProgress("device-b", targeted(listOf(pageOf(bibs = intArrayOf(1)))))

        repository.evictTargetedProgress("device-b")

        assertNull(repository.pendingTargetedProgress("device-b", maxAgeDays = 2))
    }

    @Test
    fun pendingTargetedProgressReturnsNullOnceOlderThanMaxAgeDays() = runTest {
        // Seeded directly (not via cacheTargetedProgress, which always stamps "now") with a
        // receivedAtMillis from 10 days ago — a real wall-clock-based test rather than mocking
        // isRaceStale's own clock, matching this codebase's existing staleness-test conventions.
        targetedDao.upsert(
            TargetedProgressEntity(
                targetDeviceId = "device-b",
                payloadJson = "{}",
                receivedAtMillis = System.currentTimeMillis() - 10L * 24 * 60 * 60 * 1000,
            ),
        )

        assertNull(repository.pendingTargetedProgress("device-b", maxAgeDays = 2))
    }

    @Test
    fun evictingAnUncachedTargetIsANoOp() = runTest {
        repository.evictTargetedProgress("never-cached")

        assertNull(repository.pendingTargetedProgress("never-cached", maxAgeDays = 2))
    }

    // getBibForBeacon — the beacon-detection plan's own bib-lookup piggybacked on this existing
    // progress-propagation data (see ProgressEntry.beaconNumber's own doc), not a new store.

    @Test
    fun getBibForBeaconResolvesTheBibPairedToThatBeaconNumber() = runTest {
        repository.receivePages(1L, "race-a", listOf(pageOf(bibs = intArrayOf(101, 102), beacons = mapOf(101 to 7, 102 to 12))))

        assertEquals(101, repository.getBibForBeacon(raceId = 1L, beaconNumber = 7))
        assertEquals(102, repository.getBibForBeacon(raceId = 1L, beaconNumber = 12))
    }

    @Test
    fun getBibForBeaconReturnsNullWhenNoEntryIsPairedToThatBeaconNumber() = runTest {
        repository.receivePages(1L, "race-a", listOf(pageOf(bibs = intArrayOf(101), beacons = mapOf(101 to 7))))

        assertNull(repository.getBibForBeacon(raceId = 1L, beaconNumber = 999))
    }

    @Test
    fun getBibForBeaconReturnsNullWhenNothingStoredForThatRace() = runTest {
        assertNull(repository.getBibForBeacon(raceId = 5L, beaconNumber = 7))
    }

    // observeIssuedBeacons — Count/Close Mode's own reactive counterpart to a one-shot
    // issuedBeacons read (see that function's own doc for the race this closes: a pull landing
    // after a subscriber's already-taken snapshot must still be noticed).

    @Test
    fun observeIssuedBeaconsEmitsAFreshListAfterAPullLandsLaterThanTheInitialSubscription() = runTest {
        val subscription = repository.observeIssuedBeacons(raceId = 1L)
        assertTrue(subscription.first().isEmpty())

        repository.receivePages(1L, "race-a", listOf(pageOf(bibs = intArrayOf(101), beacons = mapOf(101 to 7))))

        assertEquals(listOf(7), subscription.first().map { it.beaconNumber })
    }

    @Test
    fun observeIssuedBeaconsExcludesEntriesWithNoBeaconNumber() = runTest {
        repository.receivePages(1L, "race-a", listOf(pageOf(bibs = intArrayOf(101, 102), beacons = mapOf(101 to 7))))

        assertEquals(listOf(101), repository.observeIssuedBeacons(raceId = 1L).first().map { it.bibNumber })
    }
}
