package mobile.racemaster.peersync

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import mobile.racemaster.entrylog.HistoryMode
import mobile.racemaster.mule.SyncRecord
import org.junit.Assert.assertEquals
import org.junit.Test

// An in-memory fake rather than a mock — insertAll/getLastMergedLineNumber genuinely read back
// what was written (mergeRecords' own tests need that), while every observe* method just serves
// whatever rows() currently holds, same shape PeerGroupDetectorTest's own
// UncalledPeerSeenRecordDao uses for the methods it never actually exercises.
private class FakePeerSeenRecordDao : PeerSeenRecordDao {
    private val rows = mutableListOf<PeerSeenRecordEntity>()

    private var nextId = 1L

    override suspend fun insertAll(rows: List<PeerSeenRecordEntity>) {
        this.rows += rows.map { it.copy(id = nextId++) }
    }

    override suspend fun findId(raceGroupId: String, mode: HistoryMode, originDeviceId: String, lineNumber: Long): Long? =
        rows.firstOrNull {
            it.raceGroupId == raceGroupId && it.mode == mode && it.originDeviceId == originDeviceId && it.lineNumber == lineNumber
        }?.id

    override suspend fun raiseSyncedAt(id: Long, syncedAtMillis: Long) {
        val index = rows.indexOfFirst { it.id == id }
        if (index >= 0 && (rows[index].syncedAtMillis ?: Long.MIN_VALUE) < syncedAtMillis) {
            rows[index] = rows[index].copy(syncedAtMillis = syncedAtMillis)
        }
    }

    override suspend fun getMaxSyncedAtMillisInGroup(raceGroupId: String, mode: HistoryMode, originDeviceId: String): Long? =
        rows.filter { it.raceGroupId == raceGroupId && it.mode == mode && it.originDeviceId == originDeviceId }
            .mapNotNull { it.syncedAtMillis }.maxOrNull()

    override suspend fun getLastMergedLineNumber(originDeviceId: String): Long? =
        rows.filter { it.originDeviceId == originDeviceId }.maxOfOrNull { it.lineNumber }

    override suspend fun getRelayableOrigins(raceGroupId: String, mode: HistoryMode, excludeOriginDeviceId: String): List<String> =
        rows.filter { it.raceGroupId == raceGroupId && it.mode == mode && it.originDeviceId != excludeOriginDeviceId }
            .map { it.originDeviceId }.distinct()

    override suspend fun getLastMergedLineNumberInGroup(raceGroupId: String, mode: HistoryMode, originDeviceId: String): Long? =
        rows.filter { it.raceGroupId == raceGroupId && it.mode == mode && it.originDeviceId == originDeviceId }
            .maxOfOrNull { it.lineNumber }

    override suspend fun getForOriginSince(raceGroupId: String, mode: HistoryMode, originDeviceId: String, sinceLineNumber: Long): List<PeerSeenRecordEntity> =
        rows.filter { it.raceGroupId == raceGroupId && it.mode == mode && it.originDeviceId == originDeviceId && it.lineNumber > sinceLineNumber }
            .sortedBy { it.lineNumber }

    override fun observeSeenBeaconNumbers(raceGroupId: String, mode: HistoryMode): Flow<List<Int>> =
        flowOf(rows.filter { it.raceGroupId == raceGroupId && it.mode == mode }.mapNotNull { it.beaconNumber }.distinct())

    override fun observeSeenBibNumbers(raceGroupId: String, mode: HistoryMode): Flow<List<Int>> =
        flowOf(rows.filter { it.raceGroupId == raceGroupId && it.mode == mode }.mapNotNull { it.bibNumber }.distinct())

    override fun observeForBeacon(raceGroupId: String, mode: HistoryMode, beaconNumber: Int): Flow<List<PeerSeenRecordEntity>> =
        flowOf(rows.filter { it.raceGroupId == raceGroupId && it.mode == mode && it.beaconNumber == beaconNumber })

    override fun observeForBib(raceGroupId: String, mode: HistoryMode, bibNumber: Int): Flow<List<PeerSeenRecordEntity>> =
        flowOf(rows.filter { it.raceGroupId == raceGroupId && it.mode == mode && it.bibNumber == bibNumber })

