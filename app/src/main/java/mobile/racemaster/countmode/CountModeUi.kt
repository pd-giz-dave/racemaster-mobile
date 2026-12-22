package mobile.racemaster.countmode

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import mobile.racemaster.entrylog.HistoryAction
import mobile.racemaster.entrylog.LineSyncState
import mobile.racemaster.entrylog.displayName
import mobile.racemaster.mule.toHistoryAction
import mobile.racemaster.peersync.PeerSeenRecordEntity
import mobile.racemaster.race.RaceRepository
import mobile.racemaster.serverstatus.ServerStatus
import mobile.racemaster.serverstatus.ServerStatusState
import mobile.racemaster.settings.AppMode

// TODO.md "the ejected lines should follow the same colouring scheme as the seen lines and not
// just be red" — syncState mirrors SeenBeaconUi's own: this device's own local row's sync status
// when its latest local COUNT_EJECTED/COUNT_UNEJECTED row is actually what the currently-shown
// (possibly peer-merged) [status] reflects, null otherwise — see recomputeOutstanding's own doc
// for exactly when that is (a peer's own later eject/uneject leaves this device with no local row
// matching the merged status, same "local is the source" gate SeenBeaconUi.syncState follows).
data class OutstandingBeaconUi(
    val bibNumber: Int,
    val beaconNumber: Int,
    val status: CountBeaconStatus? = null,
    val currentlyVisible: Boolean = false,
    val syncState: LineSyncState? = null,
    // True when the shown [status] comes from this phone's own eject/un-eject row. A status a paired phone set is only reflected
    // here: the operator asks that phone's author to change it (peer sync is feedback only), so no un-eject / re-eject link is offered.
    val ownStatus: Boolean = true,
)

// originDeviceName is non-null exactly for a same-group peer's own report of this beacon that
// THIS device has never itself recorded (see recomputeOutstanding) — same-mode peer-sync
// feature, Phase 4. Null means an ordinary local COUNT_SEEN row, same as before this field
// existed. A peer-only entry is only reflected: CountModeScreen offers no "Eject" link for it (peer sync is
// feedback only — the operator asks that phone's author to eject it, and the eject reflects back).
//
// TODO.md "count mode lines need to follow the red->orange->green colour scheme" — syncState is
// this device's own local row's sync status (see recomputeOutstanding), null for a peer-sourced
// entry (originDeviceName != null): a peer's own report has no local sync lifecycle of this
// device's own to show, same reasoning withholding the Eject link above already follows.
data class SeenBeaconUi(val bibNumber: Int?, val beaconNumber: Int, val originDeviceName: String? = null, val syncState: LineSyncState? = null)

// TODO.md "need to be able to see the peer lines pulled from nearby devices in the history (as a
// diagnostic aid)" — the raw feed [peerStatusRowsFlow] already pulls for mergedStatusByBeacon's
// own merge, also surfaced here for display. Defined in this package (not racehistory) simply
// because this was its first use; RaceHistoryDetailViewModel imports both this and
// [peerActivityFrom] directly rather than duplicating them — see TODO.md's own "move the peer
// activity view from the count mode screen to the history screen" entry for why that screen, not
// this one, is its real display home now (CountModeScreen keeps only a one-line count — see
// CountModeUiState.peerActivityCount). [actionLabel] reuses HistoryAction.displayName() via
// row.toHistoryAction() (the row's own action string is the wire format, e.g. "CountEjected" —
// see SyncRecordMapping's own doc, not the enum's .name — HistoryAction.valueOf against it
// always failed silently here, same bug mergedStatusByBeacon's own doc describes).
data class PeerActivityLineUi(
    val originDeviceName: String,
    val actionLabel: String,
    val beaconNumber: Int?,
    val bibNumber: Int?,
    val timestampMillis: Long,
)

