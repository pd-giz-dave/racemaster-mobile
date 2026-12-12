package mobile.racemaster.countmode

import kotlinx.coroutines.flow.map
import mobile.racemaster.closemode.CloseModeRepository
import mobile.racemaster.entrylog.HistoryAction
import mobile.racemaster.entrylog.HistoryLineEntity
import mobile.racemaster.mule.toHistoryAction
import mobile.racemaster.peersync.PeerSeenRecordEntity

// Optional trailing " seen=<n> of=<m>" accepted (and always written — see recordCount) alongside
// the bare "beacon=<n>" this regex has always matched, so a pre-this-change row (bare form) still
// parses. Must NOT also match CloseModeRepository's own "beacon=<n> battery=<pct>" note
// (CountModeRepositoryTest guards this) — the optional group only ever spells out
// " seen=... of=...", nothing else, so a battery note still falls through to no match.
private val BEACON_COUNT_NOTE_REGEX = Regex("""beacon=(\d+)(?: seen=\d+ of=\d+)?""")

private val COUNT_COMPLETE_NOTE_REGEX = Regex("""of=(\d+)""")

private val COUNT_OUTSTANDING_NOTE_REGEX = Regex("""outstanding=(\d+)""")

/** Parses a COUNT_SEEN/COUNT_EJECTED/COUNT_UNEJECTED row's [HistoryLineEntity.note] back into the
 *  beacon number — the one place this format is read back. Null for any row whose note doesn't
 *  match. */
fun parseBeaconCount(note: String?): Int? =
    note?.let { BEACON_COUNT_NOTE_REGEX.matchEntire(it)?.groupValues?.get(1)?.toIntOrNull() }

/** Count Mode's rows from the most recent NEW_RACE onward (the NEW_RACE itself included), or
 *  [raw] unchanged when there is none. NEW_RACE is "discard whatever you already hold for this
 *  race+device identity" (see [HistoryAction.NEW_RACE]'s own doc), so a beacon sighting written
 *  before it must never count as seen again. Without this the segment fold only splits at
 *  LOCATION/RESET, and Count isn't location-aware, so every earlier visit stayed merged into the
 *  current one — a phone kept beacons 2–5 "seen" from a race superseded days earlier while the
 *  web app (which does stop at NEW_RACE) showed none counted. */
fun countRowsSinceLastNewRace(raw: List<HistoryLineEntity>): List<HistoryLineEntity> {
    val boundary = raw.filter { it.action == HistoryAction.NEW_RACE }.maxOfOrNull { it.lineNumber } ?: return raw
    return raw.filter { it.lineNumber >= boundary }
}

/** Wall-clock time of this device's most recent NEW_RACE row, 0 when there is none — the cutoff
 *  [peerRowsSince] applies. Peer rows carry no segment markers of their own (the wire only sends
 *  seen/ejected/un-ejected rows), so wall-clock time is the one boundary a peer's rows and this
 *  device's NEW_RACE share. Deliberately NOT moved by RESET: a RESET closes one visit and an
 *  earlier, unreset visit stays current, so a RESET timestamp would hide peer rows that still
 *  belong to the live segment. */
fun countSegmentStartMillis(raw: List<HistoryLineEntity>): Long =
    raw.filter { it.action == HistoryAction.NEW_RACE }.maxOfOrNull { it.timestampMillis } ?: 0L

/** [rows] stamped at or after [sinceMillis]. Peer rows are kept for the life of the race group
 *  (a new race reusing a label shares its group key), so the ones from before this device's own
 *  last NEW_RACE are stale and must not feed the seen/ejected merge. */
fun peerRowsSince(rows: List<PeerSeenRecordEntity>, sinceMillis: Long): List<PeerSeenRecordEntity> =
    if (sinceMillis <= 0L) rows else rows.filter { it.timestampMillis >= sinceMillis }

/** Parses a COUNT_COMPLETE row's own "of=<m>" expected total. Null for any row whose note
 *  doesn't match. */
fun parseCountCompleteTotal(note: String?): Int? =
    note?.let { COUNT_COMPLETE_NOTE_REGEX.matchEntire(it)?.groupValues?.get(1)?.toIntOrNull() }