    override fun observeGroup(raceGroupId: String, mode: HistoryMode): Flow<List<PeerSeenRecordEntity>> =
        flowOf(rows.filter { it.raceGroupId == raceGroupId && it.mode == mode })

    override fun observeForOrigin(raceGroupId: String, mode: HistoryMode, originDeviceId: String): Flow<List<PeerSeenRecordEntity>> =
        flowOf(rows.filter { it.raceGroupId == raceGroupId && it.mode == mode && it.originDeviceId == originDeviceId })

    override fun observeOriginSummaries(): Flow<List<PeerOriginSummary>> = flowOf(
        rows.groupBy { Triple(it.raceGroupId, it.mode, it.originDeviceId) }.map { (key, group) ->
            val (raceGroupId, mode, originDeviceId) = key
            PeerOriginSummary(
                raceGroupId = raceGroupId,
                mode = mode,
                originDeviceId = originDeviceId,
                originDeviceName = group.maxBy { it.timestampMillis }.originDeviceName,
                lineCount = group.size,
                lastSeenAtMillis = group.maxOf { it.timestampMillis },
            )
        },
    )

    override suspend fun deleteGroupOrigin(raceGroupId: String, mode: HistoryMode, originDeviceId: String) {
        rows.removeAll { it.raceGroupId == raceGroupId && it.mode == mode && it.originDeviceId == originDeviceId }
    }
}

class PeerSyncRepositoryTest {
    private val dao = FakePeerSeenRecordDao()
    private val repository = PeerSyncRepository(dao)

    private fun syncRecord(
        action: String,
        bibNumber: Int?,
        lineNumber: Long,
        note: String?,
        timestampMillis: Long,
        splitNumber: Int? = null,
        originDeviceId: String? = null,
        originDeviceName: String? = null,
        syncedAtMillis: Long? = null,
        refLineNumber: Long? = null,
    ) = SyncRecord(
        action = action, bibNumber = bibNumber, splitTime = null, splitNumber = splitNumber, lineNumber = lineNumber, note = note,
        timestampMillis = timestampMillis, originDeviceId = originDeviceId, originDeviceName = originDeviceName,
        syncedAtMillis = syncedAtMillis, refLineNumber = refLineNumber,
    )

    // Sync-state refresh — a row merged while unsynced must turn green here once its origin
    // confirms it (bib 801's un-eject stayed orange on the pair phone indefinitely).

    private suspend fun mergeFromA(vararg records: SyncRecord) = repository.mergeRecords(
        raceGroupId = "group-1", mode = HistoryMode.COUNT, senderDeviceId = "device-a", senderDeviceName = "brave-reef",
        ownDeviceId = "this-device", records = records.toList(),
    )

    @Test
    fun aReReportedLineRaisesTheExistingRowsSyncTimeInsteadOfDuplicatingIt() = runTest {
        mergeFromA(syncRecord("CountUnejected", 801, 1797L, "beacon=1", 1_000L))
        mergeFromA(syncRecord("CountUnejected", 801, 1797L, "beacon=1", 1_000L, syncedAtMillis = 5_000L))
        val rows = repository.observeGroup("group-1", HistoryMode.COUNT).first()
        assertEquals(1, rows.size)
        assertEquals(5_000L, rows.single().syncedAtMillis)
    }

    @Test
    fun aReReportedLineNeverMovesTheSyncTimeBackwardsOrClearsIt() = runTest {
        mergeFromA(syncRecord("CountUnejected", 801, 1797L, "beacon=1", 1_000L, syncedAtMillis = 5_000L))
        mergeFromA(syncRecord("CountUnejected", 801, 1797L, "beacon=1", 1_000L, syncedAtMillis = 3_000L))
        mergeFromA(syncRecord("CountUnejected", 801, 1797L, "beacon=1", 1_000L, syncedAtMillis = null))
        assertEquals(5_000L, repository.observeGroup("group-1", HistoryMode.COUNT).first().single().syncedAtMillis)
    }

