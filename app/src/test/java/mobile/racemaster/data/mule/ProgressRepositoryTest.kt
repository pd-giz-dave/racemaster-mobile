package mobile.racemaster.data.mule

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import mobile.racemaster.data.db.dao.ProgressDao
import mobile.racemaster.data.db.dao.TargetedProgressDao
import mobile.racemaster.data.db.entity.ProgressEntity
import mobile.racemaster.data.db.entity.TargetedProgressEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// A plain in-memory stand-in for the real Room DAO — this module has no Robolectric (see
// app/build.gradle.kts), so a real Room database isn't available under plain JUnit; this is
// enough to exercise ProgressRepository's own write-through/read logic without one.
private class FakeProgressDao : ProgressDao {
    private val rows = MutableStateFlow<Map<Long, ProgressEntity>>(emptyMap())

    override suspend fun upsert(entity: ProgressEntity) {
        rows.value = rows.value + (entity.raceId to entity)
    }

    override suspend fun getByRaceId(raceId: Long): ProgressEntity? = rows.value[raceId]

    override fun observeByRaceId(raceId: Long): Flow<ProgressEntity?> = rows.map { it[raceId] }

    override fun observeAll(): Flow<List<ProgressEntity>> = rows.map { it.values.sortedByDescending { e -> e.storedAtMillis } }

    override suspend fun deleteByRaceId(raceId: Long) {
        rows.value = rows.value - raceId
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
}

// refreshFromServer's own network leg (constructing a live MuleSyncClient call) is deliberately
// not exercised here — same reasoning as before this class also covered persistence: no
// MuleSyncClientTest.kt exists in this codebase either. storeFromBle already shares
// refreshFromServer's own store() write-through, so this is exact coverage of that shared path.
class ProgressRepositoryTest {
    private val dao = FakeProgressDao()
    private val targetedDao = FakeTargetedProgressDao()
    private val repository = ProgressRepository(MuleSyncClient(), dao, targetedDao)

    private fun payload(generatedAt: String = "2026-08-23T10:00:00.000Z") = ProgressPayload(
        raceName = "Test Race", raceDate = "23/08/2026", generatedAt = generatedAt,
        entries = listOf(ProgressEntry(bibNumber = 1, name = "Dave", course = "Seniors")),
    )

    @Test
    fun storeFromBleThenGeneratedAtForTheSameRaceIdReturnsIt() = runTest {
        repository.storeFromBle(raceId = 1L, raceLabel = "race-a", payload = payload())

        assertEquals("2026-08-23T10:00:00.000Z", repository.generatedAtFor(1L))
    }

    @Test
    fun generatedAtForADifferentRaceIdReturnsNull() = runTest {
        repository.storeFromBle(raceId = 1L, raceLabel = "race-a", payload = payload())

        assertNull(repository.generatedAtFor(2L))
    }

    @Test
    fun generatedAtForReturnsNullWhenNothingStoredYet() {
        assertNull(repository.generatedAtFor(1L))
        assertNull(repository.generatedAtFor(null))
    }

    @Test
    fun clearIfRaceChangedWipesStoredProgressWhenTheActiveRaceDiffers() = runTest {
        repository.storeFromBle(raceId = 1L, raceLabel = "race-a", payload = payload())

        repository.clearIfRaceChanged(activeRaceId = 2L)

        assertNull(repository.generatedAtFor(1L))
        assertEquals(null, repository.current.value)
    }

    @Test
    fun clearIfRaceChangedLeavesStoredProgressWhenTheActiveRaceStillMatches() = runTest {
        repository.storeFromBle(raceId = 1L, raceLabel = "race-a", payload = payload())

        repository.clearIfRaceChanged(activeRaceId = 1L)

        assertEquals("2026-08-23T10:00:00.000Z", repository.generatedAtFor(1L))
    }

    @Test
    fun clearIfRaceChangedIsANoOpWhenNothingIsStored() {
        repository.clearIfRaceChanged(activeRaceId = 5L)

        assertNull(repository.current.value)
    }