/** Parses a COUNT_STOPPED row's own "outstanding=<n>" count. Null for any row whose note doesn't
 *  match. */
fun parseCountOutstanding(note: String?): Int? =
    note?.let { COUNT_OUTSTANDING_NOTE_REGEX.matchEntire(it)?.groupValues?.get(1)?.toIntOrNull() }

/** A beacon's own informational status in the outstanding list, once it's ever been ejected —
 *  TODO.md: an ejected beacon "should appear in the 'to be seen' list with an 'ejected' link"
 *  (tap to un-eject), and once un-ejected "should remain tagged 'was-ejected' until its re-seen".
 *  A beacon with no status (absent from [statusByBeacon]'s own result) has simply never been
 *  ejected — plain outstanding, nothing to show. */
enum class CountBeaconStatus { EJECTED, WAS_EJECTED }

/** Each beacon's own most recent COUNT_EJECTED/COUNT_UNEJECTED row in [rawCurrentSegmentRows], by
 *  [HistoryLineEntity.lineNumber] — a beacon re-ejected after being un-ejected, or un-ejected
 *  twice, is still just "whichever happened last." A COUNT_SEEN row (re-counted since its last
 *  eject) clears a beacon's status entirely, same as if it had never been ejected — there is
 *  nothing left to tag once a fresh count has genuinely superseded it.
 *
 *  Deliberately reads [rawCurrentSegmentRows] straight (NOT [CountModeRepository]'s own
 *  fold-collapsed [CountModeRepository.observeCounts]) — [HistoryAction.COUNT_EJECTED] being an
 *  undo-marker for the live counted-set's own purposes (see that action's own doc) means the
 *  folded view never shows a COUNT_EJECTED/COUNT_UNEJECTED row at all, exactly the way a plain
 *  Undo makes its own target vanish rather than visibly "crossed out" — this status tag is a
 *  separate, purely informational read of the same current-segment window, bypassing that fold
 *  on purpose. See [CountModeRepository.currentSegmentRaw]. */
fun statusByBeacon(rawCurrentSegmentRows: List<HistoryLineEntity>): Map<Int, CountBeaconStatus> =
    latestCountEventRowByBeacon(rawCurrentSegmentRows).mapNotNull { (beaconNumber, row) ->
        when (row.action) {
            HistoryAction.COUNT_EJECTED -> beaconNumber to CountBeaconStatus.EJECTED
            HistoryAction.COUNT_UNEJECTED -> beaconNumber to CountBeaconStatus.WAS_EJECTED
            else -> null
        }
    }.toMap()

/** The shared "latest row per beacon" sweep [statusByBeacon] itself reduces down to just the
 *  EJECTED/WAS_EJECTED enum above — pulled out so [mobile.racemaster.countmode.CountModeViewModel]
 *  can read the full row (TODO.md "the ejected lines should follow the same colouring scheme as
 *  the seen lines" needs each row's own lineNumber/syncedAtMillis to compute a LineSyncState,
 *  not just the status enum [statusByBeacon] throws away). Includes the COUNT_SEEN rows too (not
 *  just EJECTED/UNEJECTED) — a beacon re-counted since its last eject must map to its new
 *  COUNT_SEEN row here, same as [statusByBeacon]'s own fold already drops its status entirely in
 *  that case. */
fun latestCountEventRowByBeacon(rawCurrentSegmentRows: List<HistoryLineEntity>): Map<Int, HistoryLineEntity> {
    val latest = LinkedHashMap<Int, HistoryLineEntity>()
    for (row in rawCurrentSegmentRows.sortedBy { it.lineNumber }) {
        if (row.action != HistoryAction.COUNT_SEEN && row.action != HistoryAction.COUNT_EJECTED && row.action != HistoryAction.COUNT_UNEJECTED) continue
        val beaconNumber = parseBeaconCount(row.note) ?: continue
        latest[beaconNumber] = row
    }
    return latest
}

