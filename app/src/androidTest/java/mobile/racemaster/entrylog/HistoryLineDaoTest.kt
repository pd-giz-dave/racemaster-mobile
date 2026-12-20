package mobile.racemaster.entrylog

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import mobile.racemaster.data.db.RacemasterDatabase
import mobile.racemaster.race.RaceEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HistoryLineDaoTest {

    private lateinit var db: RacemasterDatabase
    private lateinit var dao: HistoryLineDao
    private var raceId: Long = 0

    private fun line(
        mode: HistoryMode,
        action: HistoryAction,
        lineNumber: Long,
        splitNumber: Int = 0,
        timestampMillis: Long = lineNumber,
    ) = HistoryLineEntity(
        raceId = raceId,
        mode = mode,
        action = action,
        splitNumber = splitNumber,
        lineNumber = lineNumber,
        timestampMillis = timestampMillis,
    )

    @Before
    fun setUp() = runTest {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            RacemasterDatabase::class.java,
        ).build()
        dao = db.historyLineDao()
        raceId = db.raceDao().insert(RaceEntity(label = "Test Race", createdAtMillis = 0L))
    }

    @After
    fun tearDown() {
        db.close()
    }

    // observeAllForRaceAndMode/getAllForRaceAndMode — unfiltered by action (RESET is no longer a
    // SQL-level boundary; the current-segment computation now happens entirely at the app layer,
    // see HistoryFold's own doc), but still strictly scoped by `mode`, since RESET/UNDO/START are
    // all shared action values across both families (see HistoryAction's own doc) and must never
    // leak across a `mode` scope regardless of which `action` they happen to carry.

    @Test
    fun scopedStrictlyByModeRegardlessOfSharedActionValues() = runTest {
        dao.insert(line(HistoryMode.TIME, HistoryAction.START, lineNumber = 1))
        dao.insert(line(HistoryMode.TIME, HistoryAction.SPLIT, lineNumber = 2))
        dao.insert(line(HistoryMode.BIBS, HistoryAction.RESET, lineNumber = 3))
        dao.insert(line(HistoryMode.TIME, HistoryAction.SPLIT, lineNumber = 4))

        val timeRows = dao.observeAllForRaceAndMode(raceId, HistoryMode.TIME).first()
        assertEquals(listOf(1L, 2L, 4L), timeRows.map { it.lineNumber })
    }

    @Test
    fun everyRowForTheModeIsReturnedIncludingResetAndUndoMarkers() = runTest {
        dao.insert(line(HistoryMode.BIBS, HistoryAction.FINISH, lineNumber = 1))
        dao.insert(line(HistoryMode.BIBS, HistoryAction.UNDO, lineNumber = 2))
        dao.insert(line(HistoryMode.BIBS, HistoryAction.RESET, lineNumber = 3))
        dao.insert(line(HistoryMode.BIBS, HistoryAction.FINISH, lineNumber = 4))
        dao.insert(line(HistoryMode.TIME, HistoryAction.SPLIT, lineNumber = 5))

        val bibsRows = dao.observeAllForRaceAndMode(raceId, HistoryMode.BIBS).first()
        assertEquals(listOf(1L, 2L, 3L, 4L), bibsRows.map { it.lineNumber })

        val timeRows = dao.observeAllForRaceAndMode(raceId, HistoryMode.TIME).first()
        assertEquals(listOf(5L), timeRows.map { it.lineNumber })
    }

    @Test
    fun getAllForRaceAndModeIsTheOneShotEquivalentOfTheFlow() = runTest {
        dao.insert(line(HistoryMode.BIBS, HistoryAction.PASS, lineNumber = 1))
        dao.insert(line(HistoryMode.BIBS, HistoryAction.PASS, lineNumber = 2))

        val snapshot = dao.getAllForRaceAndMode(raceId, HistoryMode.BIBS)
        assertEquals(listOf(1L, 2L), snapshot.map { it.lineNumber })
    }

    @Test
    fun observeAllForRaceReturnsBothModesInOneChronology() = runTest {
        dao.insert(line(HistoryMode.BIBS, HistoryAction.FINISH, lineNumber = 1))
        dao.insert(line(HistoryMode.TIME, HistoryAction.SPLIT, lineNumber = 2))
        dao.insert(line(HistoryMode.BIBS, HistoryAction.START, lineNumber = 3))

        val all = dao.observeAllForRace(raceId).first()
        assertEquals(listOf(3L, 2L, 1L), all.map { it.lineNumber })
    }

    // What a peer-sync pair exchanges: everything but the once-a-minute PING rows, which on a long-lived race are nearly
    // every row and stalled a newly paired phone's first transfer.
    @Test
    fun peerQueryLeavesOutPingsButKeepsEverythingElsePastTheCursor() = runTest {
        dao.insert(line(HistoryMode.BIBS, HistoryAction.START, lineNumber = 1))
        dao.insert(line(HistoryMode.BIBS, HistoryAction.PING, lineNumber = 2))
        dao.insert(line(HistoryMode.BIBS, HistoryAction.START, lineNumber = 3))
        dao.insert(line(HistoryMode.BIBS, HistoryAction.PING, lineNumber = 4))
        dao.insert(line(HistoryMode.BIBS, HistoryAction.UNDO, lineNumber = 5))

        assertEquals(listOf(1L, 3L, 5L), dao.getSinceLineNumberExcludingPings(raceId, 0).map { it.lineNumber })
        assertEquals(listOf(5L), dao.getSinceLineNumberExcludingPings(raceId, 3).map { it.lineNumber })
        // The general query is unchanged: the server and Mules still get the pings.
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), dao.getSinceLineNumber(raceId, 0).map { it.lineNumber })
    }

    @Test
    fun getSinceLineNumberIsUnscopedAcrossBothModes() = runTest {
        dao.insert(line(HistoryMode.BIBS, HistoryAction.FINISH, lineNumber = 1))
        dao.insert(line(HistoryMode.TIME, HistoryAction.SPLIT, lineNumber = 2))
        dao.insert(line(HistoryMode.BIBS, HistoryAction.START, lineNumber = 3))

        val since = dao.getSinceLineNumber(raceId, sinceLineNumber = 1)
        assertEquals(listOf(2L, 3L), since.map { it.lineNumber })
    }

    @Test
    fun unsyncedCountIsScopedPerMode() = runTest {
        dao.insert(line(HistoryMode.BIBS, HistoryAction.FINISH, lineNumber = 1))
        dao.insert(line(HistoryMode.TIME, HistoryAction.SPLIT, lineNumber = 2))

        assertEquals(1, dao.observeUnsyncedCountForRace(raceId, HistoryMode.BIBS).first())
        assertEquals(1, dao.observeUnsyncedCountForRace(raceId, HistoryMode.TIME).first())

        dao.markSynced(raceId, listOf(1L), syncedAtMillis = 1_000L)
        assertEquals(0, dao.observeUnsyncedCountForRace(raceId, HistoryMode.BIBS).first())
        assertEquals(1, dao.observeUnsyncedCountForRace(raceId, HistoryMode.TIME).first())
    }

    @Test
    fun markSyncedByLineNumberAppliesRegardlessOfMode() = runTest {
        dao.insert(line(HistoryMode.BIBS, HistoryAction.FINISH, lineNumber = 1))
        dao.insert(line(HistoryMode.TIME, HistoryAction.SPLIT, lineNumber = 2))

        dao.markSynced(raceId, listOf(1L, 2L), syncedAtMillis = 5_000L)

        assertEquals(0, dao.observeUnsyncedCountForRace(raceId, HistoryMode.BIBS).first())
        assertEquals(0, dao.observeUnsyncedCountForRace(raceId, HistoryMode.TIME).first())
    }

    // observeUnsyncedCountAcrossAllRaces/observeLastSyncedAtMillisAcrossAllRaces — the
    // device-wide counterparts to the per-race/per-mode queries above, feeding Mule Mode's own
    // aggregate status line now that self-push builds its payload fresh from this table each
    // tick rather than staging a copy elsewhere (see MuleRepository.unsyncedCount's own doc).

    @Test
    fun unsyncedCountAcrossAllRacesSpansEveryRaceNotJustOne() = runTest {
        val otherRaceId = db.raceDao().insert(RaceEntity(label = "Other Race", createdAtMillis = 0L))
        dao.insert(line(HistoryMode.TIME, HistoryAction.SPLIT, lineNumber = 1))
        dao.insert(
            HistoryLineEntity(
                raceId = otherRaceId,
                mode = HistoryMode.BIBS,
                action = HistoryAction.FINISH,
                splitNumber = 1,
                lineNumber = 1L,
                timestampMillis = 0L,
            ),
        )

        assertEquals(2, dao.observeUnsyncedCountAcrossAllRaces().first())

        dao.markSynced(raceId, listOf(1L), syncedAtMillis = 1_000L)
        assertEquals(1, dao.observeUnsyncedCountAcrossAllRaces().first())
    }

    @Test
    fun lastSyncedAtMillisAcrossAllRacesIsTheMostRecentRegardlessOfRace() = runTest {
        val otherRaceId = db.raceDao().insert(RaceEntity(label = "Other Race", createdAtMillis = 0L))
        dao.insert(line(HistoryMode.TIME, HistoryAction.SPLIT, lineNumber = 1))
        dao.insert(
            HistoryLineEntity(
                raceId = otherRaceId,
                mode = HistoryMode.BIBS,
                action = HistoryAction.FINISH,
                splitNumber = 1,
                lineNumber = 1L,
                timestampMillis = 0L,
            ),
        )
        assertNull(dao.observeLastSyncedAtMillisAcrossAllRaces().first())

        dao.markSynced(raceId, listOf(1L), syncedAtMillis = 1_000L)
        dao.markSynced(otherRaceId, listOf(1L), syncedAtMillis = 5_000L)
        assertEquals(5_000L, dao.observeLastSyncedAtMillisAcrossAllRaces().first())
    }

    @Test
    fun lastActivityAtMillisIsTheMostRecentTimestampForThatRaceOnly() = runTest {
        val otherRaceId = db.raceDao().insert(RaceEntity(label = "Other Race", createdAtMillis = 0L))
        dao.insert(line(HistoryMode.TIME, HistoryAction.SPLIT, lineNumber = 1, timestampMillis = 1_000L))
        dao.insert(line(HistoryMode.TIME, HistoryAction.SPLIT, lineNumber = 2, timestampMillis = 2_000L))
        dao.insert(
            HistoryLineEntity(
                raceId = otherRaceId,
                mode = HistoryMode.TIME,
                action = HistoryAction.SPLIT,
                splitNumber = 1,
                lineNumber = 1L,
                timestampMillis = 9_000L,
            ),
        )

        assertEquals(2_000L, dao.observeLastActivityAtMillis(raceId).first())
        assertEquals(9_000L, dao.observeLastActivityAtMillis(otherRaceId).first())
    }

    @Test
    fun lastActivityAtMillisIsNullForARaceWithNoHistoryYet() = runTest {
        assertNull(dao.observeLastActivityAtMillis(raceId).first())
    }

    // Confirmed in the field ("fx_tec" phone, Mule mode): a mule catching up on a large backlog
    // in one round marked hundreds of lines synced in a single markSynced() call, and the
    // straight `lineNumber IN (:lineNumbers)` query this used to compile to blew through
    // SQLite's own per-statement bound-parameter cap ("too many SQL variables" — see
    // SQLITE_MAX_IN_LIST_PARAMS's own doc). markSynced now chunks internally, so this must
    // succeed (not throw) and mark every one of a batch well past that cap, not just the first
    // chunk's worth.
    @Test
    fun markSyncedHandlesABatchLargerThanSqlitesInListParamCap() = runTest {
        val lineNumbers = (1L..2_500L).toList()
        for (n in lineNumbers) dao.insert(line(HistoryMode.BIBS, HistoryAction.FINISH, lineNumber = n))

        dao.markSynced(raceId, lineNumbers, syncedAtMillis = 1_000L)

        assertEquals(0, dao.observeUnsyncedCountForRace(raceId, HistoryMode.BIBS).first())
    }
}