    @Test
    fun theSameLineTwiceInOneBatchIsStoredOnceWithTheLatestSyncTime() = runTest {
        mergeFromA(
            syncRecord("CountSeen", 802, 10L, "beacon=2 seen=1 of=5", 1_000L),
            syncRecord("CountSeen", 802, 10L, "beacon=2 seen=1 of=5", 1_000L, syncedAtMillis = 4_000L),
        )
        val rows = repository.observeGroup("group-1", HistoryMode.COUNT).first()
        assertEquals(1, rows.size)
        assertEquals(4_000L, rows.single().syncedAtMillis)
    }

    @Test
    fun maxSyncedAtMillisIsZeroWhenNothingIsSyncedAndOtherwiseTheLatestForThatOriginOnly() = runTest {
        assertEquals(0L, repository.maxSyncedAtMillis("group-1", HistoryMode.COUNT, "device-a"))
        mergeFromA(
            syncRecord("CountSeen", 801, 1L, "beacon=1 seen=1 of=5", 1_000L, syncedAtMillis = 2_000L),
            syncRecord("CountSeen", 802, 2L, "beacon=2 seen=2 of=5", 1_100L, syncedAtMillis = 7_000L),
            syncRecord("CountSeen", 803, 3L, "beacon=3 seen=3 of=5", 1_200L),
            syncRecord("CountSeen", 804, 4L, "beacon=4 seen=4 of=5", 1_300L, syncedAtMillis = 9_000L, originDeviceId = "device-b", originDeviceName = "calm-fox"),
        )
        assertEquals(7_000L, repository.maxSyncedAtMillis("group-1", HistoryMode.COUNT, "device-a"))
        assertEquals(9_000L, repository.maxSyncedAtMillis("group-1", HistoryMode.COUNT, "device-b"))
    }

    @Test
    fun groupKeyIgnoresLocationForNonBibsModes() {
        assertEquals(repository.groupKey(42, HistoryMode.COUNT, locationCode = 1), repository.groupKey(42, HistoryMode.COUNT, locationCode = 2))
    }

    @Test
    fun groupKeyDistinguishesLocationForBibs() {
        assertEquals(false, repository.groupKey(42, HistoryMode.BIBS, locationCode = 1) == repository.groupKey(42, HistoryMode.BIBS, locationCode = 2))
    }

    @Test
    fun mergeRecordsExtractsBeaconNumberFromNoteForCountRows() = runTest {
        repository.mergeRecords(
            raceGroupId = "group-1",
            mode = HistoryMode.COUNT,
            senderDeviceId = "device-a",
            senderDeviceName = "brave-reef",
            ownDeviceId = "this-device",
            records = listOf(syncRecord("COUNT_SEEN", bibNumber = null, lineNumber = 1L, note = "beacon=7 seen=1 of=5", timestampMillis = 1_000L)),
        )
        val merged = repository.observeGroup("group-1", HistoryMode.COUNT)
        assertEquals(7, merged.first().single().beaconNumber)
    }

    @Test
    fun mergeRecordsCarriesBibNumberStraightThroughForBibsRows() = runTest {
        repository.mergeRecords(
            raceGroupId = "group-1",
            mode = HistoryMode.BIBS,
            senderDeviceId = "device-a",
            senderDeviceName = "brave-reef",
            ownDeviceId = "this-device",
            records = listOf(syncRecord("FINISH", bibNumber = 42, lineNumber = 1L, note = null, timestampMillis = 1_000L)),
        )
        val merged = repository.observeGroup("group-1", HistoryMode.BIBS)
        assertEquals(42, merged.first().single().bibNumber)
    }

    @Test
    fun mergeRecordsIsANoOpForAnEmptyBatch() = runTest {
        repository.mergeRecords("group-1", HistoryMode.COUNT, "device-a", "brave-reef", "this-device", emptyList())
        assertEquals(emptyList<PeerSeenRecordEntity>(), repository.observeGroup("group-1", HistoryMode.COUNT).first())
    }