/** [latestCountEventRowByBeacon]'s own peer-row counterpart — same "latest SEEN/EJECTED/UNEJECTED
 *  row per beacon" sweep, just over a same-group peer's own merged rows (ordered by
 *  [PeerSeenRecordEntity.timestampMillis], the only ordering two different devices' rows share —
 *  same reasoning [mergedStatusByBeacon] itself gives) instead of this device's own
 *  [HistoryLineEntity] rows. Lets [mobile.racemaster.countmode.CountModeViewModel
 *  .recomputeOutstanding] fall back to a peer's own [PeerSeenRecordEntity.syncedAtMillis] for its
 *  LineSyncState when the currently-winning status/seen event turns out to be peer-sourced rather
 *  than local (this device has no row of its own to report a sync state for in that case) — see
 *  that function's own doc for the bug this closes: a peer-sourced row always rendered as if
 *  never synced at all, regardless of whether the origin device had actually confirmed it at the
 *  server. */
fun latestPeerCountEventRowByBeacon(peerRows: List<PeerSeenRecordEntity>): Map<Int, PeerSeenRecordEntity> {
    val latest = LinkedHashMap<Int, PeerSeenRecordEntity>()
    for (row in peerRows.sortedBy { it.timestampMillis }) {
        val action = row.toHistoryAction()
        if (action != HistoryAction.COUNT_SEEN && action != HistoryAction.COUNT_EJECTED && action != HistoryAction.COUNT_UNEJECTED) continue
        val beaconNumber = row.beaconNumber ?: continue
        latest[beaconNumber] = row
    }
    return latest
}

/** Cross-device counterpart of [statusByBeacon] (TODO.md: "if a beacon is ejected it must be
 *  flagged as such on all phones counting beacons ... do this via bluetooth so its instant") —
 *  merges this device's own unfolded current-segment rows ([localRows], see
 *  [CountModeRepository.observeStatusEvents]) with a same-group peer's own already-merged rows
 *  ([peerRows], see [mobile.racemaster.peersync.PeerSyncRepository.observeGroup]), ordered by
 *  wall-clock [HistoryLineEntity.timestampMillis]/[PeerSeenRecordEntity.timestampMillis] rather
 *  than [HistoryLineEntity.lineNumber] the way [statusByBeacon] itself orders — unlike a single
 *  device's own gapless, clock-skew-immune sequence number, lineNumber starts over at 1 on every
 *  device and carries no meaning once rows from more than one device are mixed together;
 *  timestamp is the only ordering they share (same reasoning
 *  [mobile.racemaster.peersync.PeerSyncRepository]'s own `latestOriginByKey` already applies
 *  for "most recent reporting peer"). A beacon eject/uneject race between two phones is resolved
 *  the same "whichever happened last, by clock" way a same-device race already was — there is no
 *  stronger ordering available across independent devices' clocks, same tradeoff this whole
 *  feature already accepts for "most recent reporting peer" elsewhere. */
fun mergedStatusByBeacon(localRows: List<HistoryLineEntity>, peerRows: List<PeerSeenRecordEntity>): Map<Int, CountBeaconStatus> {
    data class Event(val beaconNumber: Int, val action: HistoryAction, val timestampMillis: Long)
    val localEvents = localRows.mapNotNull { row ->
        if (row.action != HistoryAction.COUNT_SEEN && row.action != HistoryAction.COUNT_EJECTED && row.action != HistoryAction.COUNT_UNEJECTED) {
            return@mapNotNull null
        }
        parseBeaconCount(row.note)?.let { Event(it, row.action, row.timestampMillis) }
    }
    val peerEvents = peerRows.mapNotNull { row ->
        // row.action is the wire string (e.g. "CountEjected" — see toServerAction/toHistoryAction's
        // own doc), never the HistoryAction enum's own .name ("COUNT_EJECTED") — HistoryAction.valueOf
        // here silently failed on every single peer row via runCatching{}.getOrNull(), so no peer
        // eject/uneject/seen ever once reached this merge; confirmed live as a same-group eject
        // that synced correctly into peer_seen_records but never once showed as ejected in the UI.
        val action = row.toHistoryAction()
        if (action != HistoryAction.COUNT_SEEN && action != HistoryAction.COUNT_EJECTED && action != HistoryAction.COUNT_UNEJECTED) return@mapNotNull null
        row.beaconNumber?.let { Event(it, action, row.timestampMillis) }
    }
    val latest = LinkedHashMap<Int, Event>()
    for (event in (localEvents + peerEvents).sortedBy { it.timestampMillis }) {
        latest[event.beaconNumber] = event
    }
    return latest.mapNotNull { (beaconNumber, event) ->
        when (event.action) {
            HistoryAction.COUNT_EJECTED -> beaconNumber to CountBeaconStatus.EJECTED
            HistoryAction.COUNT_UNEJECTED -> beaconNumber to CountBeaconStatus.WAS_EJECTED
            else -> null
        }
    }.toMap()
}