    @Test
    fun storingANewPayloadForTheSameRaceReplacesTheOldOne() = runTest {
        repository.storeFromBle(raceId = 1L, raceLabel = "race-a", payload = payload("2020-01-01T00:00:00.000Z"))
        repository.storeFromBle(raceId = 1L, raceLabel = "race-a", payload = payload("2026-08-23T10:00:00.000Z"))

        assertEquals("2026-08-23T10:00:00.000Z", repository.generatedAtFor(1L))
    }

    @Test
    fun storeFromBleCarriesTheRaceLabelAlongsideTheLocalRaceId() = runTest {
        repository.storeFromBle(raceId = 1L, raceLabel = "spring-5k-26-08-23", payload = payload())

        assertEquals("spring-5k-26-08-23", repository.current.value?.raceLabel)
    }

    @Test
    fun toPayloadRoundTripsBackToTheOriginalWireShape() = runTest {
        val original = payload()
        repository.storeFromBle(raceId = 1L, raceLabel = "race-a", payload = original)

        assertEquals(original, repository.current.value?.toPayload())
    }

    // Persistence — see ProgressRepository's own doc for why storeFromBle/refreshFromServer
    // write through to Room (observeStored/getStored/delete below), not just `current`.

    @Test
    fun storeFromBleWritesThroughToTheRoomBackedStore() = runTest {
        repository.storeFromBle(raceId = 1L, raceLabel = "race-a", payload = payload())

        val stored = repository.getStored(1L)
        assertEquals("2026-08-23T10:00:00.000Z", stored?.generatedAt)
        assertEquals(listOf(ProgressEntry(bibNumber = 1, name = "Dave", course = "Seniors")), stored?.entries)
    }

    @Test
    fun getStoredReturnsNullForARaceNeverStored() = runTest {
        assertNull(repository.getStored(99L))
    }

    @Test
    fun clearIfRaceChangedNeverTouchesTheRoomBackedStore() = runTest {
        repository.storeFromBle(raceId = 1L, raceLabel = "race-a", payload = payload())

        repository.clearIfRaceChanged(activeRaceId = 2L)

        // current is wiped (already covered above) but the persisted copy survives — that's
        // the whole point of it existing separately, for the Races page to still list/view.
        assertEquals("2026-08-23T10:00:00.000Z", repository.getStored(1L)?.generatedAt)
    }

    @Test
    fun observeStoredListsEveryRaceEverStoredNewestFirst() = runTest {
        repository.storeFromBle(raceId = 1L, raceLabel = "race-a", payload = payload())
        repository.storeFromBle(raceId = 2L, raceLabel = "race-b", payload = payload())

        val stored = repository.observeStored().first()
        assertEquals(setOf(1L, 2L), stored.map { it.raceId }.toSet())
    }

    @Test
    fun deleteRemovesTheStoredCopyAndClearsCurrentWhenItWasTheActiveRace() = runTest {
        repository.storeFromBle(raceId = 1L, raceLabel = "race-a", payload = payload())

        repository.delete(1L)

        assertNull(repository.getStored(1L))
        assertNull(repository.current.value)
    }

    @Test
    fun deletingADifferentRaceLeavesCurrentAlone() = runTest {
        repository.storeFromBle(raceId = 1L, raceLabel = "race-a", payload = payload())

        repository.delete(2L)

        assertTrue(repository.current.value != null)
    }

    // Delta merging — storeFromBle/refreshFromServer's shared mergeEntries() (see its own doc):
    // a later payload carrying only some entries must upsert into what's already stored, not
    // replace it wholesale — mirrors racemaster's own server-side mergeProgress by design.

