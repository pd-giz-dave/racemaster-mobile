package mobile.racemaster.peersync

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import mobile.racemaster.entrylog.HistoryMode
import mobile.racemaster.mule.PeerHello
import mobile.racemaster.mule.PeerSince
import mobile.racemaster.mule.SyncRecord

/**
 * Same-mode peer-sync feature — merges a same-group peer's own [SyncRecord]s (pulled directly from
 * it, exactly the way an ordinary relay pull already works, just over its own accelerated
 * connection — see [PeerSyncEngine]) into [PeerSeenRecordEntity], and serves the union queries
 * each mode's own ViewModel reads alongside its local rows. [mergeRecords] is called from
 * [PeerSyncEngine] — never [mobile.racemaster.mule.MuleSyncEngine], which has no knowledge of
 * this feature at all (see [PeerSyncEngine]'s own doc for why that independence matters).
 *
 * Deliberately a separate class from [mobile.racemaster.mule.MuleRepository], the same way
 * [mobile.racemaster.progress.ProgressRepository] is: this is a wholly different concern
 * (same-mode peer convergence) from Mule's own pull-and-relay-to-server machinery, even though
 * both ultimately ride the same GATT connection primitives.
 */
class PeerSyncRepository(
    private val peerSeenRecordDao: PeerSeenRecordDao,
) {
    /** Collapses a convergence group's three parts — [groupRaceId]/[mode]/[locationCode] (see
     *  [mobile.racemaster.mule.MuleGattProfile.AdvertisedIdentity]'s own doc for what each
     *  means and why Bibs alone needs the location half) — into the one opaque string
     *  [PeerSeenRecordEntity.raceGroupId] stores and every query below is scoped by. [locationCode]
     *  is only ever meaningful for [HistoryMode.BIBS] (Count/Close each already imply a fixed
     *  station via mode alone); always pass 0 for any other mode so two Count phones on the same
     *  race still land in the same group regardless of whatever locationCode either happened to
     *  last advertise. */
    fun groupKey(groupRaceId: Int, mode: HistoryMode, locationCode: Byte): String {
        val effectiveLocationCode = if (mode == HistoryMode.BIBS) locationCode else 0
        return "$groupRaceId:${mode.name}:$effectiveLocationCode"
    }

    /** The resume cursor for the next accelerated pull from [originDeviceId] — the same
     *  delta-sync shape [mobile.racemaster.mule.MuleRepository.lastPulledLineNumber] already
     *  uses for the ordinary relay-inbox path, just scoped to this merge table instead. 0 (treated
     *  as "nothing merged yet, request everything") the first time. */
    suspend fun lastMergedLineNumber(originDeviceId: String): Long =
        peerSeenRecordDao.getLastMergedLineNumber(originDeviceId) ?: 0L

    /** Count Mode's own cursor — see [PeerSeenRecordDao.getLastMergedCountStatusLineNumber]'s own
     *  doc for why this must be a separate query from [lastMergedLineNumber] rather than reusing
     *  it. Compared against [mobile.racemaster.mule.DeviceInfo.lastCountStatusLineNumber],
     *  never [mobile.racemaster.mule.DeviceInfo.lastLineNumber]. */
    suspend fun lastMergedCountStatusLineNumber(originDeviceId: String): Long =
        peerSeenRecordDao.getLastMergedCountStatusLineNumber(originDeviceId) ?: 0L

    /** Merges a batch of [SyncRecord]s received from [senderDeviceId]/[senderDeviceName] over one
     *  connection, already known (by [PeerSyncEngine], via [PeerGroupDetector.groupKeyOf]) to
     *  belong to [raceGroupId] — see [groupKey]. Each record's own real author is
     *  [SyncRecord.originDeviceId]/[originDeviceName] when present (a relayed record — see that
     *  field's own doc for the mesh gap this exists to close: a phone used to only ever forward
     *  its own directly-authored actions to a new partner, never what it had separately learned
     *  from a previous one), falling back to the sender itself when absent (an ordinary,
     *  directly-authored record — every record, before these fields existed). A record whose real
     *  origin turns out to be [ownDeviceId] itself (this device's own data, relayed back to it by
     *  some other path) is dropped rather than merged — it's already in this device's own local
     *  history, and merging it here would just fabricate a self-referencing "peer".
     *  [SyncRecord.bibNumber] already carries the Bibs/Finish dedup key as a real field;
     *  [extractBeaconNumber] below additionally parses Count Mode's own "beacon=N ..." convention
     *  out of `note` (see [mobile.racemaster.countmode.CountModeRepository.parseBeaconCount],
     *  which does the same for purely local rows — SyncRecord has no dedicated beaconNumber field
     *  of its own) once here, at merge time, rather than leaving every later query to re-parse it.
     *  A line this device already holds (same group/mode/origin/lineNumber) is not inserted again:
     *  if the re-reported copy carries a later [SyncRecord.syncedAtMillis] the existing row's own
     *  is raised to it instead. That's how a row merged while still unsynced later turns green here
     *  — see [PeerHello.syncedSinceMillis] for what makes the sender re-report it. (Re-reports used
     *  to be inserted as harmless duplicates; the union views still collapse by real-world key, so
     *  rows written before this change are unaffected.) */
    suspend fun mergeRecords(
        raceGroupId: String,
        mode: HistoryMode,
        senderDeviceId: String,
        senderDeviceName: String,
        ownDeviceId: String,
        records: List<SyncRecord>,
    ) {
        if (records.isEmpty()) return
        val rows = records.mapNotNull { record ->
            val originDeviceId = record.originDeviceId ?: senderDeviceId
            if (originDeviceId == ownDeviceId) return@mapNotNull null
            val originDeviceName = record.originDeviceName?.takeIf { it.isNotBlank() } ?: senderDeviceName
            PeerSeenRecordEntity(
                raceGroupId = raceGroupId,
                mode = mode,
                originDeviceId = originDeviceId,
                originDeviceName = originDeviceName,
                lineNumber = record.lineNumber,
                action = record.action,
                bibNumber = record.bibNumber,
                beaconNumber = extractBeaconNumber(record.note),
                splitNumber = record.splitNumber,
                note = record.note,
                timestampMillis = record.timestampMillis,
                syncedAtMillis = record.syncedAtMillis,
                refLineNumber = record.refLineNumber,
            )
        }
        if (rows.isEmpty()) return
        // One copy per line within the batch itself, keeping whichever carries the latest sync time
        // (the same line can arrive both as a "new" record and as a sync refresh, or via relay too).
        val perLine = rows.groupBy { Triple(it.originDeviceId, it.lineNumber, it.mode) }
            .map { (_, copies) -> copies.maxByOrNull { it.syncedAtMillis ?: Long.MIN_VALUE }!! }
        val toInsert = mutableListOf<PeerSeenRecordEntity>()
        for (row in perLine) {
            val existingId = peerSeenRecordDao.findId(row.raceGroupId, row.mode, row.originDeviceId, row.lineNumber)
            if (existingId == null) {
                toInsert += row
            } else if (row.syncedAtMillis != null) {
                peerSeenRecordDao.raiseSyncedAt(existingId, row.syncedAtMillis)
            }
        }
        if (toInsert.isNotEmpty()) peerSeenRecordDao.insertAll(toInsert)
    }

    /** The latest sync time this device holds for [originDeviceId]'s rows in [raceGroupId]/[mode]
     *  (0 if none) — what goes out as [PeerHello.syncedSinceMillis]/[PeerSince.syncedSinceMillis]. */
    suspend fun maxSyncedAtMillis(raceGroupId: String, mode: HistoryMode, originDeviceId: String): Long =
        peerSeenRecordDao.getMaxSyncedAtMillisInGroup(raceGroupId, mode, originDeviceId) ?: 0L

    /** Every origin this device could relay to [excludeOriginDeviceId] (always the device on the
     *  other end of whichever connection this is being computed for) within [raceGroupId]/[mode]
     *  — see [PeerSeenRecordDao.getRelayableOrigins]'s own doc. */
    suspend fun relayableOrigins(raceGroupId: String, mode: HistoryMode, excludeOriginDeviceId: String): List<String> =
        peerSeenRecordDao.getRelayableOrigins(raceGroupId, mode, excludeOriginDeviceId)

    /** This device's own per-origin cursors to report to a connection partner (as
     *  [mobile.racemaster.mule.PeerHello.sinceByOrigin]/
     *  [mobile.racemaster.mule.PeerSince.sinceByOrigin]) — one entry per [relayableOrigins]
     *  result, each the highest lineNumber already merged from that origin within this
     *  group/mode. Lets the partner's own relay of any of these origins send only what's
     *  genuinely new. */
    suspend fun knownOriginCursors(
        raceGroupId: String,
        mode: HistoryMode,
        excludeOriginDeviceId: String,
        countStatusOnly: Boolean,
    ): Map<String, Long> =
        relayableOrigins(raceGroupId, mode, excludeOriginDeviceId).associateWith { originId ->
            if (countStatusOnly) {
                peerSeenRecordDao.getLastMergedCountStatusLineNumberInGroup(raceGroupId, mode, originId) ?: 0L
            } else {
                peerSeenRecordDao.getLastMergedLineNumberInGroup(raceGroupId, mode, originId) ?: 0L
            }
        }

    /** Everything this device has already merged (peer-sync only, never this device's own local
     *  history — see [PeerSyncEngine.pullFromPeerIfNeeded]'s own `myRecordsSince` for that half)
     *  from a THIRD origin — never [excludeOriginDeviceId] itself — newer than each such origin's
     *  own cursor in [sinceByOrigin] (0 if absent, meaning "relay everything this device
     *  holds"). This is what lets knowledge propagate transitively through the mesh as pairs
     *  rotate — confirmed live as a real gap: two phones' own Count Mode "seen/ejected" lists
     *  staying out of sync after a three-way pairing handoff, because neither side ever relayed
     *  what it had learned from the phone that was no longer in range. [excludeOriginDeviceId] is
     *  always the device on the other end of this specific connection: relaying its own data
     *  straight back to it is a harmless but wasteful echo, skipped here rather than merely
     *  relying on its own cursor to suppress it. */
    suspend fun relayedRecordsSince(
        raceGroupId: String,
        mode: HistoryMode,
        excludeOriginDeviceId: String,
        countStatusOnly: Boolean,
        sinceByOrigin: Map<String, Long>,
    ): List<SyncRecord> =
        relayableOrigins(raceGroupId, mode, excludeOriginDeviceId).flatMap { originId ->
            val rows = peerSeenRecordDao.getForOriginSince(raceGroupId, mode, originId, sinceByOrigin[originId] ?: 0L)
            val filtered = if (countStatusOnly) rows.filter { it.action in COUNT_STATUS_ACTIONS } else rows
            filtered.map { row ->
                SyncRecord(
                    action = row.action,
                    bibNumber = row.bibNumber,
                    splitTime = null,
                    splitNumber = row.splitNumber,
                    lineNumber = row.lineNumber,
                    note = row.note,
                    timestampMillis = row.timestampMillis,
                    originDeviceId = row.originDeviceId,
                    originDeviceName = row.originDeviceName,
                    syncedAtMillis = row.syncedAtMillis,
                    refLineNumber = row.refLineNumber,
                )
            }
        }

    /** Every beacon any peer in [raceGroupId]/[mode] has reported seen — the peer half of Count
     *  Mode's union view (see [mobile.racemaster.countmode.CountModeRepository]'s own
     *  local-only equivalent for the half this joins with). */
    fun observeSeenBeaconNumbers(raceGroupId: String, mode: HistoryMode): Flow<Set<Int>> =
        peerSeenRecordDao.observeSeenBeaconNumbers(raceGroupId, mode).map { it.toSet() }

    /** Every bib any peer in [raceGroupId]/[mode] has reported — the peer half of the Bibs/Finish
     *  union view. */
    fun observeSeenBibNumbers(raceGroupId: String, mode: HistoryMode): Flow<Set<Int>> =
        peerSeenRecordDao.observeSeenBibNumbers(raceGroupId, mode).map { it.toSet() }

    /** Every row currently merged for [raceGroupId]/[mode], in real chronological order — what a
     *  cross-device duplicate check (extending
     *  [mobile.racemaster.data.repository.BibValidation]'s generic core) walks alongside the local
     *  rows it already covers. */
    fun observeGroup(raceGroupId: String, mode: HistoryMode): Flow<List<PeerSeenRecordEntity>> =
        peerSeenRecordDao.observeGroup(raceGroupId, mode)

    /** One specific device's own raw rows within [raceGroupId]/[mode] — what a "Peers" list
     *  item's own detail screen shows (PeerActivityDetailScreen). */
    fun observeOrigin(raceGroupId: String, mode: HistoryMode, originDeviceId: String): Flow<List<PeerSeenRecordEntity>> =
        peerSeenRecordDao.observeForOrigin(raceGroupId, mode, originDeviceId)

    /** Race History's own "Peers" list items — see [PeerOriginSummary]'s own doc. */
    fun observeOriginSummaries(): Flow<List<PeerOriginSummary>> = peerSeenRecordDao.observeOriginSummaries()

    /** TODO.md's own "the activity history should be ... with the same dustbin for delete" —
     *  see [PeerSeenRecordDao.deleteGroupOrigin]'s own doc for why clearing just this one
     *  origin's rows is enough to make the next pull from it start fresh. */
    suspend fun deleteGroupOrigin(raceGroupId: String, mode: HistoryMode, originDeviceId: String) =
        peerSeenRecordDao.deleteGroupOrigin(raceGroupId, mode, originDeviceId)

    /** Every beacon any peer in [raceGroupId]/[mode] has reported, mapped to whichever peer
     *  reported it *most recently* — what
     *  [mobile.racemaster.countmode.CountModeViewModel] tags a peer-sourced "seen" entry with
     *  in the UI. Collapses to one origin per beacon even if several different peers have reported
     *  the same one; see [observeForBeacon] for the full, un-collapsed history if that's ever
     *  needed instead. */
    fun observeLatestOriginByBeacon(raceGroupId: String, mode: HistoryMode): Flow<Map<Int, String>> =
        observeGroup(raceGroupId, mode).map { rows -> latestOriginByBeacon(rows) }

    /** The Bibs/Finish counterpart of [observeLatestOriginByBeacon] — every bib any peer in
     *  [raceGroupId]/[mode] has reported, mapped to its most recent reporting peer. Feeds
     *  [mobile.racemaster.bibsmode.BibsModeViewModel]'s "already recorded by a peer" warning
     *  (the existing [mobile.racemaster.bibsmode.unexpectedBibWarning] warn-don't-block
     *  convention, reused rather than a second UI mechanism). */
    fun observeLatestOriginByBib(raceGroupId: String, mode: HistoryMode): Flow<Map<Int, String>> =
        observeGroup(raceGroupId, mode).map { rows -> latestOriginByBib(rows) }

    companion object {
        /** [observeLatestOriginByBib]'s own collapse, on rows the caller has already scoped. Folds the rows first
         *  ([foldPeerRows]) so a retagged or undone entry no longer counts as its old bib. */
        fun latestOriginByBib(rows: List<PeerSeenRecordEntity>): Map<Int, String> =
            latestOriginByKey(foldPeerRows(rows)) { it.bibNumber }

        /** [observeLatestOriginByBeacon]'s own collapse, on rows the caller has already scoped (e.g.
         *  to the current segment — see mobile.racemaster.countmode.peerRowsSince). */
        fun latestOriginByBeacon(rows: List<PeerSeenRecordEntity>): Map<Int, String> =
            latestOriginByKey(rows) { it.beaconNumber }

        private fun <K> latestOriginByKey(rows: List<PeerSeenRecordEntity>, keyOf: (PeerSeenRecordEntity) -> K?): Map<K, String> =
            rows.mapNotNull { row -> keyOf(row)?.let { it to row } }
                .groupBy({ (key, _) -> key }, { (_, row) -> row })
                .mapValues { (_, group) -> group.maxBy { it.timestampMillis }.originDeviceName }

        // Mirrors CountModeRepository.parseBeaconCount's own "beacon=N ..." note convention for
        // COUNT_SEEN/COUNT_EJECTED/COUNT_UNEJECTED rows — see that function's own doc. Duplicated
        // here (rather than shared) because that function is private to CountModeRepository and
        // scoped to its own HistoryLineEntity rows, not this table's SyncRecord-shaped input.
        private val BEACON_NOTE_PATTERN = Regex("""beacon[:=](\d+)""")

        private fun extractBeaconNumber(note: String?): Int? =
            note?.let { BEACON_NOTE_PATTERN.find(it)?.groupValues?.get(1)?.toIntOrNull() }

        // Mirrors PeerSeenRecordDao.getLastMergedCountStatusLineNumber's own action-string set —
        // see that query's own doc for why these must be these exact wire strings, not
        // HistoryAction's own .name spelling.
        private val COUNT_STATUS_ACTIONS = setOf("CountSeen", "CountEjected", "CountUnejected")
    }
}