/** The "has this beacon converged as seen" set [mobile.racemaster.countmode.CountModeViewModel
 *  .recomputeOutstanding] partitions its Outstanding/Seen lists by — TODO.md: un-ejecting "should
 *  not be re-instated from an earlier seen history line from self or any device ... it must be
 *  re-seen at a later time to be considered as seen." [localSeenBeaconNumbers]/
 *  [peerSeenBeaconNumbers] are both unbounded-in-time "ever seen at all" sets (see that
 *  ViewModel's own seenBeaconNumbers/peerSeenOriginByBeacon docs) — [notYetReseenBeacons] (see its
 *  own doc for why it compares raw eject/seen timestamps rather than reading
 *  [mergedStatusByBeacon]'s tri-state status) is what keeps a stale pre-eject sighting from
 *  resurrecting a beacon that hasn't genuinely been re-seen since its last eject. */
fun unionSeenBeacons(
    localSeenBeaconNumbers: Set<Int>,
    peerSeenBeaconNumbers: Set<Int>,
    notYetReseenBeacons: Set<Int>,
): Set<Int> = (localSeenBeaconNumbers + peerSeenBeaconNumbers) - notYetReseenBeacons

/** Whether a detected beacon should write a fresh local COUNT_SEEN row — [CountModeViewModel]'s
 *  `commitDetection` gate. Two independent reasons to say no: the beacon is [status]-EJECTED (stays
 *  excluded until explicitly let back in), or this device's own ledger already holds a COUNT_SEEN
 *  row for it ([localSeenBeaconNumbers]).
 *
 *  That second reason must not apply to a beacon in [notYetReseenBeacons] (its latest eject, from
 *  ANY device, is newer than its latest sighting). This device's own COUNT_SEEN row can outlive a
 *  real eject: an eject by a peer never folds this device's own row out (an eject only folds the
 *  ejecting device's own targeted row — see [HistoryAction.COUNT_EJECTED]'s own doc), and even a
 *  local eject only folds the one COUNT_SEEN group it points at, so a beacon that was counted twice
 *  keeps the other. [unionSeenBeacons] already corrects for that when deciding what to *display*
 *  (the beacon shows under Not Seen), but this gate used the uncorrected local set — so after an
 *  un-eject the beacon sat under Not Seen, physically in range, and was never counted again.
 *  Confirmed live on the two Count phones with bib 801 / beacon 1: mighty-bunting's own stale
 *  COUNT_SEEN (line 1718) predated humble-ibis's eject, and humble-ibis held two COUNT_SEEN rows for
 *  it with its eject pointing at only one. Once the fresh row is written it is newer than the
 *  eject, the beacon leaves [notYetReseenBeacons], and this returns false again — no repeats. */
fun shouldRecordDetection(
    beaconNumber: Int,
    localSeenBeaconNumbers: Set<Int>,
    notYetReseenBeacons: Set<Int>,
    status: CountBeaconStatus?,
): Boolean {
    if (status == CountBeaconStatus.EJECTED) return false
    return beaconNumber !in localSeenBeaconNumbers || beaconNumber in notYetReseenBeacons
}