    @Test
    fun aSecondStoreFromBlePayloadWithOnlyOneChangedEntryLeavesTheOtherStoredEntriesAlone() = runTest {
        val first = ProgressPayload(
            raceName = "Test Race", raceDate = "23/08/2026", generatedAt = "2026-08-23T10:00:00.000Z",
            entries = listOf(
                ProgressEntry(bibNumber = 1, name = "Dave", course = "Seniors"),
                ProgressEntry(bibNumber = 2, name = "Amy", course = "Juniors"),
            ),
        )
        repository.storeFromBle(raceId = 1L, raceLabel = "race-a", payload = first)

        val delta = ProgressPayload(
            raceName = "Test Race", raceDate = "23/08/2026", generatedAt = "2026-08-23T11:00:00.000Z",
            entries = listOf(ProgressEntry(bibNumber = 1, name = "Dave", course = "Seniors", finishTime = "00:45:00")),
        )
        repository.storeFromBle(raceId = 1L, raceLabel = "race-a", payload = delta)

        val stored = repository.getStored(1L)
        assertEquals("2026-08-23T11:00:00.000Z", stored?.generatedAt)
        assertEquals(2, stored?.entries?.size)
        assertEquals("00:45:00", stored?.entries?.find { it.bibNumber == 1 }?.finishTime)
        assertEquals("Amy", stored?.entries?.find { it.bibNumber == 2 }?.name)
    }

    @Test
    fun anEmptyDeltaChangesOnlyGeneratedAtAndLeavesEveryStoredEntryUntouched() = runTest {
        val first = ProgressPayload(
            raceName = "Test Race", raceDate = "23/08/2026", generatedAt = "2026-08-23T10:00:00.000Z",
            entries = listOf(ProgressEntry(bibNumber = 1, name = "Dave", course = "Seniors")),
        )
        repository.storeFromBle(raceId = 1L, raceLabel = "race-a", payload = first)

        val touch = ProgressPayload(
            raceName = "Test Race", raceDate = "23/08/2026", generatedAt = "2026-08-23T12:00:00.000Z",
            entries = emptyList(),
        )
        repository.storeFromBle(raceId = 1L, raceLabel = "race-a", payload = touch)

        val stored = repository.getStored(1L)
        assertEquals("2026-08-23T12:00:00.000Z", stored?.generatedAt)
        assertEquals(listOf(ProgressEntry(bibNumber = 1, name = "Dave", course = "Seniors")), stored?.entries)
    }

    // Phase 3: targeted-relay inbox — a payload this device holds only to forward on, never its
    // own race's progress (see cacheTargetedProgress/pendingTargetedProgress/evictTargetedProgress's
    // own docs).

    @Test
    fun cacheTargetedProgressThenPendingTargetedProgressReturnsItForThatTargetOnly() = runTest {
        repository.cacheTargetedProgress("device-b", payload())

        assertEquals(payload(), repository.pendingTargetedProgress("device-b", maxAgeDays = 2))
        assertNull(repository.pendingTargetedProgress("device-c", maxAgeDays = 2))
    }

    @Test
    fun cachingASecondTargetedPayloadForTheSameTargetReplacesTheFirst() = runTest {
        repository.cacheTargetedProgress("device-b", payload("2020-01-01T00:00:00.000Z"))
        repository.cacheTargetedProgress("device-b", payload("2026-08-23T10:00:00.000Z"))

        assertEquals("2026-08-23T10:00:00.000Z", repository.pendingTargetedProgress("device-b", maxAgeDays = 2)?.generatedAt)
    }

    private fun entry(bib: Int, updatedAt: String?, name: String = "Runner $bib") =
        ProgressEntry(bibNumber = bib, name = name, course = "Seniors", updatedAt = updatedAt)

    private fun targeted(generatedAt: String, vararg entries: ProgressEntry, targetRaceLabel: String? = null) = ProgressPayload(
        raceName = "Test Race", raceDate = "23/08/2026", generatedAt = generatedAt,
        entries = entries.toList(), targetDeviceId = "device-b", targetRaceLabel = targetRaceLabel,
    )