// Pure, directly testable (like isSkippedAsStale/staleDeletionSummary in RaceHistoryViewModel) —
// newest first, since this is a diagnostic log an operator scans top-down for "what just arrived."
internal fun peerActivityFrom(rows: List<PeerSeenRecordEntity>): List<PeerActivityLineUi> =
    rows.sortedByDescending { it.timestampMillis }.map { row ->
        PeerActivityLineUi(
            originDeviceName = row.originDeviceName,
            actionLabel = row.toHistoryAction().displayName(),
            beaconNumber = row.beaconNumber,
            bibNumber = row.bibNumber,
            timestampMillis = row.timestampMillis,
        )
    }

data class CountModeUiState(
    val uniqueBeaconsSeen: Int = 0,
    val outstanding: List<OutstandingBeaconUi> = emptyList(),
    val seen: List<SeenBeaconUi> = emptyList(),
    val totalIssued: Int = 0,
    // Gates both the top bar's "Stop" button and the body's "Reset" button (see
    // CountModeViewModel.resetCountMode's own doc) — same reasoning as
    // CloseModeUiState.raceId/canStopCloseMode: Stop (clearing the race's mode back to null —
    // see RaceRepository.stopMode) is the only way to move this race out of Count mode once it's
    // set up, and Reset does that same thing before additionally resetting the tally.
    // canStopCountMode additionally requires the race's own CURRENT mode/location to actually be
    // Bibs-at-Pen (Count no longer has its own AppMode value — see AppMode's own doc on the
    // Count/Close amalgamation) — this screen is only reached via Routes.BIBS_MODE's own
    // location dispatch now (Setup Race), which is itself only reached once the race's mode is
    // Bibs and its location is Pen, so this is effectively always true in practice — kept as a
    // defensive guard (same reasoning CloseModeUiState.canStopCloseMode documents) rather than
    // removed outright.
    val raceId: Long? = null,
    val canStopCountMode: Boolean = false,
    // Same feedback RaceProgressSummary already shows for Bibs/Time Mode (and now Close Mode) —
    // Count had none of its own before; see CountModeScreen's own RaceProgressSummary call.
    val raceLabel: String = "",
    val raceLocation: String = "",
    val unsyncedCount: Int = 0,
    val lastSyncedAtMillis: Long? = null,
    val serverStatus: ServerStatusState = ServerStatusState(ServerStatus.UNKNOWN, null),
    // TODO.md "move the peer activity view from the count mode screen to the history screen...
    // but leave a feedback line on the count mode screen on the number of lines received" — the
    // raw PeerActivityLineUi list itself now lives on RaceHistoryDetailScreen instead (see
    // RaceHistoryDetailViewModel); this is just its count, for CountModeScreen's own one-line
    // feedback.
    val peerActivityCount: Int = 0,
    // Diagnostic aid for the live "paired but not converging" investigation — lets the one-line
    // feedback below actually show whether anything new just arrived, not just a count that could
    // itself be stale. Null (never shown) until at least one peer row exists.
    val peerActivityLatestAtMillis: Long? = null,
    // TODO.md "if a phone starts count mode and it can see 2 other nearby peers it must abandon
    // the mode (on the assumption they are paired)" — set once (never cleared again; the screen
    // exits right after) by startDetectionAfterCrowdCheck, before beacon detection ever starts.
    val tooCrowdedNotice: TooCrowdedNotice? = null,
    // TODO.md follow-up: "when a count mode phone goes out of range of its pair and it can no
    // longer see any beacons... it is to be presumed to have walked away from the pen" — see
    // checkWalkedAwayFromPen's own doc. Unlike tooCrowdedNotice above, this CAN be cleared again
    // (dismissPresumedLeftPenNotice) — it's a presumption, not a certainty, so the operator can
    // decline and keep going.
    val presumedLeftPenNotice: Boolean = false,
)

/** TODO.md's "2 other nearby peers already visible at mode-start = assume they're already an
 *  established pair" heuristic — see [CountModeViewModel.startDetectionAfterCrowdCheck]'s own
 *  doc. Carries their names purely for the dialog's own message. */
data class TooCrowdedNotice(val otherPeerNames: List<String>)