/** Beacons whose most recent COUNT_EJECTED (local or peer) is newer than their most recent
 *  COUNT_SEEN (local or peer) — the question [unionSeenBeacons] actually needs answered, and
 *  deliberately NOT the same question [mergedStatusByBeacon]'s tri-state EJECTED/WAS_EJECTED/null
 *  answers. [mergedStatusByBeacon] picks whichever single eject/uneject/seen event is latest by
 *  clock across every device — exactly right for "is this currently ejected" (commitDetection/
 *  ejectBeacon/unejectBeacon's own gates, which this function doesn't replace), but wrong for "has
 *  this been re-seen": a later, logically redundant COUNT_UNEJECTED (one that doesn't target a
 *  still-live eject — e.g. an operator repeatedly tapping "un-eject" on a beacon that's already
 *  un-ejected, out of frustration at seeing it still excluded) still counts as the single latest
 *  action by clock, flipping [mergedStatusByBeacon]'s result to WAS_EJECTED even though nothing
 *  was actually re-ejected since a perfectly good, later-than-the-real-eject COUNT_SEEN already
 *  happened. Confirmed live as the root cause behind beacons staying stuck under "Not Seen" despite
 *  being freshly, repeatedly detected: each had a genuine fresh COUNT_SEEN after its last real
 *  eject, but a later redundant COUNT_UNEJECTED from a different phone (re-targeting the same,
 *  already-cleared eject) kept outranking it under the old status-based exclusion. Comparing the
 *  two timestamps directly sidesteps that: an uneject with no newer eject behind it can never push
 *  a beacon back out of "seen" once it's genuinely been re-seen. Same local/peer row shapes and
 *  wire-action parsing as [mergedStatusByBeacon] — see that function's own doc. */
fun notYetReseenBeacons(localRows: List<HistoryLineEntity>, peerRows: List<PeerSeenRecordEntity>): Set<Int> {
    val latestEjectAt = HashMap<Int, Long>()
    val latestSeenAt = HashMap<Int, Long>()
    fun record(beaconNumber: Int, action: HistoryAction, timestampMillis: Long) {
        when (action) {
            HistoryAction.COUNT_EJECTED -> latestEjectAt.merge(beaconNumber, timestampMillis, ::maxOf)
            HistoryAction.COUNT_SEEN -> latestSeenAt.merge(beaconNumber, timestampMillis, ::maxOf)
            else -> {}
        }
    }
    for (row in localRows) {
        if (row.action != HistoryAction.COUNT_SEEN && row.action != HistoryAction.COUNT_EJECTED) continue
        val beaconNumber = parseBeaconCount(row.note) ?: continue
        record(beaconNumber, row.action, row.timestampMillis)
    }
    for (row in peerRows) {
        val action = row.toHistoryAction()
        if (action != HistoryAction.COUNT_SEEN && action != HistoryAction.COUNT_EJECTED) continue
        val beaconNumber = row.beaconNumber ?: continue
        record(beaconNumber, action, row.timestampMillis)
    }
    return latestEjectAt.filterKeys { beaconNumber ->
        val seenAt = latestSeenAt[beaconNumber]
        seenAt == null || latestEjectAt.getValue(beaconNumber) > seenAt
    }.keys
}

/** The "m" in the `seen=m of=n` note of the COUNT_SEEN row about to be written for [beaconNumber]:
 *  how many *distinct* beacons are counted once that row exists. Computed from
 *  [rawCurrentSegmentRows] (the UNFOLDED current segment — see [CountModeRepository.currentSegmentRaw])
 *  rather than from a count of COUNT_SEEN rows, which is what overshot [n]:
 *  - the same beacon can legitimately have several COUNT_SEEN rows (a re-sighting after an
 *    un-eject, or two detections committed close together), and each was counted again;
 *  - an eject only folds out the one row it targets, and an eject by a *peer* folds out none of this
 *    device's rows, so a beacon that is currently ejected still contributed its stale row(s).
 *  A beacon whose latest eject (this device's own rows, or [notYetReseenElsewhere] — the caller's
 *  peer-aware set, see [notYetReseenBeacons]) is newer than its latest sighting is not counted,
 *  exactly the rule [unionSeenBeacons] uses for what the screen shows; [beaconNumber] itself always
 *  is. Seen by peers only does not count here: this is this device's own tally, as it always was. */
fun countedBeaconTally(
    rawCurrentSegmentRows: List<HistoryLineEntity>,
    beaconNumber: Int,
    notYetReseenElsewhere: Set<Int> = emptySet(),
): Int = (countedBeacons(rawCurrentSegmentRows, notYetReseenElsewhere) + beaconNumber).size