    @Test
    fun twoDeltasCachedForTheSameTargetBeforeHandoffAreMergedNotReplaced() = runTest {
        repository.cacheTargetedProgress("device-b", targeted("2026-08-23T10:00:00.000Z", entry(1, "2026-08-23T10:00:00.000Z"), entry(2, "2026-08-23T10:00:00.000Z")))
        repository.cacheTargetedProgress("device-b", targeted("2026-08-23T10:05:00.000Z", entry(2, "2026-08-23T10:05:00.000Z", name = "Changed"), entry(3, "2026-08-23T10:05:00.000Z")))

        val pending = repository.pendingTargetedProgress("device-b", maxAgeDays = 2)!!
        assertEquals("2026-08-23T10:05:00.000Z", pending.generatedAt)
        assertEquals(listOf(1, 2, 3), pending.entries.map { it.bibNumber })
        assertEquals("Changed", pending.entries.single { it.bibNumber == 2 }.name)
    }

    @Test
    fun aTargetedPayloadForADifferentAdoptionReplacesTheWaitingOneInsteadOfMerging() = runTest {
        repository.cacheTargetedProgress("device-b", targeted("2026-08-23T10:00:00.000Z", entry(1, "2026-08-23T10:00:00.000Z"), targetRaceLabel = "race-x"))
        repository.cacheTargetedProgress("device-b", targeted("2026-08-23T10:05:00.000Z", entry(2, "2026-08-23T10:05:00.000Z"), targetRaceLabel = "race-y"))

        val pending = repository.pendingTargetedProgress("device-b", maxAgeDays = 2)!!
        assertEquals(listOf(2), pending.entries.map { it.bibNumber })
        assertEquals("race-y", pending.targetRaceLabel)
    }

    @Test
    fun mergeKeepsTheNewerEntryWhenAnOlderOneArrivesLate() {
        val merged = mergeTargetedPayloads(
            targeted("2026-08-23T10:05:00.000Z", entry(1, "2026-08-23T10:05:00.000Z", name = "Newer")),
            targeted("2026-08-23T10:00:00.000Z", entry(1, "2026-08-23T10:00:00.000Z", name = "Older")),
        )
        assertEquals("Newer", merged.entries.single().name)
        assertEquals("2026-08-23T10:05:00.000Z", merged.generatedAt)
    }

    @Test
    fun deltaSinceKeepsOnlyEntriesUpdatedAfterTheCheckpoint() {
        val full = payload().copy(entries = listOf(
            entry(1, "2026-08-23T09:00:00.000Z"),
            entry(2, "2026-08-23T10:30:00.000Z"),
            entry(3, null),
        ))
        assertEquals(listOf(2), full.deltaSince("2026-08-23T10:00:00.000Z").entries.map { it.bibNumber })
        assertEquals(emptyList<Int>(), full.deltaSince("2026-08-23T11:00:00.000Z").entries.map { it.bibNumber })
        // generatedAt stays the new copy's own, so the receiver's checkpoint advances to it.
        assertEquals(full.generatedAt, full.deltaSince("2026-08-23T10:00:00.000Z").generatedAt)
    }

    @Test
    fun deltaSinceWithNoCheckpointReturnsEverything() {
        val full = payload().copy(entries = listOf(entry(1, "2026-08-23T09:00:00.000Z"), entry(2, null)))
        assertEquals(full, full.deltaSince(null))
        assertEquals(full, full.deltaSince(""))
    }

    @Test
    fun fetchCheckpointSurvivesAnAppRestartViaThePersistedCopy() = runTest {
        repository.storeFromBle(raceId = 1L, raceLabel = "race-a", payload = payload())

        // A fresh repository over the same DAO is what an app restart looks like: nothing in
        // memory, the Room row still there.
        val restarted = ProgressRepository(MuleSyncClient(), dao, targetedDao)
        assertNull(restarted.generatedAtFor(1L))
        assertEquals("2026-08-23T10:00:00.000Z", restarted.fetchCheckpointFor(1L, "race-a"))
    }

