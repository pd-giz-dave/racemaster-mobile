package mobile.racemaster.entrylog

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow
import mobile.racemaster.data.db.SQLITE_MAX_IN_LIST_PARAMS

@Dao
interface HistoryLineDao {
    // Full, permanent history across BOTH modes, for Race History's one true chronology —
    // replaces the old separate FinishSplitDao/BibEntryDao observeAllForRace queries (each of
    // which only ever saw its own table). Ordered by lineNumber (a strictly-increasing,
    // race-wide insertion sequence regardless of mode), not id — this is what makes a single
    // ORDER BY correct for both families, including the old fixed-Clock-row edge case
    // (BibEntryDao used to special-case this via `id DESC`; lineNumber already gives the same
    // guarantee since it's assigned in true insertion order too).
    @Query("SELECT * FROM history_lines WHERE raceId = :raceId ORDER BY lineNumber DESC")
    fun observeAllForRace(raceId: Long): Flow<List<HistoryLineEntity>>

    // Every row this race has ever written for ONE mode, completely unfiltered by action —
    // RESET is no longer a hard SQL boundary (see HistoryFold's own doc): the current segment is
    // now computed entirely at the app layer, from LOCATION/RESET's own refLineNumber
    // relationships, which requires seeing every row, not just whatever's after the last Reset.
    @Query("SELECT * FROM history_lines WHERE raceId = :raceId AND mode = :mode ORDER BY lineNumber")
    fun observeAllForRaceAndMode(raceId: Long, mode: HistoryMode): Flow<List<HistoryLineEntity>>

    // One-shot (non-Flow) snapshot of the exact same rows as observeAllForRaceAndMode — for use
    // inside a transactional Undo/Edit/Reset, which needs to compute the current segment itself
    // rather than subscribe to a live Flow.
    @Query("SELECT * FROM history_lines WHERE raceId = :raceId AND mode = :mode ORDER BY lineNumber")
    suspend fun getAllForRaceAndMode(raceId: Long, mode: HistoryMode): List<HistoryLineEntity>

    // Fetches whatever row the UI is currently pointing at for an edit — may itself already
    // be an edit-echo, not necessarily the root.
    @Query("SELECT * FROM history_lines WHERE id = :id")
    suspend fun getById(id: Long): HistoryLineEntity?

    // Resolves a root row (an echo/undo-marker's refLineNumber always points here) so
    // Undo/Edit guards and race-state side effects can be keyed off the immutable original
    // rather than whatever the latest echo displays.
    @Query("SELECT * FROM history_lines WHERE raceId = :raceId AND lineNumber = :lineNumber")
    suspend fun getByLineNumber(raceId: Long, lineNumber: Long): HistoryLineEntity?

    @Insert
    suspend fun insert(entry: HistoryLineEntity): Long

    @Query("DELETE FROM history_lines WHERE raceId = :raceId")
    suspend fun deleteAllForRace(raceId: Long)

    // Races reduced to a deletion tombstone (see RaceRepository.requestDeleteRace) — a NEW_RACE
    // row noted "Deleted" only ever exists as such a race's one remaining line.
    @Query("SELECT DISTINCT raceId FROM history_lines WHERE `action` = 'NEW_RACE' AND note = 'Deleted'")
    fun observePendingDeleteRaceIds(): Flow<List<Long>>

    // Unscoped (both modes) — delta-sync snapshot spanning every segment of every mode this
    // device has recorded, past whatever the requester already has. Deliberately NOT scoped
    // to whichever AppMode screen happens to be showing: a mixed-mode race must still sync
    // everything it holds regardless of which mode the operator currently has open. Two
    // callers: a genuine BLE pull request from another Mule (PeripheralSyncService.
    // streamRecords), and MuleRepository.pushToServer building this device's own self-push
    // payload fresh on every tick — the two are otherwise identical from this query's own
    // point of view, since "what's new since line N" means the same thing either way.
    @Query("SELECT * FROM history_lines WHERE raceId = :raceId AND lineNumber > :sinceLineNumber ORDER BY lineNumber")
    suspend fun getSinceLineNumber(raceId: Long, sinceLineNumber: Long): List<HistoryLineEntity>

