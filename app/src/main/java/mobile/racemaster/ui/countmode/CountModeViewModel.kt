package mobile.racemaster.ui.countmode

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import mobile.racemaster.data.beacon.BeaconScanDecoder
import mobile.racemaster.data.db.entity.HistoryAction
import mobile.racemaster.data.db.entity.HistoryLineEntity
import mobile.racemaster.data.db.entity.HistoryMode
import mobile.racemaster.data.db.entity.PeerSeenRecordEntity
import mobile.racemaster.data.mule.BleConnectionLog
import mobile.racemaster.data.mule.BluetoothStateRepository
import mobile.racemaster.data.mule.BtPollingStatus
import mobile.racemaster.data.mule.LocationStateRepository
import mobile.racemaster.data.mule.MuleRepository
import mobile.racemaster.data.mule.ProgressRepository
import mobile.racemaster.data.mule.ServerStatus
import mobile.racemaster.data.mule.ServerStatusRepository
import mobile.racemaster.data.mule.ServerStatusState
import mobile.racemaster.data.mule.collectScanResiliently
import mobile.racemaster.data.mule.toHistoryAction
import mobile.racemaster.data.peersync.PeerGroupDetector
import mobile.racemaster.data.peersync.PeerSyncEngine
import mobile.racemaster.data.peersync.PeerSyncRepository
import mobile.racemaster.data.repository.CountBeaconStatus
import mobile.racemaster.data.repository.CountModeRepository
import mobile.racemaster.data.repository.LineSyncState
import mobile.racemaster.data.repository.RaceRepository
import mobile.racemaster.data.repository.latestCountEventRowByBeacon
import mobile.racemaster.data.repository.lineSyncState
import mobile.racemaster.data.repository.linesWithAnySync
import mobile.racemaster.data.repository.mergedStatusByBeacon
import mobile.racemaster.data.repository.parseBeaconCount
import mobile.racemaster.data.repository.latestPeerCountEventRowByBeacon
import mobile.racemaster.data.repository.notYetReseenBeacons
import mobile.racemaster.data.repository.shouldRecordDetection
import mobile.racemaster.data.repository.unionSeenBeacons
import mobile.racemaster.data.settings.AppMode
import mobile.racemaster.data.settings.SettingsRepository
import mobile.racemaster.di.appContainer
import mobile.racemaster.ui.bibsmode.displayName
import mobile.racemaster.ui.btPollingStatusFlow
import mobile.racemaster.ui.deviceNameFlow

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
)

// originDeviceName is non-null exactly for a same-group peer's own report of this beacon that
// THIS device has never itself recorded (see recomputeOutstanding) — same-mode peer-sync
// feature, Phase 4. Null means an ordinary local COUNT_SEEN row, same as before this field
// existed. CountModeScreen's own "Eject" link is offered for one just the same (ejectBeacon
// accepts a peer-only-seen beacon via allowWithoutLocalRecord — TODO.md "a bib must be ejectable
// no matter what phone did the initial detection") — originDeviceName here is purely for the
// "(via <device>)" display text, not an eject-availability gate.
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

// See CountModeViewModel's own race-progress collector — packed into one small holder rather
// than combine()'s own 6th/7th argument, same Triple/Pair-packing reasoning BibsModeViewModel's
// own raceAndEntriesFlow doc gives (kotlinx coroutines' typed combine() overloads only go up to 5).
private data class RaceProgressInfo(
    val raceLabel: String = "",
    val raceLocation: String = "",
    val unsyncedCount: Int = 0,
    val lastSyncedAtMillis: Long? = null,
    val serverStatus: ServerStatusState = ServerStatusState(ServerStatus.UNKNOWN, null),
)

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