/** The distinct beacons this device's own rows currently count as seen — see [countedBeaconTally]
 *  for the rule. Also [CountModeRepository.recordCount]'s own authoritative "already counted?"
 *  check, made inside its transaction against the database itself: the view model's gate reads a
 *  copy that trails the database by a flow emission, and a beacon advertises many times a second,
 *  so a second detection routinely slipped through right after the first row was written and
 *  recorded the same beacon again (confirmed live: bib 801 re-counted twice in one minute, notes
 *  `seen=6 of=5` then `seen=7 of=5`; the earlier `seen=5`/`seen=8` pair was the same race). */
fun countedBeacons(rawCurrentSegmentRows: List<HistoryLineEntity>, notYetReseenElsewhere: Set<Int> = emptySet()): Set<Int> {
    val notYetReseen = notYetReseenBeacons(rawCurrentSegmentRows, emptyList()) + notYetReseenElsewhere
    return rawCurrentSegmentRows
        .filter { it.action == HistoryAction.COUNT_SEEN }
        .mapNotNull { parseBeaconCount(it.note) }
        .toSet() - notYetReseen
}

/** Count Mode peer-sync's own filtered view of [rawCurrentSegmentRows] — just the COUNT_SEEN/
 *  COUNT_EJECTED/COUNT_UNEJECTED rows a peer's "seen" union (see
 *  [mobile.racemaster.peersync.PeerSyncRepository.extractBeaconNumber]/
 *  observeSeenBeaconNumbers, which only ever look at these three actions) actually needs — never
 *  the Ping/Location/Mode-start/etc. noise the race's *full* history otherwise carries (confirmed
 *  live: a Count Mode peer-sync pull reusing the general relay-sync computeRecordsPayload path
 *  was transferring routine Ping keepalive rows alongside the real seen/ejected events, wasting
 *  BLE chunk budget on data no Count Mode reader ever consults). A pure top-level function (like
 *  [statusByBeacon] above), not an instance method, so it's directly unit-testable against a
 *  plain row list without a fake DAO — [CountModeRepository.countStatusEventsSince] is a thin
 *  wrapper supplying [rawCurrentSegmentRows] from [CountModeRepository.currentSegmentRaw].
 *  [sinceLineNumber]/[maxRecords] page the same way computeRecordsPayload's general path does —
 *  see PullRequest.maxRecords's own doc. */
fun countStatusEventsFrom(
    rawCurrentSegmentRows: List<HistoryLineEntity>,
    sinceLineNumber: Long,
    maxRecords: Int?,
    // Peer-sync only (see PeerHello.syncedSinceMillis): also include rows at or below
    // [sinceLineNumber] that were confirmed synced after this time, so the peer can bring its own
    // copy's sync state up to date. Null (every other caller) leaves the query exactly as it was.
    syncedSinceMillis: Long? = null,
): List<HistoryLineEntity> {
    val relevant = rawCurrentSegmentRows.filter {
        (it.action == HistoryAction.COUNT_SEEN || it.action == HistoryAction.COUNT_EJECTED || it.action == HistoryAction.COUNT_UNEJECTED) &&
            (it.lineNumber > sinceLineNumber ||
                (syncedSinceMillis != null && it.syncedAtMillis != null && it.syncedAtMillis > syncedSinceMillis))
    }.sortedBy { it.lineNumber }
    return if (maxRecords != null) relevant.take(maxRecords) else relevant
}

/** The highest lineNumber among [countStatusEventsFrom]'s own filtered rows (0 if none) — what a
 *  Count Mode peer-sync pull compares its own cursor against instead of the race's raw
 *  DeviceInfo.lastLineNumber, which also counts every Ping/Location/etc. line this feature has no
 *  use for and would otherwise never stop reporting as "something new to pull". */
fun lastCountStatusLineNumberFrom(rawCurrentSegmentRows: List<HistoryLineEntity>): Long =
    rawCurrentSegmentRows
        .filter { it.action == HistoryAction.COUNT_SEEN || it.action == HistoryAction.COUNT_EJECTED || it.action == HistoryAction.COUNT_UNEJECTED }
        .maxOfOrNull { it.lineNumber } ?: 0L