    // [getSinceLineNumber] without the PING rows: what two phones in a peer-sync pair send each other. A PING is a
    // once-a-minute "this phone is alive" line that only the server and Mules want; peer sync never shows or folds it
    // (PeerRowFold), yet on a long-lived race it is nearly every row (24,673 of 24,796 on a test phone), so sending it made a
    // newly paired phone pull ~11,000 BLE chunks, and that stream stalled before the pair ever merged anything.
    @Query("SELECT * FROM history_lines WHERE raceId = :raceId AND lineNumber > :sinceLineNumber AND action != 'PING' ORDER BY lineNumber")
    suspend fun getSinceLineNumberExcludingPings(raceId: Long, sinceLineNumber: Long): List<HistoryLineEntity>

    // Rows at or below [sinceLineNumber] (so already sent to a peer) that were confirmed synced after [syncedSinceMillis]: what
    // lets a paired phone bring its copy's sync state up to date (see PeerHello.syncedSinceMillis).
    @Query("SELECT * FROM history_lines WHERE raceId = :raceId AND lineNumber <= :sinceLineNumber AND action != 'PING' AND syncedAtMillis > :syncedSinceMillis ORDER BY lineNumber")
    suspend fun getSyncedAfterExcludingPings(raceId: Long, sinceLineNumber: Long, syncedSinceMillis: Long): List<HistoryLineEntity>

    // The highest line number this race has written, re-emitted on every insert. What the web app's
    // long-held "wait" request (LocalHttpServer's /api/local/{raceLabel}/wait) wakes on, so a bib closed
    // on a Close phone reaches the laptop the moment it is written rather than at its next poll. Null
    // while the race has no lines.
    @Query("SELECT MAX(lineNumber) FROM history_lines WHERE raceId = :raceId")
    fun observeMaxLineNumber(raceId: Long): Flow<Long?>

    @Query("SELECT COUNT(*) FROM history_lines WHERE raceId = :raceId AND mode = :mode AND syncedAtMillis IS NULL")
    fun observeUnsyncedCountForRace(raceId: Long, mode: HistoryMode): Flow<Int>

    // Total row count this race has ever written, across every mode/segment — Race History's own
    // "N entries from <device>" line. Unscoped by mode/action (every marker and real split
    // counts) — the same permanent, ever-growing count RaceEntity.nextLineNumber - 1 tracks, just
    // sourced from the real rows rather than that counter, so it stays correct independent of it.
    @Query("SELECT COUNT(*) FROM history_lines WHERE raceId = :raceId")
    fun observeEntryCount(raceId: Long): Flow<Int>

    // Unscoped-by-mode counterpart to observeLastSyncedAtMillis(raceId, mode) above — Race
    // History's own list row needs this race's overall last-synced moment regardless of which
    // mode(s) it recorded in, without combining three separate per-mode flows the way
    // RaceHistoryDetailViewModel's lastSyncedFlow does (same result here in one query, since
    // MAX() across all this race's rows is identical to the max of the three per-mode MAX()es).
    @Query("SELECT MAX(syncedAtMillis) FROM history_lines WHERE raceId = :raceId")
    fun observeLastSyncedAtMillisForRace(raceId: Long): Flow<Long?>

    // Most recent time this race's rows for THIS mode were confirmed synced somewhere — either
    // a genuinely different physical Mule acking a BLE pull (PeripheralSyncService.markSynced),
    // or (for this device's own self-push) MuleRepository.pushToServer's own server-status
    // check confirming a line actually landed, not merely being handed off locally.
    @Query("SELECT MAX(syncedAtMillis) FROM history_lines WHERE raceId = :raceId AND mode = :mode")
    fun observeLastSyncedAtMillis(raceId: Long, mode: HistoryMode): Flow<Long?>

    // The same signal as observeUnsyncedCountForRace/observeLastSyncedAtMillis above, but
    // unscoped to any one race or mode — every row this device has ever recorded, across every
    // race. Feeds Mule Mode's own aggregate status line (MuleRepository.unsyncedCount/
    // lastSyncedAtMillis), which needs to reflect this device's own outstanding pushes
    // alongside whatever it's holding for other devices, now that self-push builds its payload
    // fresh from this table each tick rather than staging a copy into pulled_records.
    @Query("SELECT COUNT(*) FROM history_lines WHERE syncedAtMillis IS NULL")
    fun observeUnsyncedCountAcrossAllRaces(): Flow<Int>