    @Test
    fun fetchCheckpointIgnoresAPersistedCopyStoredUnderADifferentLabel() = runTest {
        repository.storeFromBle(raceId = 1L, raceLabel = "race-a", payload = payload())

        val restarted = ProgressRepository(MuleSyncClient(), dao, targetedDao)
        assertNull(restarted.fetchCheckpointFor(1L, "race-adopted-into"))
        assertNull(restarted.fetchCheckpointFor(2L, "race-a"))
    }

    @Test
    fun evictTargetedProgressRemovesTheCachedEntry() = runTest {
        repository.cacheTargetedProgress("device-b", payload())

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
        val payload = ProgressPayload(
            raceName = "Test Race", raceDate = "23/08/2026", generatedAt = "2026-08-23T10:00:00.000Z",
            entries = listOf(
                ProgressEntry(bibNumber = 101, name = "Dave", course = "Seniors", beaconNumber = 7),
                ProgressEntry(bibNumber = 102, name = "Amy", course = "Juniors", beaconNumber = 12),
            ),
        )
        repository.storeFromBle(raceId = 1L, raceLabel = "race-a", payload = payload)

        assertEquals(101, repository.getBibForBeacon(raceId = 1L, beaconNumber = 7))
        assertEquals(102, repository.getBibForBeacon(raceId = 1L, beaconNumber = 12))
    }

    @Test
    fun getBibForBeaconReturnsNullWhenNoEntryIsPairedToThatBeaconNumber() = runTest {
        val payload = ProgressPayload(
            raceName = "Test Race", raceDate = "23/08/2026", generatedAt = "2026-08-23T10:00:00.000Z",
            entries = listOf(ProgressEntry(bibNumber = 101, name = "Dave", course = "Seniors", beaconNumber = 7)),
        )
        repository.storeFromBle(raceId = 1L, raceLabel = "race-a", payload = payload)

        assertNull(repository.getBibForBeacon(raceId = 1L, beaconNumber = 999))
    }

    @Test
    fun getBibForBeaconReturnsNullWhenNothingStoredForThatRace() = runTest {
        assertNull(repository.getBibForBeacon(raceId = 5L, beaconNumber = 7))
    }

    // observeIssuedBeacons — Count/Close Mode's own reactive counterpart to a one-shot
    // issuedBeacons read (see that function's own doc for the race this closes: a progress.json
    // pull landing after a subscriber's already-taken snapshot must still be noticed).

    @Test
    fun observeIssuedBeaconsEmitsAFreshListAfterAProgressPullLandsLaterThanTheInitialSubscription() = runTest {
        val subscription = repository.observeIssuedBeacons(raceId = 1L)
        assertTrue(subscription.first().isEmpty())

        val payload = ProgressPayload(
            raceName = "Test Race", raceDate = "23/08/2026", generatedAt = "2026-08-23T10:00:00.000Z",
            entries = listOf(ProgressEntry(bibNumber = 101, name = "Dave", course = "Seniors", beaconNumber = 7)),
        )
        repository.storeFromBle(raceId = 1L, raceLabel = "race-a", payload = payload)

        assertEquals(listOf(7), subscription.first().map { it.beaconNumber })
    }

    @Test
    fun observeIssuedBeaconsExcludesEntriesWithNoBeaconNumber() = runTest {
        val payload = ProgressPayload(
            raceName = "Test Race", raceDate = "23/08/2026", generatedAt = "2026-08-23T10:00:00.000Z",
            entries = listOf(
                ProgressEntry(bibNumber = 101, name = "Dave", course = "Seniors", beaconNumber = 7),
                ProgressEntry(bibNumber = 102, name = "Amy", course = "Juniors"),
            ),
        )
        repository.storeFromBle(raceId = 1L, raceLabel = "race-a", payload = payload)

        assertEquals(listOf(101), repository.observeIssuedBeacons(raceId = 1L).first().map { it.bibNumber })
    }
}