    @Test
    fun observeLatestOriginByBeaconCollapsesToTheMostRecentReport() = runTest {
        repository.mergeRecords(
            "group-1", HistoryMode.COUNT, "device-a", "brave-reef", "this-device",
            listOf(syncRecord("COUNT_SEEN", null, 1L, "beacon=7", timestampMillis = 1_000L)),
        )
        repository.mergeRecords(
            "group-1", HistoryMode.COUNT, "device-b", "calm-dune", "this-device",
            listOf(syncRecord("COUNT_SEEN", null, 1L, "beacon=7", timestampMillis = 2_000L)),
        )
        val byBeacon = repository.observeLatestOriginByBeacon("group-1", HistoryMode.COUNT).first()
        assertEquals(mapOf(7 to "calm-dune"), byBeacon)
    }

    @Test
    fun observeLatestOriginByBeaconIgnoresRowsWithNoBeaconNumber() = runTest {
        repository.mergeRecords(
            "group-1", HistoryMode.COUNT, "device-a", "brave-reef", "this-device",
            listOf(syncRecord("COUNT_COMPLETE", null, 1L, note = "of=5", timestampMillis = 1_000L)),
        )
        assertEquals(emptyMap<Int, String>(), repository.observeLatestOriginByBeacon("group-1", HistoryMode.COUNT).first())
    }

    @Test
    fun observeLatestOriginByBibCollapsesToTheMostRecentReport() = runTest {
        repository.mergeRecords(
            "group-1", HistoryMode.BIBS, "device-a", "brave-reef", "this-device",
            listOf(syncRecord("FINISH", 42, 1L, null, timestampMillis = 2_000L)),
        )
        repository.mergeRecords(
            "group-1", HistoryMode.BIBS, "device-b", "calm-dune", "this-device",
            listOf(syncRecord("FINISH", 42, 1L, null, timestampMillis = 1_000L)),
        )
        val byBib = repository.observeLatestOriginByBib("group-1", HistoryMode.BIBS).first()
        assertEquals(mapOf(42 to "brave-reef"), byBib)
    }

    @Test
    fun mergeRecordsCarriesSplitNumberStraightThroughForBibsRows() = runTest {
        repository.mergeRecords(
            raceGroupId = "group-1",
            mode = HistoryMode.BIBS,
            senderDeviceId = "device-a",
            senderDeviceName = "brave-reef",
            ownDeviceId = "this-device",
            records = listOf(syncRecord("FINISH", bibNumber = 42, lineNumber = 1L, note = null, timestampMillis = 1_000L, splitNumber = 3)),
        )
        val merged = repository.observeGroup("group-1", HistoryMode.BIBS)
        assertEquals(3, merged.first().single().splitNumber)
    }

    @Test
    fun observeLatestOriginByBibIsScopedToItsOwnGroupAndMode() = runTest {
        repository.mergeRecords(
            "group-1", HistoryMode.BIBS, "device-a", "brave-reef", "this-device",
            listOf(syncRecord("FINISH", 42, 1L, null, timestampMillis = 1_000L)),
        )
        repository.mergeRecords(
            "group-2", HistoryMode.BIBS, "device-b", "calm-dune", "this-device",
            listOf(syncRecord("FINISH", 42, 1L, null, timestampMillis = 9_000L)),
        )
        assertEquals(mapOf(42 to "brave-reef"), repository.observeLatestOriginByBib("group-1", HistoryMode.BIBS).first())
    }

    // TODO.md "the activity history should be ... with the same dustbin for delete" (one Race
    // History list item per device) — deleteGroupOrigin must clear only its own
    // group/mode/origin, leaving every other device in the same group untouched, so deleting one
    // device's own Peers item can never silently wipe a groupmate's.
    @Test
    fun deleteGroupOriginClearsOnlyItsOwnGroupModeAndOrigin() = runTest {
        repository.mergeRecords(
            "group-1", HistoryMode.COUNT, "device-a", "brave-reef", "this-device",
            listOf(syncRecord("COUNT_SEEN", null, 1L, "beacon=7", timestampMillis = 1_000L)),
        )
        repository.mergeRecords(
            "group-1", HistoryMode.COUNT, "device-b", "calm-dune", "this-device",
            listOf(syncRecord("COUNT_SEEN", null, 1L, "beacon=9", timestampMillis = 1_000L)),
        )
        repository.deleteGroupOrigin("group-1", HistoryMode.COUNT, "device-a")
        val remaining = repository.observeGroup("group-1", HistoryMode.COUNT).first()
        assertEquals(1, remaining.size)
        assertEquals("device-b", remaining.single().originDeviceId)
    }

