package mobile.racemaster.bibsmode

import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import mobile.racemaster.clocksync.AppClock
import mobile.racemaster.data.db.RacemasterDatabase
import mobile.racemaster.entrylog.CLOCK_SPLIT_NUMBER
import mobile.racemaster.entrylog.EntryLogModeEngine
import mobile.racemaster.entrylog.GoTarget
import mobile.racemaster.entrylog.HistoryAction
import mobile.racemaster.entrylog.HistoryLineDao
import mobile.racemaster.entrylog.HistoryLineEntity
import mobile.racemaster.entrylog.HistoryMode
import mobile.racemaster.entrylog.ModeProgressColumns
import mobile.racemaster.race.RaceDao
import mobile.racemaster.race.RaceEntity
import mobile.racemaster.race.RaceRepository
import mobile.racemaster.settings.AppMode

private class BibsProgressColumns(private val raceDao: RaceDao) : ModeProgressColumns {
    override fun nextSplitOf(race: RaceEntity) = race.bibsModeNextSplit
    override suspend fun incrementCounter(raceId: Long) = raceDao.incrementBibsCounter(raceId)
    override suspend fun decrementCounter(raceId: Long) = raceDao.decrementBibsCounter(raceId)
    override suspend fun resetCounters(raceId: Long) = raceDao.resetBibsMode(raceId)
    override suspend fun setCounterTo(raceId: Long, value: Int) = raceDao.setBibsModeNextSplit(raceId, value)
    override suspend fun clearStartedAt(raceId: Long) = raceDao.clearBibsModeStartedAt(raceId)
}

/** Bibs Mode's own thin wrapper around [EntryLogModeEngine] — every method here is a direct
 *  delegation except [startBibsMode], which is genuinely Bibs-specific (see
 *  [EntryLogModeEngine]'s own doc for why "start" isn't part of the shared engine). Public
 *  method names/signatures are unchanged from before this class was generalized, so nothing
 *  downstream (BibsModeViewModel, AppContainer, ...) needed to change. */
class BibsModeRepository(
    private val db: RacemasterDatabase,
    private val raceDao: RaceDao,
    private val historyLineDao: HistoryLineDao,
    raceRepository: RaceRepository,
) {
    private val engine = EntryLogModeEngine(
        HistoryMode.BIBS, AppMode.BIBS, db, raceDao, historyLineDao, raceRepository,
        BibsProgressColumns(raceDao), startMarkerAction = HistoryAction.CLOCK,
    )

    fun observeCurrentSegmentEntries(raceId: Long): Flow<List<HistoryLineEntity>> = engine.observeCurrentSegmentEntries(raceId)

    fun observeHasMultipleVisitsEver(raceId: Long): Flow<Boolean> = engine.observeHasMultipleVisitsEver(raceId)

    fun observeUnsyncedCount(raceId: Long): Flow<Int> = engine.observeUnsyncedCount(raceId)

    fun observeLastSyncedAtMillis(raceId: Long): Flow<Long?> = engine.observeLastSyncedAtMillis(raceId)

    // The Clock marker is a fixed split #0 outside the normal 1,2,3... sequence (see
    // CLOCK_SPLIT_NUMBER), so it doesn't consume the display counter — it still consumes a
    // permanent line number, same as every other row. Deliberately a separate, explicit action
    // rather than something race creation (or a mode switch onto an already-active race — see
    // ModePickerViewModel) does automatically: this is what makes opening Bibs Mode
    // side-effect-free to just look at, exactly like Time Mode's own Start button — nothing is
    // written until the operator actually presses Start. Also sets
    // RaceEntity.bibsModeStartedAtMillis, exactly like Time's own start method — the Clock row
    // above is still written (it's a real logged event, kept for the permanent record), but
    // is no longer what "started" is derived from; see that field's own doc for why. Its own
    // MODE_START boundary marker (see that action's own doc) is written earlier, up front, by
    // RaceRepository.recordModeStart (Setup Race / Relocate) — this only writes the real Clock
    // marker itself.
    suspend fun startBibsMode(raceId: Long, startedAtMillis: Long = AppClock.nowMillis()) {
        engine.ensureOpenSegment(raceId)
        db.withTransaction {
            val race = raceDao.getById(raceId) ?: return@withTransaction
            raceDao.setBibsModeStartedAt(raceId, startedAtMillis)
            historyLineDao.insert(
                HistoryLineEntity(
                    raceId = raceId,
                    mode = HistoryMode.BIBS,
                    action = HistoryAction.CLOCK,
                    bibNumber = null,
                    splitNumber = CLOCK_SPLIT_NUMBER,
                    lineNumber = race.nextLineNumber,
                    note = null,
                    timestampMillis = startedAtMillis,
                ),
            )
            raceDao.incrementLineNumber(raceId)
        }
    }

    suspend fun recordEntry(raceId: Long, action: HistoryAction, bibNumber: Int?, note: String?, timestampMillis: Long = AppClock.nowMillis()) =
        engine.recordEntry(raceId, action, bibNumber, note, timestampMillis)

    suspend fun updateEntry(id: Long, bibNumber: Int?, action: HistoryAction, note: String?) = engine.updateEntry(id, bibNumber, action, note)

    /** Sets entry [id]'s time to now (or [timestampMillis]) — see [EntryLogModeEngine.restampEntry]. */
    suspend fun restampEntry(id: Long, timestampMillis: Long = AppClock.nowMillis()) = engine.restampEntry(id, timestampMillis)

    /** GO pressed for [target] — see [EntryLogModeEngine.recordGo]. */
    suspend fun go(raceId: Long, target: GoTarget, restampId: Long, atMillis: Long = AppClock.nowMillis()) =
        engine.recordGo(raceId, target, restampId, atMillis)

    fun observeGoTargets(raceId: Long): Flow<Set<GoTarget>> = engine.observeGoTargets(raceId)

    suspend fun getEntry(id: Long): HistoryLineEntity? = engine.getEntry(id)

    suspend fun undoMostRecent(raceId: Long) = engine.undoMostRecent(raceId)

    suspend fun resetBibsMode(raceId: Long, resetAtMillis: Long = AppClock.nowMillis()) = engine.reset(raceId, resetAtMillis)
}