    @Query("SELECT MAX(syncedAtMillis) FROM history_lines")
    fun observeLastSyncedAtMillisAcrossAllRaces(): Flow<Long?>

    // How recently this race's own history was actually edited — used by
    // MuleRepository.pushToServer to decide whether a race with no pulled_records activity of
    // its own (i.e. every race, now that self-push no longer touches that table) is still
    // worth re-checking against the server, and by Race History to show a local race as "too
    // old for server sync" the same way a Mule-pulled source already does. Deliberately sourced
    // from the real data's own timestamps, not a sync-bookkeeping proxy.
    @Query("SELECT MAX(timestampMillis) FROM history_lines WHERE raceId = :raceId")
    fun observeLastActivityAtMillis(raceId: Long): Flow<Long?>

    // Mode-scoped counterpart to observeLastActivityAtMillis above — used by the Ping heartbeat
    // loop (see HistoryAction.PING's own doc) to decide whether a started mode has gone quiet
    // long enough to write one. A one-shot suspend query (not a Flow) since it's only ever
    // consulted from a periodic background loop, never observed by the UI.
    @Query("SELECT MAX(timestampMillis) FROM history_lines WHERE raceId = :raceId AND mode = :mode")
    suspend fun getLastActivityAtMillis(raceId: Long, mode: HistoryMode): Long?

    // Keyed by raceId + lineNumber, not local id or mode: that's the identity a BLE ack (or this
    // device's own self-push confirmation) carries back for its own-race case (see AckedOrigin's
    // own doc) — raceId is required alongside lineNumber since a device's own lineNumber
    // sequence restarts at 1 for every race it's ever recorded, not just its current one.
    // `internal`, not called directly — see markSynced below, which chunks against
    // SQLITE_MAX_IN_LIST_PARAMS before ever reaching this.
    @Query("UPDATE history_lines SET syncedAtMillis = :syncedAtMillis WHERE raceId = :raceId AND lineNumber IN (:lineNumbers)")
    suspend fun markSyncedChunk(raceId: Long, lineNumbers: List<Long>, syncedAtMillis: Long)

    // See SQLITE_MAX_IN_LIST_PARAMS's own doc — confirmed in the field ("fx_tec" phone, Mule
    // mode): a large batch of newly-confirmed lines (e.g. a mule catching up after being out of
    // range for a while) blew straight through markSyncedChunk's own IN-list as one statement
    // ("too many SQL variables"). @Transaction keeps the whole batch atomic — either every chunk
    // lands or (on a mid-batch failure) none does, so a partially-applied mark never leaves some
    // of this round's lines silently still reading unsynced.
    @Transaction
    suspend fun markSynced(raceId: Long, lineNumbers: List<Long>, syncedAtMillis: Long) {
        for (chunk in lineNumbers.chunked(SQLITE_MAX_IN_LIST_PARAMS)) {
            markSyncedChunk(raceId, chunk, syncedAtMillis)
        }
    }

    // Everything for [raceId] up to and including [sinceLineNumber] this device's own
    // bookkeeping never got an explicit ack for — see PeripheralSyncService.backfillSinkAck's
    // own doc for why a request's own sinceLineNumber is itself proof the requester already has
    // everything up to and including it (the same inclusive line this protocol's own
    // getSinceLineNumber query — "lineNumber > :sinceLineNumber" — already treats as already
    // possessed), even absent an ack (a dropped connection between the puller durably storing
    // the data and it writing the ack back loses the ack, not the data).
    // Whether any row of [raceId] is not yet confirmed on a sink: the cheap "is there anything to push" test (stops at the first
    // hit, reads no rows) that lets MuleRepository.pushToServer leave a fully-confirmed race alone between its slow backstop checks.
    @Query("SELECT EXISTS(SELECT 1 FROM history_lines WHERE raceId = :raceId AND syncedAtMillis IS NULL)")
    suspend fun hasUnsynced(raceId: Long): Boolean

    @Query("SELECT lineNumber FROM history_lines WHERE raceId = :raceId AND lineNumber <= :sinceLineNumber AND syncedAtMillis IS NULL")
    suspend fun getUnsyncedLineNumbersUpTo(raceId: Long, sinceLineNumber: Long): List<Long>
}
