package mobile.racemaster.entrylog

import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import mobile.racemaster.clocksync.AppClock
import mobile.racemaster.data.db.RacemasterDatabase
import mobile.racemaster.race.RaceDao
import mobile.racemaster.race.RaceEntity
import mobile.racemaster.race.RaceRepository
import mobile.racemaster.settings.AppMode

// The Clock marker's fixed split number, outside the normal 1,2,3... sequence — see
// BibsModeRepository.startBibsMode — so it doesn't consume Bibs' own display counter (see
// NO_SPLIT_ACTIONS' own doc for the same idea applied to RETIRE).
const val CLOCK_SPLIT_NUMBER = 0

// Root row kinds that must never be edited or undone through the generic path — Undo/Edit
// guards below key off this set, keyed off the ROOT row (never the target/echo) so the guard
// holds even if a bug elsewhere let an echo's displayed action drift from its root. None of
// these are ever actually reachable here anyway (all excluded from the live view's own fold
// input — see HistoryFold.currentSegmentRows), but listed for the same belt-and-braces reason.
private val NON_EDITABLE_ROOT_ACTIONS = setOf(
    HistoryAction.RESET, HistoryAction.UNDO,
    HistoryAction.MODE_START, HistoryAction.LOCATION, HistoryAction.NEW_RACE, HistoryAction.PING, HistoryAction.GO,
)

// RETIRE never crosses the timing point at all, so it gets no splitNumber and doesn't consume
// the shared counter — see HistoryLineEntity.splitNumber's own doc. PASS, by contrast, DOES get
// one: a CPn-location Bibs entry is never paired with a Time Mode device the way the finish line
// is, so its splitNumber never aligns with any real timing split, but it's still wanted as a
// plain running count of "how many have passed since Start/Reset" — exactly the same counter
// mechanism already used for FINISH, just repurposed here as a count rather than a split-time
// index. CLOCK is here too — the fixed Start marker never consumed the counter either (see
// CLOCK_SPLIT_NUMBER's own doc); undoing it must not decrement one (see Part 5's own doc on
// undoMostRecent's CLOCK branch below for why undoing Clock is now reachable at all).
private val NO_SPLIT_ACTIONS = setOf(HistoryAction.RETIRE, HistoryAction.CLOCK)

/** Per-mode wiring for the display-counter/started-at [RaceEntity] columns [EntryLogModeEngine]
 *  needs — implemented by `BibsModeRepository`, a thin pass-through to Bibs' own dedicated
 *  [RaceDao] queries/[RaceEntity] fields. Kept separate from the engine itself since this is the
 *  one piece genuinely specific to the mode (its own column names) — the same reason TIME/BIBS
 *  each got a fully separate column pair rather than sharing one. (CP Mode used to be a second
 *  implementation here, following that same pattern, before it was removed — see TODO.md: "A
 *  rationalisation". The engine stays parameterized over [HistoryMode] rather than being
 *  collapsed into BibsModeRepository directly, in case a future mode needs this same segmented
 *  entry-logging shape again.) */
interface ModeProgressColumns {
    fun nextSplitOf(race: RaceEntity): Int
    suspend fun incrementCounter(raceId: Long)
    suspend fun decrementCounter(raceId: Long)
    suspend fun resetCounters(raceId: Long)

    // Relocation's own counter reset/restore/resume (see RaceRepository.recordModeStart and this
    // engine's own undoMostRecent LOCATION branch) — deliberately narrower than resetCounters,
    // which also clears startedAtMillis and would wrongly kick an in-progress mode back to
    // pre-Start state.
    suspend fun setCounterTo(raceId: Long, value: Int)

    // Undoing the mode's own fixed Clock/Start marker (see undoMostRecent's own CLOCK branch) —
    // timestamp-only, deliberately never touches the counter (see NO_SPLIT_ACTIONS' own doc).
    suspend fun clearStartedAt(raceId: Long)
}

/**
 * The mode-agnostic core behind `BibsModeRepository` — segmented, LOCATION-anchored entry
 * logging (see [HistoryFold]'s own doc) with append-only edit/undo semantics (see
 * [foldLatestVisible]), generalized over which [HistoryMode] family it's serving and which
 * [RaceEntity] columns track that family's own display counter/started-at state (see
 * [ModeProgressColumns]). Lifted verbatim from `BibsModeRepository`'s original method bodies,
 * parameterized rather than duplicated — originally so CP Mode's near-identical logic never
 * needed its own hand-copied twin (see [ModeProgressColumns]'s own doc for why CP was later
 * removed), and still parameterized in case a future mode needs this same shape again.
 *
 * Deliberately does **not** include a "start" method: Bibs Mode starts by inserting a fixed
 * Clock marker row (a permanent split #0 outside the normal sequence, consuming a real line
 * number but not the display counter — see [CLOCK_SPLIT_NUMBER]) *and* setting its own
 * [RaceEntity] started-at timestamp — different enough from a generic shared method (and from
 * Time Mode's own unrelated stopwatch-start shape) that it isn't worth forcing in here. Bibs'
 * own thin repository keeps its own trivial start method instead (`BibsModeRepository.startBibsMode`).
 */