/**
 * Pre-start headcount — docs/beacon-detection-plan.md's Count mode. Detection itself is purely
 * passive: no tap, no per-beacon confirmation, just a running "unique beacons seen" count as
 * runners walk past the phone. The operator can still eject an already-seen beacon directly —
 * [ejectBeacon] (TODO.md: a runner leaves and comes back later having forgotten their kit, or
 * the operator needs to un-count one entered by mistake) — and an ejected beacon is NOT let back
 * in just because it's detected again: [commitDetection] leaves it out of the count entirely
 * until the operator explicitly calls [unejectBeacon] (TODO.md's own "selecting the ejected link
 * should un-eject it"; an earlier version of this screen instead auto-recounted it after a fixed
 * cooldown, confirmed not to work operationally and dropped — see [HistoryAction.COUNT_EJECTED]/
 * [HistoryAction.COUNT_UNEJECTED]'s own docs). Both [ejectBeacon] and [unejectBeacon] sit behind
 * their own confirm dialog in [CountModeScreen] (TODO.md: "so the operator can check they hit
 * the right one") — a WAS_EJECTED beacon's own tag doubles as a re-eject link, confirmed the
 * same way, since [ejectBeacon] already accepts either a currently-seen or a WAS_EJECTED beacon. [lastDetectedAtMillis] is a separate, purely
 * cosmetic live-presence signal (TODO.md: "an ejected beacon that is visible should be
 * highlighted") — it never gates recording, only [OutstandingBeaconUi.currentlyVisible]. ViewModel-
 * scoped (not a [mobile.racemaster.data.mule.PeripheralSyncService]-hosted
 * process-lifetime engine like [mobile.racemaster.data.beacon.BeaconScanEngine]) — a pre-race
 * headcount is a short, actively-supervised task, the same reasoning
 * [mobile.racemaster.ui.closemode.CloseModeViewModel]'s own scan loop already follows; see the
 * plan's own doc for why this is the one genuinely judgment-call design choice here (easy to
 * promote to a process-lifetime engine later if operators background the screen mid-count).
 *
 * A sibling of [BeaconScanEngine], not a shared instance — the dedup key (beacon number, not
 * resolved bib — a beacon can be counted before its bib pairing is known, per the doc's own "a
 * count of unique beacons seen"), the gating mode, and the write target (COUNT_SEEN rows via
 * [CountModeRepository], not Bibs entries) all differ from Bibs' own checkpoint detection.
 * [handleBeacon] commits on the very first in-range reading, no confidence threshold — direct
 * feedback that Count's only question is "did this runner turn up at the start," not a timed
 * split, so a spurious single reading costs nothing worse than counting someone a few seconds
 * early; [BeaconScanEngine] dropped the same former 3-reading debounce for the same reason (see
 * its own doc).
 *
 * Reached only via Setup Race's own Bibs mode at the "Pen" location (`Routes.BIBS_MODE`'s own
 * location dispatch — see RacemasterNavHost's own doc) — unlike
 * [mobile.racemaster.ui.closemode.CloseModeViewModel], there is no standing Beacons-hub shortcut
 * to this screen any more (TODO.md: Count only ever makes sense against a race already set up
 * for it, unlike Close — see [mobile.racemaster.ui.beaconops.BeaconOperationsScreen]'s own doc).
 * Recording a count itself never branches on `race.mode` — it just records COUNT_SEEN rows
 * against whatever `activeRaceId` is; the top bar's own Stop button (see
 * [CountModeUiState.canStopCountMode]) still checks the race's current mode, mostly as a
 * defensive guard now that the mismatched-mode path is unreachable.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CountModeViewModel(
    private val muleRepository: MuleRepository,
    private val countModeRepository: CountModeRepository,
    private val progressRepository: ProgressRepository,
    private val raceRepository: RaceRepository,
    private val settingsRepository: SettingsRepository,
    private val peerGroupDetector: PeerGroupDetector,
    private val peerSyncRepository: PeerSyncRepository,
    private val peerSyncEngine: PeerSyncEngine,
    private val bluetoothStateRepository: BluetoothStateRepository,
    locationStateRepository: LocationStateRepository,
    private val serverStatusRepository: ServerStatusRepository,
    private val bleConnectionLog: BleConnectionLog,
) : ViewModel() {
    private val _uiState = MutableStateFlow(CountModeUiState())
    val uiState: StateFlow<CountModeUiState> = _uiState.asStateFlow()

    private val raceIdFlow: StateFlow<Long?> = settingsRepository.activeRaceId
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    // Echoed under the title (TODO.md) — same "Device name: ..." convention every other mode's
    // own RaceProgressSummary already shows; Count has no such shared header, so this screen
    // reads it directly.
    val deviceName: StateFlow<String?> = deviceNameFlow(settingsRepository)

    // Same-group peers currently nearby over BLE — PeerSyncEngine is independent of this
    // ViewModel's own lifecycle (see its own doc), so this just exposes its already-live
    // StateFlow directly rather than re-deriving anything.
    val nearbyPeerNames: StateFlow<List<String>> = peerSyncEngine.nearbyPeerNames

    // The subset of nearbyPeerNames this device is actually syncing with, and (only when there's
    // an actual choice to make) the inline picker's own options — see PeerSyncEngine.
    // selectedPeerNames/peerChoices' own docs.
    val selectedPeerNames: StateFlow<List<String>> = peerSyncEngine.selectedPeerNames
    val peerChoices: StateFlow<List<PeerSyncEngine.SelectablePeer>> = peerSyncEngine.peerChoices

    // Non-null once some OTHER mutual pair has formed among the nearby same-group peers,
    // excluding this device — see PeerSyncEngine.excludedNotice's own doc. The screen's own
    // dismiss action on this is the exact same stopMode()+onHome() the "Stop Count Mode?" dialog
    // already uses; nothing here forces that navigation on its own.
    val excludedNotice: StateFlow<PeerSyncEngine.ExcludedNotice?> = peerSyncEngine.excludedNotice

    fun setPeerSelected(shortDeviceId: Long, selected: Boolean) {
        peerSyncEngine.setPeerSelected(shortDeviceId, selected)
    }

    // Same Bluetooth/Location status Bibs/Time Mode already show (see BtPollingStatusLine's own
    // doc) — Count has no such line of its own today; this is what makes a Location-off phone's
    // own silently-empty nearbyPeerNames above explicable from this screen alone, rather than
    // looking like an unexplained bug.
    val btPollingStatus: StateFlow<BtPollingStatus> = btPollingStatusFlow(bluetoothStateRepository, locationStateRepository, settingsRepository)

    // Guards against a duplicate COUNT_SEEN row for the same beacon — every single advertisement
    // from an already-committing beacon re-triggers commitDetection instantly (there's no
    // debounce any more — see handleBeacon's own doc), re-entering it before the first call's
    // db.withTransaction has completed and fed back through seenBeaconNumbers (which only updates
    // once that write's own Flow re-emits — strictly after the fact, not synchronously). Marked
    // synchronously, before commitDetection's own first suspension point, so a whole burst of
    // 200ms-spaced advertisements arriving while one commit is still in flight only ever lets the
    // first one through; cleared once that attempt finishes (success or failure) so a legitimate
    // later recount (e.g. after an eject/uneject round-trip) is never blocked by it.
    private val inFlightCommits = ConcurrentHashMap.newKeySet<Int>()

    // Every beacon's own last-detected instant, regardless of debounce/commit state — purely for
    // the live "currently visible" highlight (TODO.md), recomputed into
    // CountModeUiState.outstanding's own currentlyVisible flag by the ticker in init{}. Never
    // read by commitDetection/recordCount — detection gating is unaffected by this map.
    //
    // In-memory only — wiped by any ViewModel recreation, including a full app process restart.
    // Confirmed live as a real bug (TODO.md): a Mi 9 SE's app process crashed mid-Count-Mode
    // (traced to a BLE connect failure — see MulePullClient's own "Cannot connect peripheral that
    // has been cancelled" doc), and the fresh ViewModel it came back up as started this map empty
    // — since checkWalkedAwayFromPen's own quiet-timer can't start counting from a `null` last-
    // detection time, the "left the pen" notice stayed silent for tens of minutes afterward,
    // until some later beacon sighting (not a fresh count — all 5 were already counted — just a
    // still-broadcasting beacon nearby refreshing this map without writing anything new) finally
    // gave it something to measure quietness against. restoredLastActivityAtMillis below is what
    // actually fixes that: checkWalkedAwayFromPen takes the max of this map and that field, so a
    // freshly recreated ViewModel still has a real timestamp to work from immediately.
    private val lastDetectedAtMillis = ConcurrentHashMap<Int, Long>()

    // See lastDetectedAtMillis's own doc for why this exists: a durable floor under its own
    // quiet-timer, re-derived from this race's own persisted COUNT_SEEN/COUNT_EJECTED/
    // COUNT_UNEJECTED rows (via the statusEvents already collected below for statusByBeacon) every
    // time that Flow re-emits — current-segment-scoped the same way observeStatusEvents already
    // is, so an old segment from before a relocate/reset never leaks in. Null exactly when this
    // race's current Count Mode segment has no such row yet at all (a genuinely fresh headcount,
    // nobody's walked away from anything) — checkWalkedAwayFromPen must stay silent then, the same
    // as it always has, not presume isolation from the very first tick.
    @Volatile
    private var restoredLastActivityAtMillis: Long? = null

    private var bibByBeaconNumber: Map<Int, Int> = emptyMap()

    // Mirrors countModeRepository.observeCounts(raceId)'s own rows (already fold-aware — an
    // ejected-and-not-yet-un-ejected beacon's own COUNT_SEEN row is excluded — see
    // CountModeRepository.observeCounts' own doc) — the single source of truth for "already
    // counted," same reasoning BeaconScanEngine.recordedBibs documents, just keyed by beacon
    // number instead of resolved bib.
    @Volatile
    private var seenBeaconNumbers: Set<Int> = emptySet()

    // Each beacon's own EJECTED/WAS_EJECTED status, read separately from
    // countModeRepository.observeStatusEvents/statusByBeacon — see that function's own doc for why
    // this can't be derived from seenBeaconNumbers' own (fold-collapsed) rows. commitDetection's
    // own "stay excluded until explicitly let back in" gate reads this map directly; WAS_EJECTED
    // is purely informational there (gates nothing).
    @Volatile
    private var statusByBeacon: Map<Int, CountBeaconStatus> = emptyMap()

    // See notYetReseenBeacons' own doc for why recomputeOutstanding's "seen" union needs this,
    // not statusByBeacon above, to decide whether a beacon still needs re-seeing: a later,
    // redundant un-eject (one that doesn't target a still-live eject) can flip statusByBeacon to
    // WAS_EJECTED even after a genuinely fresh, later-than-the-real-eject COUNT_SEEN already
    // happened, and statusByBeacon alone can't tell the two apart.
    @Volatile
    private var notYetReseenBeacons: Set<Int> = emptySet()

    // Same-mode peer-sync feature, Phase 4: every beacon a same-group Count peer has reported,
    // mapped to its most recent reporting peer's own device name — see peerSeenBeaconsFlow's own
    // doc. Folded into seenBeaconNumbers' union in recomputeOutstanding, same reasoning
    // statusByBeacon documents for why this is a second, separately-updated field rather than
    // baked into seenBeaconNumbers itself: the two have genuinely different provenance (this
    // device's own fold-aware local rows vs. another device's raw reports) that recomputeOutstanding
    // still needs to tell apart (a peer-only entry has no local row for Eject to target).
    @Volatile
    private var peerSeenOriginByBeacon: Map<Int, String> = emptyMap()

    // This device's own local COUNT_SEEN row per beacon (not just its beacon number, the way
    // seenBeaconNumbers reduces it) — recomputeOutstanding needs the row itself (lineNumber,
    // syncedAtMillis) to compute each one's own LineSyncState for the "Seen" list's new
    // red->orange->green colouring (TODO.md). A peer-sourced entry has no row here at all —
    // SeenBeaconUi.syncState stays null for one, same reasoning its own doc gives for withholding
    // the Eject link.
    @Volatile
    private var localSeenRowsByBeacon: Map<Int, HistoryLineEntity> = emptyMap()

    // This device's own latest local COUNT_SEEN/COUNT_EJECTED/COUNT_UNEJECTED row per beacon (see
    // latestCountEventRowByBeacon's own doc) — recomputeOutstanding's own counterpart to
    // localSeenRowsByBeacon above, for the "Ejected"/"Not Seen" list's new red->orange->green
    // colouring (TODO.md). Unlike localSeenRowsByBeacon, this is read against statusByBeacon's own
    // merged result rather than used unconditionally — see recomputeOutstanding's own doc for why.
    @Volatile
    private var localStatusRowByBeacon: Map<Int, HistoryLineEntity> = emptyMap()

    // latestPeerCountEventRowByBeacon's own peer-row counterpart to localStatusRowByBeacon above —
    // recomputeOutstanding falls back to this (and its own syncedAtMillis — see
    // PeerSeenRecordEntity.syncedAtMillis's own doc) when the currently-winning status/seen event
    // for a beacon turns out to be peer-sourced rather than local, so that row's real sync state
    // (confirmed at the server or not) shows the same on every phone that's merged it, not just
    // whichever device actually wrote it.
    @Volatile
    private var peerStatusRowByBeacon: Map<Int, PeerSeenRecordEntity> = emptyMap()

    // Every lineNumber with at least one LineSyncEntity row (relayed to somebody, sink or not) —
    // see the top-level linesWithAnySync() function's own doc. The other half lineSyncState
    // needs alongside each row's own syncedAtMillis. Named with its own "Set" suffix (unlike
    // that function's identically-named parameter elsewhere in this codebase) just to keep this
    // field visually distinct from the function that computes it, used right below.
    @Volatile
    private var linesWithAnySyncSet: Set<Long> = emptySet()

    init {
        // TODO.md "one of the pair exiting the count mode screen must implicitly un-pair
        // itself" — PeerSyncEngine is a process-lifetime engine, independent of this screen, so
        // without this it would keep answering as this pair's confirmed partner indefinitely
        // even after the operator has left; see onCleared's own matching setActive(false) and
        // PeerSyncEngine.setActive's own doc for how the two together make this stick (re-
        // entering this screen re-enables normal auto-pick/picker behavior from a clean slate).
        bleConnectionLog.log("lifecycle", "CountModeViewModel init (instance=${System.identityHashCode(this)})")
        peerSyncEngine.setActive(true)
        viewModelScope.launch { startDetectionAfterCrowdCheck() }
        viewModelScope.launch { tickCurrentlyVisible() }
        // Same feedback RaceProgressSummary already derives for Bibs/Time Mode — a separate,
        // independent collector (not folded into the combine below) since it's unrelated to the
        // counting logic that drives, matching this class's own established "separate collectors
        // each update their own slice of _uiState" convention (see canStopCountMode's own
        // collector just below for the precedent).
        viewModelScope.launch {
            raceIdFlow.flatMapLatest { raceId ->
                if (raceId == null) {
                    flowOf(RaceProgressInfo())
                } else {
                    combine(
                        raceRepository.observeRace(raceId),
                        countModeRepository.observeUnsyncedCount(raceId),
                        combine(countModeRepository.observeLastSyncedAtMillis(raceId), serverStatusRepository.state) { lastSyncedAtMillis, serverStatus ->
                            lastSyncedAtMillis to serverStatus
                        },
                    ) { race, unsyncedCount, (lastSyncedAtMillis, serverStatus) ->
                        RaceProgressInfo(race?.label.orEmpty(), race?.location.orEmpty(), unsyncedCount, lastSyncedAtMillis, serverStatus)
                    }
                }
            }.collectLatest { info ->
                _uiState.update {
                    it.copy(
                        raceLabel = info.raceLabel,
                        raceLocation = info.raceLocation,
                        unsyncedCount = info.unsyncedCount,
                        lastSyncedAtMillis = info.lastSyncedAtMillis,
                        serverStatus = info.serverStatus,
                    )
                }
            }
        }
        viewModelScope.launch {
            raceIdFlow.flatMapLatest { raceId ->
                if (raceId == null) flowOf(null) else raceRepository.observeRace(raceId).map { it?.mode to it?.location }
            }.collectLatest { modeAndLocation ->
                val (mode, location) = modeAndLocation ?: (null to null)
                _uiState.update {
                    it.copy(canStopCountMode = mode == AppMode.BIBS.name && location.equals("Pen", ignoreCase = true))
                }
            }
        }
        viewModelScope.launch {
            raceIdFlow.collectLatest { raceId ->
                lastDetectedAtMillis.clear()
                inFlightCommits.clear()
                _uiState.update { it.copy(raceId = raceId) }
                if (raceId == null) {
                    bibByBeaconNumber = emptyMap()
                    seenBeaconNumbers = emptySet()
                    statusByBeacon = emptyMap()
                    notYetReseenBeacons = emptySet()
                    peerSeenOriginByBeacon = emptyMap()
                    localSeenRowsByBeacon = emptyMap()
                    localStatusRowByBeacon = emptyMap()
                    peerStatusRowByBeacon = emptyMap()
                    linesWithAnySyncSet = emptySet()
                    restoredLastActivityAtMillis = null
                    _uiState.update {
                        it.copy(outstanding = emptyList(), seen = emptyList(), totalIssued = 0, uniqueBeaconsSeen = 0)
                    }
                    return@collectLatest
                }
                combine(
                    progressRepository.observeIssuedBeacons(raceId),
                    // Paired rather than a 6th top-level combine argument — kotlinx coroutines'
                    // typed combine() overloads only go up to 5, same reasoning RaceProgressInfo's
                    // own collector above already follows.
                    combine(countModeRepository.observeCounts(raceId), raceRepository.observeLineSyncs(raceId)) { rows, lineSyncs -> rows to lineSyncs },
                    countModeRepository.observeStatusEvents(raceId),
                    peerSeenBeaconsFlow(raceId),
                    peerStatusRowsFlow(raceId),
                ) { issued, (rows, lineSyncs), statusEvents, peerSeen, peerStatusRows ->
                    bibByBeaconNumber = issued.associate { it.beaconNumber!! to it.bibNumber }
                    localSeenRowsByBeacon = rows.filter { it.action == HistoryAction.COUNT_SEEN }
                        .mapNotNull { row -> parseBeaconCount(row.note)?.let { it to row } }.toMap()
                    seenBeaconNumbers = localSeenRowsByBeacon.keys
                    linesWithAnySyncSet = linesWithAnySync(lineSyncs)
                    // TODO.md "if a beacon is ejected it must be flagged as such on all phones
                    // counting beacons" — merged across this device's own events and a same-group
                    // peer's own reported events, see mergedStatusByBeacon's own doc.
                    statusByBeacon = mergedStatusByBeacon(statusEvents, peerStatusRows)
                    notYetReseenBeacons = notYetReseenBeacons(statusEvents, peerStatusRows)
                    // See restoredLastActivityAtMillis's own doc — statusEvents is already this
                    // race's current-segment COUNT_SEEN/COUNT_EJECTED/COUNT_UNEJECTED rows, so
                    // this is free (no separate query) and stays current every time it re-emits.
                    restoredLastActivityAtMillis = statusEvents.maxOfOrNull { it.timestampMillis }
                    localStatusRowByBeacon = latestCountEventRowByBeacon(statusEvents)
                    peerStatusRowByBeacon = latestPeerCountEventRowByBeacon(peerStatusRows)
                    peerSeenOriginByBeacon = peerSeen
                    _uiState.update {
                        it.copy(
                            totalIssued = issued.size,
                            peerActivityCount = peerStatusRows.size,
                            peerActivityLatestAtMillis = peerStatusRows.maxOfOrNull { row -> row.timestampMillis },
                        )
                    }
                    recomputeOutstanding()
                }.collect { }
            }
        }
    }

    // Recomputes CountModeUiState.outstanding's own currentlyVisible flag every
    // VISIBLE_RECOMPUTE_INTERVAL_MILLIS for as long as this ViewModel is alive — a beacon drops
    // out of "currently visible" once it's genuinely been quiet for VISIBLE_WINDOW_MILLIS,
    // without needing a dedicated event for "it just went out of range" the way detectionTracking
    // itself has none either. Also drives checkWalkedAwayFromPen's own doc — same cadence is
    // plenty for a presumption that's meant to fire on a scale of seconds, not an exact instant.
    private suspend fun tickCurrentlyVisible() {
        while (viewModelScope.isActive) {
            recomputeOutstanding()
            checkWalkedAwayFromPen()
            delay(VISIBLE_RECOMPUTE_INTERVAL_MILLIS)
        }
    }

    // See checkWalkedAwayFromPen's own doc. walkedAwaySnoozedUntilMillis is a SNOOZE, not a
    // one-shot-per-episode suppression — confirmed live that the latter reads as "Stay" being
    // silently ignored forever once the operator declines once, which isn't what's wanted: if
    // the phone really is still away, it should ask again after a while, not just once.
    @Volatile
    private var walkedAwaySnoozedUntilMillis = 0L

    /** TODO.md's follow-up to the mesh-wide pairing work: "when a count mode phone goes out of
     *  range of its pair and it can no longer see any beacons (for a cooldown period of a few
     *  seconds) it is to be presumed to have walked away from the pen" — today such a phone just
     *  silently drops to 'solo' mode and, on re-appearing at the pen later, rejoins its original
     *  pair, locking out whatever newcomer may have taken its place in the meantime ([setActive]
     *  false only ever fires on an EXPLICIT screen exit, never on a presumed one like this).
     *
     *  Surfaces [CountModeUiState.presumedLeftPenNotice] as a genuine confirm dialog, not a
     *  forced exit — this is a presumption from indirect signals, not a certainty — once this
     *  device has been confirmed-paired with someone at least once
     *  ([PeerSyncEngine.partnerLastSeenAtMillis] non-null: a phone that never had a partner in
     *  the first place is working solo on purpose, not isolated by surprise), no beacon has been
     *  detected at all for [WALKED_AWAY_QUIET_MILLIS], and there's no pending picker choice
     *  (genuinely isolated, not mid-negotiation with an operator actively choosing).
     *
     *  Driven by beacon silence ALONE, not also by [PeerSyncEngine.partnerLastSeenAtMillis]
     *  going quiet for the same window — confirmed live, directly from the user, that gating on
     *  both independently was still too slow: a beacon's own counting range
     *  ([COUNT_MAX_DISTANCE_METERS]) is far shorter than the paired phone's own BLE connection
     *  range, so the partner link can easily stay alive for well beyond this cooldown after the
     *  operator has unambiguously walked out of beacon range — waiting on the slower of the two
     *  signals meant waiting on the partner link, defeating the point. Beacon silence alone is
     *  the authoritative, short-range signal for "not at the pen anymore"; partner presence here
     *  is only ever a one-time history check (has this device ever had a partner at all), never
     *  a timing gate.
     *
     *  [lastBeaconAtMillis] takes the max of [lastDetectedAtMillis] (this ViewModel's own live
     *  detections) and [restoredLastActivityAtMillis] (this race's persisted Count Mode history,
     *  capped by [RESTORED_ACTIVITY_MAX_AGE_MILLIS] — see its own doc) rather than just the
     *  former — see [lastDetectedAtMillis]'s own doc for the confirmed field bug that's for: a
     *  ViewModel recreated after a crash (or any other process restart) starts the live map
     *  empty, and without a persisted floor to fall back on this function could only ever start
     *  measuring quietness from whatever the NEXT beacon sighting happens to be — which may be a
     *  long time coming, or never, exactly backwards from what's wanted the moment after a crash.
     *  The age cap matters just as much: confirmed live, entering Count Mode on a segment that
     *  already has some old COUNT_SEEN row (e.g. a beacon tested during setup, or just reopening
     *  a parked segment later) showed this dialog immediately, before this screen visit had seen
     *  anything itself — because that floor is, by definition, already "stale" the instant it's
     *  read. Only a floor young enough to plausibly be "still mid-quiet-period from just before a
     *  crash" is honored; anything older is treated the same as no persisted history at all.
     *
     *  Also gated on [bibByBeaconNumber] being non-empty — confirmed live, this is actually the
     *  common case the age cap alone didn't cover: entering Count Mode before any beacons have
     *  been issued for this race yet (progress.json hasn't synced, or this course isn't using
     *  Beacons at all) means there's no expectation list at all, i.e. no race actively being
     *  counted — see [handleBeacon]'s own identical gate. There's nothing to have "walked away"
     *  from when nothing is being counted, so this presumption has no business running at all,
     *  independent of how old or young any leftover history happens to be. */
    private fun checkWalkedAwayFromPen() {
        if (bibByBeaconNumber.isEmpty()) return
        if (peerSyncEngine.partnerLastSeenAtMillis.value == null) return
        val now = System.currentTimeMillis()
        val restoredFloor = restoredLastActivityAtMillis?.takeIf { now - it <= RESTORED_ACTIVITY_MAX_AGE_MILLIS }
        val lastBeaconAtMillis = maxOf(
            lastDetectedAtMillis.values.maxOrNull() ?: Long.MIN_VALUE,
            restoredFloor ?: Long.MIN_VALUE,
        ).takeIf { it != Long.MIN_VALUE }
        // Quiet is measured from the later of the last beacon and the end of the last scan stall: the
        // scan wasn't listening during one, so that time says nothing about the beacons, and they
        // need a full quiet period of working scan after it before being presumed gone.
        val quietSinceMillis = lastBeaconAtMillis?.let { maxOf(it, bluetoothStateRepository.lastScanStallEndedAtMillis() ?: Long.MIN_VALUE) }
        val beaconQuietLongEnough = quietSinceMillis != null && now - quietSinceMillis >= WALKED_AWAY_QUIET_MILLIS
        if (!beaconQuietLongEnough) {
            walkedAwaySnoozedUntilMillis = 0L
            return
        }
        // Beacons look quiet when the whole scan abruptly stops delivering (the Bluetooth stack
        // holds results back for ~10-13s, then delivers them late in a burst) — that's the stack
        // misbehaving, not the operator leaving, so don't ask while it is. Only an abrupt cut from
        // a dense stream counts (see ScanStallTracker): a phone walking out of range fades out, and
        // one in an empty field never had a dense stream, so both are still asked.
        if (bluetoothStateRepository.isScanStallSuspected()) return
        if (now < walkedAwaySnoozedUntilMillis) return
        // Mid-negotiation (an operator actively being asked to pick among 3+ nearby peers) is
        // not "isolated" even though there's currently no confirmed partner either way.
        if (peerSyncEngine.peerChoices.value.isNotEmpty()) return
        if (!_uiState.value.presumedLeftPenNotice) {
            // Once per raising, not per tick: the one line that says when and why the operator was
            // asked, so it can be lined up with link drops and scan stalls in the same log.
            val partnerSeenAt = peerSyncEngine.partnerLastSeenAtMillis.value
            bleConnectionLog.log(
                "walked-away",
                "asking 'Left the pen?': beaconQuiet=${now - (quietSinceMillis ?: now)}ms " +
                    "partnerLastSeenAgo=${partnerSeenAt?.let { now - it }}ms " +
                    "lastScanStallEndedAgo=${bluetoothStateRepository.lastScanStallEndedAtMillis()?.let { now - it }}ms " +
                    "beaconsDetectedThisVisit=${lastDetectedAtMillis.size} restoredFloorUsed=${restoredFloor != null}",
            )
        }
        _uiState.update { it.copy(presumedLeftPenNotice = true) }
    }

    /** Operator declined [checkWalkedAwayFromPen]'s presumption — keeps running, and (see that
     *  function's own doc) is asked again after [WALKED_AWAY_SNOOZE_MILLIS] if still isolated
     *  and quiet, rather than either nagging every tick or never asking again this episode. */
    fun dismissPresumedLeftPenNotice() {
        walkedAwaySnoozedUntilMillis = System.currentTimeMillis() + WALKED_AWAY_SNOOZE_MILLIS
        bleConnectionLog.log("walked-away", "'Left the pen?' dismissed by the operator (snoozed)")
        _uiState.update { it.copy(presumedLeftPenNotice = false) }
    }

    // Same-mode peer-sync feature, Phase 4: a beacon a same-group peer has reported counts as
    // converged state just as much as this device's own local COUNT_SEEN row does — the entire
    // point of this feature is that several Count phones share one combined picture of who's
    // been counted, not each its own separate tally (see the design doc's own framing). Folded
    // into outstanding/seen/uniqueBeaconsSeen here (display only); peerSeenOriginByBeacon never
    // feeds commitDetection's own "already seen" gate (handleBeacon/commitDetection are
    // untouched) — this device still writes its own local COUNT_SEEN row if it also physically
    // detects a beacon a peer already reported, exactly as before this feature existed. That's a
    // deliberate choice, not an oversight: a local row is this device's own append-only ledger
    // entry, independent of whatever any peer has or hasn't reported.
    private fun recomputeOutstanding() {
        val now = System.currentTimeMillis()
        val peerSeen = peerSeenOriginByBeacon
        // peerSeen (observeLatestOriginByBeacon) tags a beacon by whichever peer row is most
        // recent for it regardless of action. notYetReseenBeacons (not statusByBeacon — see its
        // own doc) is what keeps a stale old sighting in either set from silently re-instating a
        // beacon that hasn't genuinely been re-seen since its last eject.
        val unionSeen = unionSeenBeacons(seenBeaconNumbers, peerSeen.keys, notYetReseenBeacons)
        val outstanding = bibByBeaconNumber.entries
            .filter { (beaconNumber, _) -> beaconNumber !in unionSeen }
            .map { (beaconNumber, bibNumber) ->
                val status = statusByBeacon[beaconNumber]
                // TODO.md "the ejected lines should follow the same colouring scheme as the seen
                // lines", plus the direct follow-up that a line synced anywhere must show as such
                // everywhere — prefer this device's own local row when it actually matches the
                // currently-shown (possibly peer-merged) status; otherwise the winning status must
                // have come from a peer (see peerStatusRowByBeacon's own doc), whose own
                // syncedAtMillis reports its real sync state just as well as a local row's would.
                val localRow = localStatusRowByBeacon[beaconNumber]
                val localStatus = when (localRow?.action) {
                    HistoryAction.COUNT_EJECTED -> CountBeaconStatus.EJECTED
                    HistoryAction.COUNT_UNEJECTED -> CountBeaconStatus.WAS_EJECTED
                    else -> null
                }
                val peerRow = peerStatusRowByBeacon[beaconNumber]
                val peerStatus = when (peerRow?.toHistoryAction()) {
                    HistoryAction.COUNT_EJECTED -> CountBeaconStatus.EJECTED
                    HistoryAction.COUNT_UNEJECTED -> CountBeaconStatus.WAS_EJECTED
                    else -> null
                }
                val syncState = when {
                    localRow != null && localStatus == status ->
                        lineSyncState(localRow.syncedAtMillis, localRow.lineNumber in linesWithAnySyncSet)
                    peerRow != null && peerStatus == status ->
                        // Merely having this row at all proves it already reached this device via
                        // relay — hasAnySync is unconditionally true; syncedAtMillis (now carried
                        // over the wire — see SyncRecord.syncedAtMillis's own doc) is what tells
                        // RELAYED (orange) apart from fully SYNCED (green).
                        lineSyncState(peerRow.syncedAtMillis, hasAnySync = true)
                    else -> null
                }
                OutstandingBeaconUi(
                    bibNumber = bibNumber,
                    beaconNumber = beaconNumber,
                    status = status,
                    currentlyVisible = (lastDetectedAtMillis[beaconNumber]?.let { now - it <= VISIBLE_WINDOW_MILLIS }) ?: false,
                    syncState = syncState,
                )
            }
            .sortedBy { it.bibNumber }
        val seen = unionSeen
            .map { beaconNumber ->
                // A beacon this device has ALSO recorded locally is shown as its own local entry
                // (originDeviceName null), even if a peer happens to have reported it too — only
                // a peer-ONLY beacon (no local row at all) is tagged with where it came from.
                val originDeviceName = if (beaconNumber in seenBeaconNumbers) null else peerSeen[beaconNumber]
                // TODO.md "count mode lines need to follow the red->orange->green colour scheme",
                // plus the direct follow-up that a line synced anywhere must show as such
                // everywhere — a peer-only entry (originDeviceName non-null) has no local row of
                // its own, but the matching peer COUNT_SEEN row's own syncedAtMillis (see
                // peerStatusRowByBeacon's own doc) reports its real sync state just as well.
                val syncState = if (originDeviceName == null) {
                    localSeenRowsByBeacon[beaconNumber]?.let { row -> lineSyncState(row.syncedAtMillis, row.lineNumber in linesWithAnySyncSet) }
                } else {
                    peerStatusRowByBeacon[beaconNumber]
                        ?.takeIf { it.toHistoryAction() == HistoryAction.COUNT_SEEN }
                        ?.let { row -> lineSyncState(row.syncedAtMillis, hasAnySync = true) }
                }
                SeenBeaconUi(bibByBeaconNumber[beaconNumber], beaconNumber, originDeviceName, syncState)
            }
            .sortedBy { it.bibNumber ?: Int.MAX_VALUE }
        _uiState.update {
            it.copy(outstanding = outstanding, seen = seen, uniqueBeaconsSeen = unionSeen.size)
        }
    }

    // This device's own current convergence-group key (see PeerGroupDetector.ownGroupKey's own
    // doc) scoped to [raceId], re-resolved every time the race's own label changes — null (same
    // as PeerGroupDetector's own "nothing to converge on yet" contract) folds straight through to
    // an empty peer map via flatMapLatest below, so every downstream read stays "local only"
    // exactly as it behaved before this feature existed. Passes HistoryMode.BIBS, not COUNT, to
    // ownGroupKey — that's the bucket-#2 (peer-discovery) mapping every Bibs location (including
    // Pen) now advertises/decodes as (see AppMode.toHistoryMode's own doc), with location itself
    // still correctly partitioning it. The *data* reads below stay keyed on HistoryMode.COUNT —
    // that's the separate, unaffected bucket-#1 tag PeerSyncEngine's own pull/merge path uses.
    private fun peerSeenBeaconsFlow(raceId: Long): Flow<Map<Int, String>> =
        raceRepository.observeRace(raceId)
            .map { race -> race?.let { peerGroupDetector.ownGroupKey(it.label, it.location, HistoryMode.BIBS) } }
            .distinctUntilChanged()
            .flatMapLatest { groupKey ->
                if (groupKey == null) flowOf(emptyMap()) else peerSyncRepository.observeLatestOriginByBeacon(groupKey, HistoryMode.COUNT)
            }

    // TODO.md "if a beacon is ejected it must be flagged as such on all phones counting beacons":
    // the raw peer rows mergedStatusByBeacon needs, same groupKey derivation as
    // peerSeenBeaconsFlow above (duplicated rather than shared — see BibsModeViewModel's own
    // observeLatestOriginByBib/observeGroup pair for the same already-established "two separate
    // reads of the same underlying group, for two different purposes" precedent).
    private fun peerStatusRowsFlow(raceId: Long): Flow<List<PeerSeenRecordEntity>> =
        raceRepository.observeRace(raceId)
            .map { race -> race?.let { peerGroupDetector.ownGroupKey(it.label, it.location, HistoryMode.BIBS) } }
            .distinctUntilChanged()
            .flatMapLatest { groupKey ->
                if (groupKey == null) flowOf(emptyList()) else peerSyncRepository.observeGroup(groupKey, HistoryMode.COUNT)
            }

    /** TODO.md "if a phone starts count mode and it can see 2 other nearby peers it must abandon
     *  the mode (on the assumption they are paired)... before it starts scanning for beacons",
     *  plus the follow-up: "when a paired phone disappears and a new one arrives it must pair
     *  with the existing one before it starts to scan for beacons, and that pairing must be as
     *  fast as an initial pairing". Gates [collectAdvertisements] (this screen's own
     *  ViewModel-scoped beacon scan, launched unconditionally before this change) behind reactive
     *  waits on [peerSyncEngine]'s own already-live flows — never a blind fixed delay, so this
     *  never runs any slower than [peerSyncEngine]'s own normal pairing negotiation (bounded by
     *  its `PAIRING_DISCOVERY_INTERVAL`) does for a first-ever encounter:
     *
     *  1. [PEER_DISCOVERY_SETTLE_MILLIS] gives the background discovery scan (already running
     *     continuously, independent of this screen) a brief, bounded moment to have actually
     *     received an advertisement from an already-nearby peer, in case this screen opened
     *     before any scan result existed yet (a fresh app launch) — skipped entirely (returns
     *     immediately) the moment any peer is seen, so an already-populated nearbyPeerNames (the
     *     common case: the operator was already on Mode Picker with the engine already scanning)
     *     costs nothing here.
     *  2. With anyone at all nearby, waits for [peerSyncEngine] to settle on ONE of three
     *     outcomes before ever deciding anything: actually confirm a pair
     *     ([PeerSyncEngine.selectedPeerNames] non-empty), get excluded
     *     ([PeerSyncEngine.excludedNotice] non-null), or surface a genuine multi-way tie needing
     *     an operator's choice ([PeerSyncEngine.peerChoices] non-empty). [PEER_PAIRING_TIMEOUT_MILLIS]
     *     is a generous safety net only (several times the engine's own negotiation interval),
     *     not the expected path, so a stalled or incompatible peer can't block this screen from
     *     ever starting to count.
     *
     *     Deliberately waits on ALL THREE outcomes, not just a pairing confirmation — confirmed
     *     live as the cause of a real bug otherwise: with 3 phones opening Count Mode
     *     simultaneously (all fresh, nobody paired yet), every one of them sees 2 others nearby
     *     from the very first instant, so the old code (which only ran this wait when exactly one
     *     peer was seen, treating 2+ as already-decided) fell straight through to the "too
     *     crowded" heuristic below before the mesh ever got a chance to resolve — wrongly
     *     abandoning all three instead of letting the genuine 3-way tie converge via the picker,
     *     the same mechanism that already works fine for a peer arriving after detection has
     *     started.
     *
     *  Re-checks every signal fresh after the wait (not reusing a captured snapshot from inside
     *  it) in case something changed right at the boundary.
     *
     *  Bails out entirely, showing neither [TooCrowdedNotice] nor starting
     *  [collectAdvertisements], the moment [PeerSyncEngine.excludedNotice] is confirmed non-null
     *  — excludedNotice is [PeerSyncEngine]'s own authoritative, mesh-confirmed "2 others have
     *  mutually paired without you" resolution (rendered directly by [CountModeScreen],
     *  independent of this function entirely); showing [TooCrowdedNotice] for the same situation
     *  on top of it is a confirmed double-dialog bug.
     *
     *  Proceeds straight to [collectAdvertisements] (never [TooCrowdedNotice]) whenever
     *  [PeerSyncEngine.peerChoices] is non-empty — a pending picker means genuinely undecided
     *  peers, not an already-established pair to defer to; [TooCrowdedNotice] is reserved for
     *  the case this function was actually written for: 2+ peers nearby with neither a
     *  resolution nor a pending choice, meaning (from this device's own perspective) there's
     *  nothing left for it to do here but ask the operator to free one of them up and retry. */
    private suspend fun startDetectionAfterCrowdCheck() {
        withTimeoutOrNull(PEER_DISCOVERY_SETTLE_MILLIS) {
            peerSyncEngine.nearbyPeerNames.first { it.isNotEmpty() }
        }
        if (peerSyncEngine.nearbyPeerNames.value.isNotEmpty()) {
            withTimeoutOrNull(PEER_PAIRING_TIMEOUT_MILLIS) {
                combine(
                    peerSyncEngine.selectedPeerNames,
                    peerSyncEngine.excludedNotice,
                    peerSyncEngine.peerChoices,
                ) { selected, excluded, choices -> selected.isNotEmpty() || excluded != null || choices.isNotEmpty() }
                    .first { it }
            }
        }
        if (peerSyncEngine.excludedNotice.value != null) return
        if (peerSyncEngine.peerChoices.value.isNotEmpty()) {
            collectAdvertisements()
            return
        }
        val others = peerSyncEngine.nearbyPeerNames.value
        if (others.size >= 2) {
            _uiState.update { it.copy(tooCrowdedNotice = TooCrowdedNotice(others)) }
            return
        }
        collectAdvertisements()
    }

    /** Confirmed live as the actual cause of a "no beacons seen" false alarm despite 5 being in
     *  range: this used to catch-and-give-up on any exception, same anti-pattern
     *  [mobile.racemaster.data.beacon.BeaconScanEngine.startScan]'s own doc names and specifically
     *  avoids (see that function's doc) — one transient failure permanently and silently ended
     *  Count Mode's own beacon detection for the rest of that screen visit, while every other
     *  consumer of the exact same shared scan (Close Mode's own detection via
     *  [mobile.racemaster.data.beacon.BeaconScanEngine], Mule/peer discovery) kept working fine,
     *  since each has its own independent `.collect{}` against the one shared upstream flow —
     *  a failure in this one's lambda never touches anyone else's. `while (isActive)` now retries
     *  the same way that engine's own loop does, so Count Mode survives a transient failure for
     *  as long as the operator stays on this screen, instead of needing to leave and re-enter it
     *  (which creates a fresh ViewModel, and so a fresh collector) to recover. */
    private suspend fun collectAdvertisements() {
        collectScanResiliently("beacon-scan", bleConnectionLog, source = { muleRepository.scanForAdvertisements() }) { advertisement ->
            val beacon = BeaconScanDecoder.decodeFromAdvertisement(advertisement) ?: return@collectScanResiliently
            handleBeacon(beacon.beaconNumber, beacon.estimatedDistanceMeters)
        }
    }

    private fun handleBeacon(beaconNumber: Int, distanceMeters: Double) {
        // Beacon 000 is the sweep — never counted (TODO.md).
        if (beaconNumber == 0) return
        // Nothing issued for this race yet (progress.json hasn't synced, or this course isn't
        // using Beacons at all) — recording COUNT_SEEN rows against a total of 0 only produced a
        // confusing "0 of 0" with every beacon logged under a null bib, so Count mode is a no-op
        // until there's an actual expectation list to count against.
        if (bibByBeaconNumber.isEmpty()) return
        if (distanceMeters > COUNT_MAX_DISTANCE_METERS) return
        lastDetectedAtMillis[beaconNumber] = System.currentTimeMillis()
        viewModelScope.launch { commitDetection(beaconNumber) }
    }

    private suspend fun commitDetection(beaconNumber: Int) {
        // Already counted, or ejected and not yet explicitly let back in (unejectBeacon) — stays
        // excluded regardless of how many times it's detected; TODO.md: the earlier cooldown-based
        // auto-recount "does not work operationally" and is gone (see this class' own doc). A stale
        // local COUNT_SEEN row from before someone's eject does NOT count as "already counted" —
        // see shouldRecordDetection's own doc for the field incident (bib 801 never re-seen).
        if (!shouldRecordDetection(beaconNumber, seenBeaconNumbers, notYetReseenBeacons, statusByBeacon[beaconNumber])) return
        // See inFlightCommits' own doc — must run before this function's first suspension point
        // below, so it's ordered against any other commitDetection call for this same beacon
        // still queued on this same (Main.immediate) dispatcher, not racing it.
        if (!inFlightCommits.add(beaconNumber)) return
        try {
            val raceId = raceIdFlow.value ?: return
            val bib = progressRepository.getBibForBeacon(raceId, beaconNumber)
            // The seen tally itself is deliberately not computed here from seenBeaconNumbers —
            // see CountModeRepository.recordCount's own doc for why that used to race when two
            // beacons committed close together.
            countModeRepository.recordCount(raceId, beaconNumber, bib, bibByBeaconNumber.size, notYetReseenBeacons = notYetReseenBeacons)
        } finally {
            inFlightCommits.remove(beaconNumber)
        }
    }

    /** "Eject" one seen beacon (TODO.md), or re-eject one already tagged WAS_EJECTED (TODO.md:
     *  the outstanding list's own "was-ejected" tag is itself a re-eject link) — [beaconNumber]
     *  must currently be seen (by this device OR a same-group peer, see [statusByBeacon]/
     *  [peerSeenOriginByBeacon] — TODO.md: "a bib must be ejectable no matter what phone did the
     *  initial detection") or WAS_EJECTED; a no-op otherwise. The UI only ever offers this from
     *  the seen list or a WAS_EJECTED tag, both behind their own confirm dialog. */
    fun ejectBeacon(beaconNumber: Int) {
        val unionSeen = seenBeaconNumbers + peerSeenOriginByBeacon.keys
        if (beaconNumber !in unionSeen && statusByBeacon[beaconNumber] != CountBeaconStatus.WAS_EJECTED) return
        val raceId = raceIdFlow.value ?: return
        viewModelScope.launch {
            countModeRepository.recordEject(
                raceId,
                beaconNumber,
                fallbackBibNumber = bibByBeaconNumber[beaconNumber],
                // Already verified above against the peer-merged union/status, so this device's
                // own lack of a local COUNT_SEEN row for a peer-only beacon is not itself a
                // reason to refuse — see recordEject's own doc.
                allowWithoutLocalRecord = true,
            )
        }
    }

    /** The operator's own "let this one back in" (TODO.md) — [beaconNumber] must currently be
     *  EJECTED (by this device OR a same-group peer — same TODO.md reasoning [ejectBeacon] itself
     *  documents, applied symmetrically to un-eject); a no-op otherwise (the UI only ever offers
     *  this via the outstanding list's own "ejected" link, behind its own confirm dialog). Once
     *  this returns, [beaconNumber] is a normal outstanding beacon again — the next detection
     *  recounts it exactly like one that was never ejected at all; only its WAS_EJECTED tag (see
     *  [CountBeaconStatus]) marks it as having been ejected before, until that happens. */
    fun unejectBeacon(beaconNumber: Int) {
        if (statusByBeacon[beaconNumber] != CountBeaconStatus.EJECTED) return
        val raceId = raceIdFlow.value ?: return
        viewModelScope.launch {
            countModeRepository.recordUneject(
                raceId,
                beaconNumber,
                fallbackBibNumber = bibByBeaconNumber[beaconNumber],
                allowWithoutLocalRecord = true,
            )
        }
    }

    /** "Stop" — see [CountModeUiState.canStopCountMode]'s own doc for why this is gated on the
     *  race's own current mode actually being Count. Writes a COUNT_STOPPED row first when
     *  beacons are still outstanding (see [HistoryAction.COUNT_STOPPED]'s own doc) — nothing to
     *  say if every issued beacon was already seen, since COUNT_COMPLETE already said so. */
    fun stopMode() {
        if (!_uiState.value.canStopCountMode) return
        val raceId = raceIdFlow.value ?: return
        val outstandingCount = _uiState.value.outstanding.size
        viewModelScope.launch {
            if (outstandingCount > 0) {
                countModeRepository.recordStopped(raceId, outstandingCount)
            }
            raceRepository.stopMode(raceId)
        }
    }

    /** "Reset" — TODO.md's own "the count screen needs a reset option, so it can be restarted"
     *  entry. Does what [stopMode] does first (same outstanding-count/gating/COUNT_STOPPED
     *  write), then additionally closes out the current Count segment via
     *  [RaceRepository.closeCurrentSegment] — the same generic, mode-agnostic RESET-row write
     *  every other mode's own Reset button already uses (see [HistoryAction.RESET]'s own doc),
     *  which the web app's own `buildSegmentView()`/`currentSegment()` already treats like any
     *  other Reset with zero server-side changes needed. Unlike [stopMode] alone — which leaves
     *  the segment open, so a beacon already seen still counts as seen if Count is started again
     *  later — this makes [CountModeRepository.observeCounts]/[CountModeRepository.recordCount]
     *  (both already HistoryFold.currentSegmentRows-scoped) see a genuinely empty tally next
     *  time, including every ejected/was-ejected tag (TODO.md: this is also now the one and only
     *  "start the count over" action — a dedicated "Eject All" used to exist alongside it, judged
     *  redundant once Reset already covers that case, and dropped). [CountModeScreen] itself must
     *  exit right after calling this (same as it already does for Stop) — this ViewModel keeps
     *  scanning for as long as it's alive, and would otherwise immediately re-detect and
     *  re-record the very beacons just reset. */
    fun resetCountMode() {
        if (!_uiState.value.canStopCountMode) return
        val raceId = raceIdFlow.value ?: return
        val outstandingCount = _uiState.value.outstanding.size
        viewModelScope.launch {
            if (outstandingCount > 0) {
                countModeRepository.recordStopped(raceId, outstandingCount)
            }
            raceRepository.stopMode(raceId)
            raceRepository.closeCurrentSegment(raceId, HistoryMode.COUNT)
        }
    }

    /** See [init]'s own matching `setActive(true)` doc — releases this device's own peer-sync
     *  pick the moment this screen actually goes away (Home, Back, or Stop all end up here, via
     *  this ViewModel being cleared), rather than leaving a stale confirmed pairing live. */
    override fun onCleared() {
        bleConnectionLog.log("lifecycle", "CountModeViewModel onCleared (instance=${System.identityHashCode(this)})")
        peerSyncEngine.setActive(false)
    }

    companion object {

        // See startDetectionAfterCrowdCheck's own doc. SETTLE is a short, bounded grace window
        // for a scan that simply hasn't found anyone yet (a fresh app launch); PAIRING_TIMEOUT is
        // a much more generous safety net for the "found exactly one, waiting for it to actually
        // confirm" case — several times PeerSyncEngine's own PAIRING_DISCOVERY_INTERVAL (2s), so
        // a normal negotiation always finishes well inside it and this is never the common path.
        private const val PEER_DISCOVERY_SETTLE_MILLIS = 2_000L
        private const val PEER_PAIRING_TIMEOUT_MILLIS = 8_000L

        // Same close-range policy cap BeaconScanEngine uses for its own checkpoint detection
        // (docs/beacon-detection-plan.md: "only close-range beacons should be counted") — start
        // identical, tune against real hardware like every other distance constant here.
        private const val COUNT_MAX_DISTANCE_METERS = 3.0

        // Purely cosmetic (TODO.md's own "highlighted" ask, not a detection/gating concern) — how
        // long since a beacon's last advertisement before it stops counting as "currently
        // visible," and how often that's re-evaluated. Generous relative to DEBOUNCE_GAP_MILLIS so
        // the highlight doesn't flicker off between individual advertisements.
        private const val VISIBLE_WINDOW_MILLIS = 15_000L
        private const val VISIBLE_RECOMPUTE_INTERVAL_MILLIS = 3_000L

        // See checkWalkedAwayFromPen's own doc — "a cooldown period of a few seconds" of total
        // partner-and-beacon silence (not a momentary gap) before isolation is presumed to mean
        // the phone itself has left, not just a transient BLE hiccup. SNOOZE is deliberately
        // longer — how long "Stay" holds off a re-ask, not a detection threshold.
        private const val WALKED_AWAY_QUIET_MILLIS = 8_000L
        private const val WALKED_AWAY_SNOOZE_MILLIS = 20_000L

        // See restoredLastActivityAtMillis's own doc and checkWalkedAwayFromPen's use of this —
        // bounds how old that persisted floor is allowed to be before it's trusted as "still
        // mid-quiet-period from before a crash" rather than just old, unrelated history (e.g. a
        // beacon test from earlier setup, or simply reopening a parked segment later) that
        // happens to already be stale by definition the moment it's read. A real crash/process
        // restart re-launches within seconds, never minutes — generous relative to that, tight
        // relative to "opened this screen again much later."
        private const val RESTORED_ACTIVITY_MAX_AGE_MILLIS = 60_000L

        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val container = appContainer()
                CountModeViewModel(
                    container.muleRepository,
                    container.countModeRepository,
                    container.progressRepository,
                    container.raceRepository,
                    container.settingsRepository,
                    container.peerGroupDetector,
                    container.peerSyncRepository,
                    container.peerSyncEngine,
                    container.bluetoothStateRepository,
                    container.locationStateRepository,
                    container.serverStatusRepository,
                    container.bleConnectionLog,
                )
            }
        }
    }
}
