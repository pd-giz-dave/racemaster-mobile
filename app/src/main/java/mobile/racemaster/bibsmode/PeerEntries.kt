package mobile.racemaster.bibsmode

import mobile.racemaster.entrylog.EntryLogUi
import mobile.racemaster.entrylog.GO_TARGET_ACTIONS
import mobile.racemaster.entrylog.GoState
import mobile.racemaster.entrylog.GoTarget
import mobile.racemaster.entrylog.HistoryAction
import mobile.racemaster.entrylog.LineSyncState
import mobile.racemaster.mule.toHistoryAction
import mobile.racemaster.peersync.PeerSeenRecordEntity

// Rows that shape a segment or keep a phone alive rather than record something that happened. The peer fold already drops most of
// them; Clock (a phone's own start marker) and Location are left in its output, and listing a second phone's Clock would only mislead.
private val PEER_HIDDEN_ACTIONS = setOf(
    HistoryAction.CLOCK, HistoryAction.LOCATION, HistoryAction.MODE_START, HistoryAction.NEW_RACE,
    HistoryAction.PING, HistoryAction.RESET, HistoryAction.UNDO, HistoryAction.GO,
)

/** One of the paired phone's entries, ready to list beside this phone's own. [uiRow] is read-only (negative id, [EntryLogUi.origin]
 *  set); [timestampMillis] is only for ordering it among this phone's entries. */
internal data class PeerEntry(val uiRow: EntryLogUi, val timestampMillis: Long)

/** The entries of [foldedPeerRows] (already folded by [mobile.racemaster.peersync.foldPeerRows], so an edited or undone entry is
 *  one row, or none) that are worth showing: what the other phone recorded, tagged with its name. */
internal fun peerEntries(foldedPeerRows: List<PeerSeenRecordEntity>, goTargets: Set<GoTarget> = emptySet(), showGo: Boolean = false): List<PeerEntry> =
    foldedPeerRows.mapNotNull { row ->
        val action = row.toHistoryAction()
        if (action in PEER_HIDDEN_ACTIONS) return@mapNotNull null
        val target = GoTarget(row.originDeviceId, row.refLineNumber ?: row.lineNumber)
        PeerEntry(
            uiRow = EntryLogUi(
                // Negative so it can never collide with (or be mistaken for) one of this phone's own row ids.
                id = -row.id,
                bibNumber = row.bibNumber,
                splitNumber = null,
                type = action,
                note = null,
                dupSplitRefs = emptyList(),
                // The author's own sync state, reflected to this phone with the row (see PeerRecordExchange.outbound): red until a sink
                // has the author's row, then green. This phone does not pass the row upstream itself.
                syncState = if (row.syncedAtMillis != null) LineSyncState.SYNCED else LineSyncState.NOT_SYNCED,
                origin = row.originDeviceName,
                go = goStateOf(action, target, goTargets, showGo),
            ),
            timestampMillis = row.timestampMillis,
        )
    }

/** This phone's [local] entries and the paired phone's [peer] ones as one newest-first list. Each input keeps its own order (the
 *  local list is in line-number order, which a re-stamped start already makes differ from time order), and the two are interleaved
 *  by time, so a peer entry never reorders this phone's own. [local] pairs each row with its time. Ties go to this phone's row. */
internal fun mergeNewestFirst(local: List<Pair<EntryLogUi, Long>>, peer: List<PeerEntry>): List<EntryLogUi> {
    val sortedPeer = peer.sortedByDescending { it.timestampMillis }
    val merged = ArrayList<EntryLogUi>(local.size + sortedPeer.size)
    var l = 0
    var p = 0
    while (l < local.size || p < sortedPeer.size) {
        val takeLocal = p >= sortedPeer.size || (l < local.size && local[l].second >= sortedPeer[p].timestampMillis)
        if (takeLocal) merged += local[l++].first else merged += sortedPeer[p++].uiRow
    }
    return merged
}

/** How many entries the "N bibs so far" line counts: this phone's own plus the paired phone's, except a peer entry that records
 *  the same thing (same bib, same action) as one of this phone's — both phones logging the one runner is one bib, not two. */
internal fun combinedEntryCount(local: List<EntryLogUi>, peer: List<PeerEntry>, isEntry: (HistoryAction) -> Boolean): Int {
    val ownBibActions = local.filter { it.bibNumber != null }.map { it.bibNumber to it.type }.toSet()
    val own = local.count { isEntry(it.type) }
    val others = peer.count { entry ->
        val row = entry.uiRow
        isEntry(row.type) && (row.bibNumber == null || (row.bibNumber to row.type) !in ownBibActions)
    }
    return own + others
}

/** Where the start [target] stands for the row listing it: only a start (or mass-start marker), and only where GO applies
 *  ([showGo], the Start location), has a state; it is [GoState.GOED] once a GO row names it, from whichever phone pressed it. */
internal fun goStateOf(action: HistoryAction, target: GoTarget, goTargets: Set<GoTarget>, showGo: Boolean): GoState? =
    if (showGo && action in GO_TARGET_ACTIONS) (if (target in goTargets) GoState.GOED else GoState.STAGED) else null