internal class EntryLogModeEngine(
    private val mode: HistoryMode,
    private val appMode: AppMode,
    private val db: RacemasterDatabase,
    private val raceDao: RaceDao,
    private val historyLineDao: HistoryLineDao,
    private val raceRepository: RaceRepository,
    private val columns: ModeProgressColumns,
    // The mode's own fixed Start marker action — CLOCK for Bibs, START for Time — written
    // directly by each mode's own thin start method (never through recordEntry), but still
    // undoable through the generic path below, so undoMostRecent needs to know which action to
    // treat as "this mode's own Start marker" rather than hardcoding one family's value.
    private val startMarkerAction: HistoryAction,
) {
    // The live current-segment view — see HistoryFold.currentSegmentRows' own doc for exactly
    // what "current segment" now means (a LOCATION-anchored, walkable-by-Reset, resumable-by-
    // relocating-back union of one or more visits, no longer a single SQL RESET wall).
    fun observeCurrentSegmentEntries(raceId: Long): Flow<List<HistoryLineEntity>> =
        historyLineDao.observeAllForRaceAndMode(raceId, mode).map { raw -> currentSegment(raw) }

    // More than this race's very first-ever LOCATION marker for [mode] — i.e. this isn't the
    // first time [mode] has ever been set up for this race (TODO.md: Bibs' own Start screen
    // should only ever show for that genuinely first visit, never again once the operator has
    // already relocated — or switched back into this mode — at least once before). A Reset
    // never writes a new LOCATION row (only the RESET marker that excludes the old one from the
    // current segment — see HistoryFold's own doc), so this count is unaffected by how many
    // times a given visit has been reset, unlike RaceEntity.bibsModeStartedAtMillis, which Reset
    // clears back to null and so can't tell "never started" apart from "started before, now
    // reset" on its own.
    fun observeHasMultipleVisitsEver(raceId: Long): Flow<Boolean> =
        historyLineDao.observeAllForRaceAndMode(raceId, mode)
            .map { raw -> raw.count { it.action == HistoryAction.LOCATION } > 1 }

    private fun currentSegment(raw: List<HistoryLineEntity>): List<HistoryLineEntity> =
        currentSegmentRows(
            raw,
            { it.lineNumber },
            { it.refLineNumber },
            { it.note },
            { it.action == HistoryAction.LOCATION },
            { it.action == HistoryAction.RESET },
            { it.action == HistoryAction.UNDO },
            { it.action == HistoryAction.MODE_START || it.action == HistoryAction.NEW_RACE || it.action == HistoryAction.RESET || it.action == HistoryAction.PING || it.action == HistoryAction.GO },
            // Only Bibs is location-aware (TODO.md: "A rationalisation" — "bibs (location aware)
            // and time (as now)") — Time's own current segment merges every not-yet-reset visit
            // regardless of note, since it records irrespective of where the device is.
            locationAware = mode == HistoryMode.BIBS,
        )

    fun observeUnsyncedCount(raceId: Long): Flow<Int> = historyLineDao.observeUnsyncedCountForRace(raceId, mode)

    // For EditEntryScreen's own one-shot load-by-id on open — a dedicated screen (reached by
    // navigating, not composed inline over the live list) has no already-loaded row of its own
    // to read from, unlike the old inline editor which just filtered the live screen's own
    // uiState.entries.
    suspend fun getEntry(id: Long): HistoryLineEntity? = historyLineDao.getById(id)

    fun observeLastSyncedAtMillis(raceId: Long): Flow<Long?> = historyLineDao.observeLastSyncedAtMillis(raceId, mode)

    suspend fun recordEntry(
        raceId: Long,
        action: HistoryAction,
        bibNumber: Int?,
        note: String?,
        timestampMillis: Long = AppClock.nowMillis(),
    ) {
        db.withTransaction {
            val race = raceDao.getById(raceId) ?: return@withTransaction
            val splitNumber = if (action in NO_SPLIT_ACTIONS) {
                null
            } else {
                columns.nextSplitOf(race).also { columns.incrementCounter(raceId) }
            }
            historyLineDao.insert(
                HistoryLineEntity(
                    raceId = raceId,
                    mode = mode,
                    action = action,
                    bibNumber = if (action in BIB_REQUIRED_ACTIONS) bibNumber else null,
                    splitNumber = splitNumber,
                    lineNumber = race.nextLineNumber,
                    note = note,
                    timestampMillis = timestampMillis,
                ),
            )
            raceDao.incrementLineNumber(raceId)
        }
    }

    // splitNumber is assigned once at creation and is never touched here — it stays stable
    // across edits, exactly like Time Mode's own split-label editing never touches its number.
    //
    // Append-only: rather than mutating the existing row, this inserts a new "echo" row that
    // copies every field from the row currently being edited (crucially timestampMillis and
    // splitNumber) with only bibNumber/action/note changed — the original stays untouched in
    // the permanent history. refLineNumber is flattened to the ROOT row (never an intermediate
    // echo) so reconstructing "what's visible" only ever needs one level of grouping (see
    // HistoryFold). Refuses to edit a row whose ROOT is a Reset/Undo marker, and pins the
    // action to CLOCK if the root is a Clock row — defense-in-depth so either mode's own
    // Clock row's note-only edit path (see EditEntryScreen's own CLOCK branch) can never be
    // defeated by a direct updateEntry call with a different action.
    suspend fun updateEntry(id: Long, bibNumber: Int?, action: HistoryAction, note: String?) {
        db.withTransaction {
            val existing = historyLineDao.getById(id) ?: return@withTransaction
            val rootLineNumber = existing.refLineNumber ?: existing.lineNumber
            val root = historyLineDao.getByLineNumber(existing.raceId, rootLineNumber) ?: return@withTransaction
            if (root.action in NON_EDITABLE_ROOT_ACTIONS) return@withTransaction
            val effectiveAction = if (root.action == HistoryAction.CLOCK) HistoryAction.CLOCK else action
            val race = raceDao.getById(existing.raceId) ?: return@withTransaction
            historyLineDao.insert(
                existing.copy(
                    id = 0,
                    lineNumber = race.nextLineNumber,
                    bibNumber = if (effectiveAction in BIB_REQUIRED_ACTIONS) bibNumber else null,
                    action = effectiveAction,
                    note = note,
                    refLineNumber = rootLineNumber,
                    syncedAtMillis = null,
                ),
            )
            raceDao.incrementLineNumber(existing.raceId)
        }
    }

    // Moves an existing entry's time to [timestampMillis] — Bibs Mode's GO, which "stages" a start (the bib is typed and saved as
    // it is entered) and then fixes its real time at the instant the operator presses GO. Append-only like [updateEntry]: an echo
    // row is inserted with every field of the row being edited kept except timestampMillis, pointing at the ROOT row, so the
    // fold shows the new time in the same list position and the original stays in the history. A Clock row (the mode's own start
    // marker) is never re-stamped.
    suspend fun restampEntry(id: Long, timestampMillis: Long) {
        db.withTransaction {
            val existing = historyLineDao.getById(id) ?: return@withTransaction
            val rootLineNumber = existing.refLineNumber ?: existing.lineNumber
            val root = historyLineDao.getByLineNumber(existing.raceId, rootLineNumber) ?: return@withTransaction
            if (root.action in NON_EDITABLE_ROOT_ACTIONS || root.action == HistoryAction.CLOCK) return@withTransaction
            val race = raceDao.getById(existing.raceId) ?: return@withTransaction
            historyLineDao.insert(
                existing.copy(
                    id = 0,
                    lineNumber = race.nextLineNumber,
                    refLineNumber = rootLineNumber,
                    timestampMillis = timestampMillis,
                    syncedAtMillis = null,
                ),
            )
            raceDao.incrementLineNumber(existing.raceId)
        }
    }

    // GO pressed for [target], this phone's own entry (see HistoryAction.GO): writes the GO row and sets the entry's time ([restampId],
    // its current row) to [atMillis] in the same transaction so the two never disagree. GO only ever acts on this phone's own start;
    // a paired phone's reflected start is changed by asking its author.
    suspend fun recordGo(raceId: Long, target: GoTarget, restampId: Long, atMillis: Long) {
        db.withTransaction {
            val race = raceDao.getById(raceId) ?: return@withTransaction
            historyLineDao.insert(
                HistoryLineEntity(
                    raceId = raceId,
                    mode = mode,
                    action = HistoryAction.GO,
                    bibNumber = null,
                    splitNumber = null,
                    lineNumber = race.nextLineNumber,
                    note = goNote(target),
                    timestampMillis = atMillis,
                ),
            )
            raceDao.incrementLineNumber(raceId)
            restampEntry(restampId, atMillis)
        }
    }

    // The entries GO has been pressed for by this phone: the GO rows it wrote. The paired phone's GO rows arrive as peer rows, and name its own
    // device id, so they never affect the state of this phone's entries.
    fun observeGoTargets(raceId: Long): Flow<Set<GoTarget>> =
        historyLineDao.observeAllForRaceAndMode(raceId, mode)
            .map { raw -> raw.filter { it.action == HistoryAction.GO }.mapNotNull { parseGoNote(it.note) }.toSet() }

    // Scoped to the current segment (see observeCurrentSegmentEntries above and
    // HistoryFold.currentSegmentRows) — a Reset marker (and everything it closed) is never
    // reachable here once that segment has been closed, with no separate guard needed for it.
    //
    // Append-only: rather than deleting the target row, this inserts an "undo marker"
    // (action = UNDO, refLineNumber = the target's ROOT) that HistoryFold treats as hiding its
    // whole logical entry — the original row(s) stay untouched in the permanent history. "Undo"
    // always targets the top of the FOLDED list (the most recent still-visible logical entry),
    // not literally the last-appended raw row, which could itself be an edit-echo of an OLDER
    // entry — undoing "the last thing that happened" means hiding that entry entirely, never
    // partially reverting an edit. Race-state side effects are keyed off the ROOT row's action,
    // never the target's, for the same robustness reason.
    suspend fun undoMostRecent(raceId: Long) {
        db.withTransaction {
            val raw = historyLineDao.getAllForRaceAndMode(raceId, mode)
            val current = currentSegment(raw)
            // Never targets a LOCATION row — relocating is undone only by relocating back to
            // where you came from (TODO.md), never by Undo reaching across it. Without this
            // skip, relocating BACK to an already-visited location merges its old, real content
            // into the current view (see HistoryFold.currentSegmentVisits), but the resumed
            // visit's own brand-new LOCATION marker has a higher lineNumber than that merged-in
            // content — so a plain firstOrNull() would hand Undo the relocate marker itself
            // instead of the real entry the operator is actually looking at (confirmed as a real,
            // reachable bug).
            val target = current.firstOrNull { it.action != HistoryAction.LOCATION } ?: return@withTransaction
            val rootLineNumber = target.refLineNumber ?: target.lineNumber
            val root = raw.first { it.lineNumber == rootLineNumber }
            val race = raceDao.getById(raceId) ?: return@withTransaction
            historyLineDao.insert(
                HistoryLineEntity(
                    raceId = raceId,
                    mode = mode,
                    action = HistoryAction.UNDO,
                    // Copied from the root row purely so the undo marker itself can show which
                    // bib got undone — never treated as a real bib record itself, since UNDO
                    // isn't in BIB_REQUIRED_ACTIONS.
                    bibNumber = root.bibNumber,
                    splitNumber = root.splitNumber,
                    lineNumber = race.nextLineNumber,
                    note = null,
                    timestampMillis = AppClock.nowMillis(),
                    refLineNumber = rootLineNumber,
                ),
            )
            raceDao.incrementLineNumber(raceId)
            when {
                // Undoing the mode's own fixed Clock/Start marker now returns the screen to its
                // pre-Start state, matching Time Mode's own START branch — TODO.md's "undo last
                // in time mode includes the initial start, in bibs/cp mode it does not, make
                // them consistent - make bibs/cp like time". Timestamp-only clear (see
                // ModeProgressColumns.clearStartedAt's own doc) — the counter was never consumed
                // by Clock in the first place (see NO_SPLIT_ACTIONS), so nothing to restore there.
                root.action == startMarkerAction -> columns.clearStartedAt(raceId)
                // RETIRE never consumed the counter in the first place (see recordEntry/
                // NO_SPLIT_ACTIONS), so undoing one must not decrement it either.
                root.action !in NO_SPLIT_ACTIONS -> columns.decrementCounter(raceId)
            }
        }
    }

    // Closes the current segment (see RaceRepository.closeCurrentSegment's own doc — one or more
    // RESET rows, walkable by pressing Reset again) and clears the display counter/started-at
    // back to their pre-start defaults.
    suspend fun reset(raceId: Long, resetAtMillis: Long = AppClock.nowMillis()) {
        raceRepository.closeCurrentSegment(raceId, mode, resetAtMillis)
    }

    // Exposed so Bibs' own thin start method (BibsModeRepository.startBibsMode) can call the
    // same defensive self-heal Time Mode's own startStopwatch does before writing its Clock row
    // — see RaceRepository.ensureOpenSegment's own doc for what this guards against and why it's
    // normally a no-op. [appMode] is threaded through the constructor rather than each start
    // method passing its own literal, so this stays a single, un-duplicated call site.
    suspend fun ensureOpenSegment(raceId: Long) {
        raceRepository.ensureOpenSegment(raceId, appMode)
    }
}