    @Test
    fun observeOriginSummariesGroupsByRaceGroupModeAndOrigin() = runTest {
        repository.mergeRecords(
            "group-1", HistoryMode.COUNT, "device-a", "brave-reef", "this-device",
            listOf(
                syncRecord("COUNT_SEEN", null, 1L, "beacon=7", timestampMillis = 1_000L),
                syncRecord("COUNT_SEEN", null, 2L, "beacon=8", timestampMillis = 2_000L),
            ),
        )
        val summaries = repository.observeOriginSummaries().first()
        val summary = summaries.single()
        assertEquals("group-1", summary.raceGroupId)
        assertEquals(HistoryMode.COUNT, summary.mode)
        assertEquals("device-a", summary.originDeviceId)
        assertEquals("brave-reef", summary.originDeviceName)
        assertEquals(2, summary.lineCount)
        assertEquals(2_000L, summary.lastSeenAtMillis)
    }

    // The mesh-relay fix's own core behavior — see mergeRecords' own doc for the field-confirmed
    // gap this closes (two phones' Count Mode "seen/ejected" lists staying out of sync after a
    // three-way pairing handoff, because a relayed record's real origin was always overwritten
    // with whoever happened to be the direct sender).
    @Test
    fun mergeRecordsAttributesARelayedRecordToItsOwnEmbeddedOriginNotTheSender() = runTest {
        repository.mergeRecords(
            raceGroupId = "group-1", mode = HistoryMode.COUNT,
            senderDeviceId = "device-b", senderDeviceName = "calm-dune", ownDeviceId = "this-device",
            records = listOf(
                syncRecord(
                    "COUNT_SEEN", null, 1L, "beacon=7", timestampMillis = 1_000L,
                    originDeviceId = "device-a", originDeviceName = "brave-reef",
                ),
            ),
        )
        val merged = repository.observeGroup("group-1", HistoryMode.COUNT).first().single()
        assertEquals("device-a", merged.originDeviceId)
        assertEquals("brave-reef", merged.originDeviceName)
    }

    @Test
    fun mergeRecordsFallsBackToTheSenderWhenNoOriginIsEmbedded() = runTest {
        repository.mergeRecords(
            "group-1", HistoryMode.COUNT, "device-a", "brave-reef", "this-device",
            listOf(syncRecord("COUNT_SEEN", null, 1L, "beacon=7", timestampMillis = 1_000L)),
        )
        val merged = repository.observeGroup("group-1", HistoryMode.COUNT).first().single()
        assertEquals("device-a", merged.originDeviceId)
        assertEquals("brave-reef", merged.originDeviceName)
    }

    @Test
    fun mergeRecordsDropsARecordWhoseRealOriginIsThisDeviceItself() = runTest {
        repository.mergeRecords(
            raceGroupId = "group-1", mode = HistoryMode.COUNT,
            senderDeviceId = "device-b", senderDeviceName = "calm-dune", ownDeviceId = "this-device",
            records = listOf(
                syncRecord(
                    "COUNT_SEEN", null, 1L, "beacon=7", timestampMillis = 1_000L,
                    originDeviceId = "this-device", originDeviceName = "my-own-name",
                ),
            ),
        )
        assertEquals(emptyList<PeerSeenRecordEntity>(), repository.observeGroup("group-1", HistoryMode.COUNT).first())
    }

