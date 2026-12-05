package mobile.racemaster.ui.racehistory

import kotlin.time.Duration.Companion.days
import mobile.racemaster.data.db.entity.HistoryMode
import mobile.racemaster.data.db.entity.RaceEntity
import mobile.racemaster.data.localserver.AnnouncementSource
import mobile.racemaster.data.localserver.RaceAnnouncement
import mobile.racemaster.data.peersync.PeerGroupDetector
import mobile.racemaster.data.peersync.PeerSyncRepository
import mobile.racemaster.data.db.dao.PeerSeenRecordDao
import mobile.racemaster.data.db.entity.PeerSeenRecordEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RaceHistoryViewModelTest {

    // isSkippedAsStale — mirrors MuleRepository.pushToServer's own age cutoff, pulled out as a
    // pure function so it's directly testable without standing up the ViewModel's full
    // repository/Flow graph.

    @Test
    fun noActivitySignalAtAllIsNeverStale() {
        // null — a Mule-pulled label never seen, or a local race with no history yet — is a
        // distinct, unrelated state, not "too old".
        assertFalse(isSkippedAsStale(lastTouchedAtMillis = null, maxAgeDays = 2))
    }

    @Test
    fun touchedWithinTheWindowIsNotStale() {
        val now = System.currentTimeMillis()

        assertFalse(isSkippedAsStale(now - 1.days.inWholeMilliseconds, maxAgeDays = 2))
    }

    @Test
    fun untouchedPastTheWindowIsStale() {
        val now = System.currentTimeMillis()

        assertTrue(isSkippedAsStale(now - 3.days.inWholeMilliseconds, maxAgeDays = 2))
    }

    // staleDeletionSummary/isStaleAndDeletable — the "Delete stale" bulk-delete's own gating,
    // pulled out as pure functions for the same reason isSkippedAsStale is.

    private fun staleLocalRace(id: Long = 1, isActive: Boolean = false) = HistoryItemUi.LocalRace(
        id = id,
        label = "race-$id",
        createdByDeviceName = "self",
        isActive = isActive,
        activeModeLabels = if (isActive) listOf("Time") else emptyList(),
        serverSyncSkippedAsStale = true,
    )

    private fun freshLocalRace(id: Long = 1) = staleLocalRace(id).copy(serverSyncSkippedAsStale = false)

    private fun staleMuleSource(sourceDeviceId: String = "device-1") = HistoryItemUi.MuleSource(
        raceLabel = "race",
        sourceDeviceId = sourceDeviceId,
        deviceName = "peer",
        serverSyncSkippedAsStale = true,
    )

    private fun freshMuleSource(sourceDeviceId: String = "device-1") = staleMuleSource(sourceDeviceId).copy(serverSyncSkippedAsStale = false)

    private fun progressFile(raceId: Long = 1) = HistoryItemUi.ProgressFile(
        raceId = raceId,
        raceLabel = "race-$raceId",
        raceName = "Race",
        generatedAt = "2026-08-23T10:00:00.000Z",
        entryCount = 1,
    )

    @Test
    fun staleInactiveLocalRaceIsDeletable() {
        assertTrue(staleLocalRace().isStaleAndDeletable())
    }

    @Test
    fun staleActiveLocalRaceIsNotDeletable() {
        // Same backstop RaceRepository.deleteRace already enforces for single-item delete —
        // bulk delete must never sweep up a race someone is still recording.
        assertFalse(staleLocalRace(isActive = true).isStaleAndDeletable())
    }

    @Test
    fun freshLocalRaceIsNotDeletable() {
        assertFalse(freshLocalRace().isStaleAndDeletable())
    }

    @Test
    fun staleMuleSourceIsDeletable() {
        assertTrue(staleMuleSource().isStaleAndDeletable())
    }

    @Test
    fun freshMuleSourceIsNotDeletable() {
        assertFalse(freshMuleSource().isStaleAndDeletable())
    }

    @Test
    fun summaryCountsEachKindSeparately() {
        val items = listOf(
            staleLocalRace(id = 1),
            staleLocalRace(id = 2, isActive = true),
            freshLocalRace(id = 3),
            staleMuleSource("a"),
            staleMuleSource("b"),
            freshMuleSource("c"),
        )

        val summary = staleDeletionSummary(items)

        assertEquals(1, summary.localRaceCount)
        assertEquals(2, summary.muleSourceCount)
        assertEquals(3, summary.total)
    }

    @Test
    fun summaryIsAllZeroWhenNothingIsStale() {
        val summary = staleDeletionSummary(listOf(freshLocalRace(), freshMuleSource()))

        assertEquals(0, summary.total)
    }

    // ProgressFile — never swept up by "Delete stale" (see isStaleAndDeletable's own doc for
    // why); it has its own individual delete button on the Races page instead.

    @Test
    fun progressFileIsNeverDeletableViaDeleteStale() {
        assertFalse(progressFile().isStaleAndDeletable())
    }

    @Test
    fun summaryIgnoresProgressFilesEvenWhenMixedInWithStaleItems() {
        val summary = staleDeletionSummary(listOf(staleLocalRace(), staleMuleSource(), progressFile()))

        assertEquals(1, summary.localRaceCount)
        assertEquals(1, summary.muleSourceCount)
        assertEquals(2, summary.total)
    }

    // PeerActivity — same "never swept up by Delete stale" treatment as ProgressFile (see
    // isStaleAndDeletable's own doc); it has its own individual delete button on the Races page
    // instead.

    private fun peerActivity(raceGroupId: String = "group-1") = HistoryItemUi.PeerActivity(
        raceGroupId = raceGroupId,
        mode = HistoryMode.COUNT,
        originDeviceId = "device-a",
        originDeviceName = "brave-reef",
        raceLabel = "race-1",
        lineCount = 3,
        lastSeenAtMillis = 1_000L,
    )

    @Test
    fun peerActivityIsNeverDeletableViaDeleteStale() {
        assertFalse(peerActivity().isStaleAndDeletable())
    }

    // resolveRaceGroupLabel — pure, directly testable (see its own doc for why raceGroupId
    // can't just be reversed back into a label).

    private class UncalledPeerSeenRecordDao : PeerSeenRecordDao {
    override suspend fun findId(raceGroupId: String, mode: HistoryMode, originDeviceId: String, lineNumber: Long): Long? =
        throw UnsupportedOperationException("not used by this test")

    override suspend fun raiseSyncedAt(id: Long, syncedAtMillis: Long) = throw UnsupportedOperationException("not used by this test")

    override suspend fun getMaxSyncedAtMillisInGroup(raceGroupId: String, mode: HistoryMode, originDeviceId: String): Long? =
        throw UnsupportedOperationException("not used by this test")

        override suspend fun insertAll(rows: List<PeerSeenRecordEntity>) = error("not used by this test")
        override suspend fun getLastMergedLineNumber(originDeviceId: String) = error("not used by this test")
        override suspend fun getLastMergedCountStatusLineNumber(originDeviceId: String) = error("not used by this test")
        override suspend fun getRelayableOrigins(raceGroupId: String, mode: HistoryMode, excludeOriginDeviceId: String) = error("not used by this test")
        override suspend fun getLastMergedLineNumberInGroup(raceGroupId: String, mode: HistoryMode, originDeviceId: String) = error("not used by this test")
        override suspend fun getLastMergedCountStatusLineNumberInGroup(raceGroupId: String, mode: HistoryMode, originDeviceId: String) = error("not used by this test")
        override suspend fun getForOriginSince(raceGroupId: String, mode: HistoryMode, originDeviceId: String, sinceLineNumber: Long) = error("not used by this test")
        override fun observeSeenBeaconNumbers(raceGroupId: String, mode: HistoryMode): Flow<List<Int>> = flowOf(emptyList())
        override fun observeSeenBibNumbers(raceGroupId: String, mode: HistoryMode): Flow<List<Int>> = flowOf(emptyList())
        override fun observeForBeacon(raceGroupId: String, mode: HistoryMode, beaconNumber: Int): Flow<List<PeerSeenRecordEntity>> = flowOf(emptyList())
        override fun observeForBib(raceGroupId: String, mode: HistoryMode, bibNumber: Int): Flow<List<PeerSeenRecordEntity>> = flowOf(emptyList())
        override fun observeGroup(raceGroupId: String, mode: HistoryMode): Flow<List<PeerSeenRecordEntity>> = flowOf(emptyList())
        override fun observeForOrigin(raceGroupId: String, mode: HistoryMode, originDeviceId: String): Flow<List<PeerSeenRecordEntity>> = flowOf(emptyList())
        override fun observeOriginSummaries() = flowOf(emptyList<mobile.racemaster.data.db.dao.PeerOriginSummary>())
        override suspend fun deleteGroupOrigin(raceGroupId: String, mode: HistoryMode, originDeviceId: String) = error("not used by this test")
    }

    private val detector = PeerGroupDetector(PeerSyncRepository(UncalledPeerSeenRecordDao()))

    private fun race(id: Long, label: String, location: String = "Pen") = RaceEntity(
        id = id,
        label = label,
        location = location,
        createdAtMillis = 0L,
    )

    @Test
    fun resolveRaceGroupLabelFindsTheMatchingLocalRace() {
        val race = race(1, "lmv-23-08-2026")
        val groupKey = detector.ownGroupKey(race.label, race.location, HistoryMode.COUNT)

        assertEquals("lmv-23-08-2026", resolveRaceGroupLabel(listOf(race), detector, groupKey, HistoryMode.COUNT))
    }

    @Test
    fun resolveRaceGroupLabelIsNullWhenNoLocalRaceMatches() {
        val groupKey = detector.ownGroupKey("some-other-race", "Pen", HistoryMode.COUNT)

        assertNull(resolveRaceGroupLabel(listOf(race(1, "lmv-23-08-2026")), detector, groupKey, HistoryMode.COUNT))
    }

    @Test
    fun resolveRaceGroupLabelDistinguishesModeForTheSameRace() {
        val race = race(1, "lmv-23-08-2026")
        val countKey = detector.ownGroupKey(race.label, race.location, HistoryMode.COUNT)

        assertNull(resolveRaceGroupLabel(listOf(race), detector, countKey, HistoryMode.BIBS))
    }

    // groupAnnouncements — one row per race label, listing every source that announced it.

    @Test
    fun announcementsFromTwoSourcesGroupIntoOneRowWithBothSources() {
        val items = groupAnnouncements(
            listOf(
                RaceAnnouncement("a", "", "", AnnouncementSource.MULE_BLUETOOTH, receivedAtMillis = 2_000L),
                RaceAnnouncement("a", "Race A", "2026-12-04", AnnouncementSource.SERVER, receivedAtMillis = 1_000L),
            ),
        )

        val item = items.single()
        assertEquals("Race A", item.raceName)
        assertEquals("2026-12-04", item.raceDate)
        assertEquals(
            listOf(
                AnnouncementArrival(AnnouncementSource.MULE_BLUETOOTH, 2_000L),
                AnnouncementArrival(AnnouncementSource.SERVER, 1_000L),
            ),
            item.sources,
        )
    }

    @Test
    fun announcementRowsAreOrderedByNewestArrival() {
        val items = groupAnnouncements(
            listOf(
                RaceAnnouncement("old", "", "", AnnouncementSource.SERVER, receivedAtMillis = 1_000L),
                RaceAnnouncement("new", "", "", AnnouncementSource.WEB_APP_WIFI, receivedAtMillis = 3_000L),
            ),
        )

        assertEquals(listOf("new", "old"), items.map { it.raceLabel })
    }

    @Test
    fun announcementsAreNeverSweptUpByDeleteStale() {
        val item = HistoryItemUi.RaceAnnouncementItem("a", "", "", listOf(AnnouncementArrival(AnnouncementSource.SERVER, 1L)))

        assertFalse(item.isStaleAndDeletable())
    }
}