    @Test
    fun relayableOriginsExcludesTheGivenOriginAndIsScopedToGroupAndMode() = runTest {
        repository.mergeRecords(
            "group-1", HistoryMode.COUNT, "device-a", "brave-reef", "this-device",
            listOf(syncRecord("COUNT_SEEN", null, 1L, "beacon=7", timestampMillis = 1_000L)),
        )
        repository.mergeRecords(
            "group-1", HistoryMode.COUNT, "device-b", "calm-dune", "this-device",
            listOf(syncRecord("COUNT_SEEN", null, 1L, "beacon=8", timestampMillis = 1_000L)),
        )
        repository.mergeRecords(
            "group-2", HistoryMode.COUNT, "device-c", "sunny-vale", "this-device",
            listOf(syncRecord("COUNT_SEEN", null, 1L, "beacon=9", timestampMillis = 1_000L)),
        )
        val origins = repository.relayableOrigins("group-1", HistoryMode.COUNT, excludeOriginDeviceId = "device-a")
        assertEquals(listOf("device-b"), origins)
    }

    @Test
    fun relayedRecordsSinceOnlySendsWhatsNewerThanTheReportedCursorAndNeverTheExcludedOrigin() = runTest {
        repository.mergeRecords(
            "group-1", HistoryMode.COUNT, "device-b", "calm-dune", "this-device",
            listOf(
                syncRecord("COUNT_SEEN", null, 1L, "beacon=7", timestampMillis = 1_000L),
                syncRecord("COUNT_EJECTED", null, 2L, "beacon=7", timestampMillis = 2_000L),
            ),
        )
        repository.mergeRecords(
            "group-1", HistoryMode.COUNT, "device-a", "brave-reef", "this-device",
            listOf(syncRecord("COUNT_SEEN", null, 1L, "beacon=9", timestampMillis = 1_000L)),
        )
        // device-a is the connection partner this would be relayed TO — never relayed back to
        // itself, even though it has a merged row in this group too.
        val relayed = repository.relayedRecordsSince(
            "group-1", HistoryMode.COUNT, excludeOriginDeviceId = "device-a",
            sinceByOrigin = mapOf("device-b" to 1L),
        )
        assertEquals(1, relayed.size)
        assertEquals(2L, relayed.single().lineNumber)
        assertEquals("device-b", relayed.single().originDeviceId)
    }


    // A peer's retag/re-stamp/undo points at the row it edits; losing that made the edit look like a second, unrelated entry.
    @Test
    fun mergeRecordsKeepsTheRowAnEditEchoRefersTo() = runTest {
        repository.mergeRecords(
            "group-1", HistoryMode.BIBS, "device-a", "brave-reef", "this-device",
            listOf(
                syncRecord("Start", 805, 7L, null, 1_000L),
                syncRecord("Start", 805, 9L, null, 2_000L, refLineNumber = 7L),
            ),
        )
        val rows = repository.observeGroup("group-1", HistoryMode.BIBS).first()
        assertEquals(listOf(null, 7L), rows.sortedBy { it.lineNumber }.map { it.refLineNumber })
    }

    @Test
    fun relayedRecordsKeepTheirReference() = runTest {
        repository.mergeRecords(
            "group-1", HistoryMode.BIBS, "device-a", "brave-reef", "this-device",
            listOf(syncRecord("Start", 805, 9L, null, 2_000L, refLineNumber = 7L)),
        )
        val relayed = repository.relayedRecordsSince("group-1", HistoryMode.BIBS, "device-b", emptyMap())
        assertEquals(listOf(7L), relayed.map { it.refLineNumber })
    }

    // One exchange for every mode: a Count group relays a non-status row (here a Location) as readily as a status one.
    @Test
    fun relayedRecordsAreNotNarrowedToCountStatusRowsInACountGroup() = runTest {
        repository.mergeRecords(
            "group-1", HistoryMode.COUNT, "device-a", "brave-reef", "this-device",
            listOf(
                syncRecord("COUNT_SEEN", null, 1L, "beacon=7", timestampMillis = 1_000L),
                syncRecord("Location", null, 2L, null, 2_000L),
            ),
        )
        val relayed = repository.relayedRecordsSince("group-1", HistoryMode.COUNT, "device-b", emptyMap())
        assertEquals(listOf(1L, 2L), relayed.map { it.lineNumber })
    }
}
