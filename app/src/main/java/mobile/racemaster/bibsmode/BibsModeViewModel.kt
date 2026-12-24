package mobile.racemaster.bibsmode

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import mobile.racemaster.clocksync.AppClock
import mobile.racemaster.di.appContainer
import mobile.racemaster.di.applicationContext
import mobile.racemaster.entrylog.BIBS_DEFAULT_ACTION_OPTIONS
import mobile.racemaster.entrylog.BIBS_STANDALONE_OPTIONS
import mobile.racemaster.entrylog.BIB_REQUIRED_ACTIONS
import mobile.racemaster.entrylog.EVENT_PICKER_OPTIONS
import mobile.racemaster.entrylog.GO_TARGET_ACTIONS
import mobile.racemaster.entrylog.GoTarget
import mobile.racemaster.entrylog.EntryLogUi
import mobile.racemaster.entrylog.HistoryAction
import mobile.racemaster.entrylog.HistoryLineEntity
import mobile.racemaster.entrylog.HistoryMode
import mobile.racemaster.entrylog.NON_ENTRY_ACTIONS
import mobile.racemaster.entrylog.displayName
import mobile.racemaster.entrylog.lineSyncState
import mobile.racemaster.entrylog.linesWithAnySync
import mobile.racemaster.entrylog.parseGoNote
import mobile.racemaster.mule.ProgressEntry
import mobile.racemaster.mule.toHistoryAction
import mobile.racemaster.beacons.BeaconScanDecoder
import mobile.racemaster.beacons.DetectionTuning
import mobile.racemaster.mule.MuleRepository
import mobile.racemaster.mule.collectScanResiliently
import mobile.racemaster.peersync.CrowdCheckOutcome
import mobile.racemaster.peersync.PeerGroupDetector
import mobile.racemaster.peersync.PeerSeenRecordEntity
import mobile.racemaster.peersync.awaitCrowdCheck
import mobile.racemaster.peersync.foldPeerRows
import mobile.racemaster.peersync.PeerSyncEngine
import mobile.racemaster.peersync.PeerSyncRepository
import mobile.racemaster.platformstatus.BleConnectionLog
import mobile.racemaster.platformstatus.BluetoothStateRepository
import mobile.racemaster.platformstatus.BtPollingStatus
import mobile.racemaster.platformstatus.LocationStateRepository
import mobile.racemaster.progress.ProgressRepository
import mobile.racemaster.race.RaceEntity
import mobile.racemaster.race.RaceRepository
import mobile.racemaster.race.hasRealEntries
import mobile.racemaster.race.isBibsActionAllowedAtLocation
import mobile.racemaster.race.isRaceActive
import mobile.racemaster.serverstatus.ServerStatus
import mobile.racemaster.serverstatus.ServerStatusRepository
import mobile.racemaster.serverstatus.ServerStatusState
import mobile.racemaster.settings.AppMode
import mobile.racemaster.settings.BibVoice
import mobile.racemaster.settings.DEFAULT_BIB_SPEECH_VOICE
import mobile.racemaster.settings.SettingsRepository
import mobile.racemaster.uikit.btPollingStatusFlow
import mobile.racemaster.uikit.deviceNameFlow
import mobile.racemaster.util.Beeper

// A plain union of this device's own entries (originDeviceId null) and a same-group peer's
// reported rows — just enough shape for BibValidation.findCanonicalDuplicates' generic core to
// walk across both at once, using the design doc's own Phase 5 "(originDeviceId?, lineNumber)"
// composite key so two different devices' row 1 never collide (a peer's own lineNumber is only
// unique within its own sequence — see HistoryLineEntity.lineNumber's own doc).
private data class UnionBibEntry(
    val originDeviceId: String?,
    val originDeviceName: String?,
    val lineNumber: Long,
    val bibNumber: Int?,
    val action: HistoryAction,
    val rssi: Int?,
    val timestampMillis: Long,
)

private data class RaceContext(
    val race: RaceEntity?,
    val entries: List<HistoryLineEntity>,
    val unsyncedCount: Int,
    val lastSyncedAtMillis: Long?,
    val linesWithAnySync: Set<Long>,
    val serverStatus: ServerStatusState,
    // This race's own shared progress records (bib/CP allocations from every contributing
    // phone, via server and/or BT mule — see ProgressRepository's own doc) — phase 4's data
    // source for the expected/outstanding/unexpected-bib computations below, replacing the old
    // configured-range model. Empty (not null) when nothing's been received yet for this race,
    // so downstream expectation functions' own "nothing to judge by" defaults apply uniformly.
    val progressEntries: List<ProgressEntry>,
    // See BibsModeUiState.otherOpenLocations' own doc.
    val openLocations: List<String>,
)

data class BibsModeUiState(
    val raceId: Long? = null,
    val raceLabel: String = "",
    val raceLocation: String = "",
    // Whether Bibs Mode has been started for the CURRENT segment specifically — false for a
    // fresh race, a race just switched into from a different mode, or a segment just Reset, in
    // which case the screen shows a Start button instead of the entry keypad/list (see
    // BibsModeScreen). Derived from whether `entries` (this segment's own rows) already contains
    // a Clock marker — NOT from RaceEntity.bibsModeStartedAtMillis, which is race-wide and so
    // goes stale the moment more than one segment can be open at once (see
    // RaceRepository.observeOpenLocations' own doc): resuming an already-started OTHER segment
    // via "Also open" must show the keypad immediately, not a stale Start button that would
    // insert a second, redundant Clock row into a segment that already has one; conversely
    // Relocating to a genuinely new segment must never inherit "started" from whichever segment
    // happened to set that race-wide field last.
    //
    // A genuine Relocate (as opposed to the race's first-ever Bibs setup) never actually shows
    // this false for long — see the init block's own auto-start doc (TODO.md's "Bugs": relocating
    // mid-race used to show "START @cp2" before the keypad; it should go straight in) — this
    // field itself is unchanged, the Clock row for a relocated segment is now just written
    // automatically instead of waiting on a manual Start tap.
    val started: Boolean = false,
    val currentDigits: String = "",
    // Which options the Event button's picker should offer — EVENT_PICKER_OPTIONS while there's
    // a just-auto-saved entry to retag, BIBS_STANDALONE_OPTIONS otherwise (see
    // BibsModeViewModel.onEventTypeSelected's own doc) — then further narrowed to whatever
    // isBibsActionAllowedAtLocation permits at the race's current location (e.g. Pass/Retire/
    // Ignore only at a CP).
    val eventOptions: List<HistoryAction> = EVENT_PICKER_OPTIONS,
    // Which HistoryAction a bib's 3rd digit currently auto-saves as (see
    // BibsModeViewModel.onDigit's own doc) — drives BibsModeScreen's DefaultBibsActionSelector,
    // operator-settable there with a single tap.
    val defaultBibsAction: HistoryAction = HistoryAction.FINISH,
    // Which buttons DefaultBibsActionSelector should actually render — BIBS_DEFAULT_ACTION_OPTIONS
    // narrowed by isBibsActionAllowedAtLocation for the race's current location: just [PASS] at a
    // CP or at Start, [START, FINISH] (no Pass) at Finish.
    val defaultActionOptions: List<HistoryAction> = BIBS_DEFAULT_ACTION_OPTIONS,
    val nextSplitNumber: Int = 1,
    val dupCount: Int = 0,
    val entries: List<EntryLogUi> = emptyList(),
    // [entries] (this phone's own, which every decision above reads) with the paired phone's entries interleaved by time, each tagged
    // with its origin and read-only — what the list shows (see peerEntries). Equal to [entries] when no peer has anything here.
    val displayEntries: List<EntryLogUi> = emptyList(),
    // What "N bibs so far" counts: this phone's entries plus the paired phone's (see combinedEntryCount).
    val entryCount: Int = 0,
    val canUndo: Boolean = false,
    val raceInProgress: Boolean = false,
    val unsyncedCount: Int = 0,
    val lastSyncedAtMillis: Long? = null,
    // Phase 4: derived from this race's own shared progress records for this device's own
    // location (see data/repository/BibValidation.kt's expectedBibsAtLocation/outstandingAtLocation),
    // not a configured range. expectedCount is 0 when there's nothing to judge by yet (no
    // progress data received) — see BibsModeScreen for how that's treated as "hide this line"
    // rather than "zero expected".
    val expectedCount: Int = 0,
    val outstandingCount: Int = 0,
    // Only populated (and only meaningful) once few enough are left that listing them is
    // more useful than just the count — see BibsModeScreen.
    val outstandingBibs: List<Int> = emptyList(),
    // Distinct bib numbers involved in a duplicate log — empty (and hidden) when there are none.
    val duplicateBibNumbers: List<Int> = emptyList(),
    // Distinct bib numbers this device has recorded that aren't in the expected set for its own
    // location at all — flagged, never blocked (TODO.md's phase 4). Empty when there's nothing
    // to judge by yet, same as expectedCount/outstandingBibs.
    val unexpectedBibNumbers: List<Int> = emptyList(),
    // Shown as another header line (see ui/components/ServerStatusLine.kt) — server
    // connectivity matters here just as much as in Mule Mode, since this device pushes its
    // own recorded data to the server on the same schedule regardless of mode.
    val serverStatus: ServerStatusState = ServerStatusState(ServerStatus.UNKNOWN, null),
    // Every OTHER location Bibs Mode still has an un-Reset segment at (see
    // RaceRepository.observeOpenLocations' own doc) — resetting only ever closes the CURRENT
    // one, so this is what lets the operator see, and jump straight back to, one left behind by
    // an earlier Relocate rather than hunting for its exact name via Relocate's own history
    // dropdown.
    val otherOpenLocations: List<String> = emptyList(),
    // Beacon timing at the Start line (TODO.md: "when using beacon timing ... that bibs beacon must be present"): true only when
    // the race's timing method is Beacons and this phone is at Start. [nearbyUnstarted] is column 2 of the list: beacons in
    // range whose runner has not started yet, nearest first.
    val beaconTiming: Boolean = false,
    val nearbyUnstarted: List<NearbyStartUi> = emptyList(),
    // The entry GO would act on (see [BibsModeViewModel.onGo]): this phone's own newest entry when it is a start or a start-type
    // marker that GO has not already been pressed for — never the paired phone's reflected entries. Null disables GO. [goVisible] is true at the Start location only.
    val goTarget: GoTargetUi? = null,
    val goVisible: Boolean = false,
)

/** The entry GO acts on, always this phone's own. [target] names it across its edit echoes (this phone and its root line), so GO is
 *  spent once per entry even after the re-stamp (or a retag) gives it a new row; [id] is the row to re-stamp. */
data class GoTargetUi(val id: Long, val target: GoTarget)

@OptIn(ExperimentalCoroutinesApi::class)
class BibsModeViewModel(
    private val bibsModeRepository: BibsModeRepository,
    private val raceRepository: RaceRepository,
    private val settingsRepository: SettingsRepository,
    private val serverStatusRepository: ServerStatusRepository,
    private val progressRepository: ProgressRepository,
    private val muleRepository: MuleRepository,
    bluetoothStateRepository: BluetoothStateRepository,
    locationStateRepository: LocationStateRepository,
    private val beeper: Beeper,
    private val bibSpeaker: BibSpeaker,
    private val peerGroupDetector: PeerGroupDetector,
    private val peerSyncRepository: PeerSyncRepository,
    private val peerSyncEngine: PeerSyncEngine,
    private val bleConnectionLog: BleConnectionLog,
) : ViewModel() {

    private val raceIdFlow: StateFlow<Long?> = settingsRepository.activeRaceId
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    // Eagerly, not WhileSubscribed(5_000), like raceIdFlow above — onDigit needs to read the
    // current default synchronously via .value the instant it's called, which can happen before
    // a screen-driven WhileSubscribed collector would have started.
    private val defaultBibsActionFlow: StateFlow<HistoryAction> = settingsRepository.bibsAutoSaveAction
        .stateIn(viewModelScope, SharingStarted.Eagerly, HistoryAction.FINISH)

    // Same eager reasoning as defaultBibsActionFlow above — onDigit needs both synchronously via
    // .value the instant a 3rd digit commits.
    private val speakBibsAloudFlow: StateFlow<Boolean> = settingsRepository.speakBibsAloud
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val bibSpeechVoiceFlow: StateFlow<BibVoice> = settingsRepository.bibSpeechVoice
        .stateIn(viewModelScope, SharingStarted.Eagerly, DEFAULT_BIB_SPEECH_VOICE)

    val deviceName: StateFlow<String?> = deviceNameFlow(settingsRepository)

    val btPollingStatus: StateFlow<BtPollingStatus> = btPollingStatusFlow(bluetoothStateRepository, locationStateRepository, settingsRepository)

    // Same-group peers currently nearby over BLE — see CountModeViewModel's own identical field
    // for why this just exposes PeerSyncEngine's already-live StateFlow directly.
    val nearbyPeerNames: StateFlow<List<String>> = peerSyncEngine.nearbyPeerNames

    // See CountModeViewModel's own identical fields.
    val selectedPeerNames: StateFlow<List<String>> = peerSyncEngine.selectedPeerNames
    val peerChoices: StateFlow<List<PeerSyncEngine.SelectablePeer>> = peerSyncEngine.peerChoices

    // See CountModeViewModel's own identical field.
    val excludedNotice: StateFlow<PeerSyncEngine.ExcludedNotice?> = peerSyncEngine.excludedNotice

    // TODO.md: "any phone starting in any mode must first determine it has no nearby peers before beginning to perform its
    // function". At Start and Finish (where two phones pair, one either side of the line) this runs once on entering the
    // screen, the same wait Count Mode does before scanning (see awaitCrowdCheck): if two or more phones are already here and
    // nothing resolves, the names land in [tooCrowdedPeerNames] and the screen tells the operator to free one up and retry.
    // [crowdCheckPending] holds the START button off while the answer is still being worked out. The race stays resumable —
    // nothing is written or stopped.
    private val tooCrowdedPeerNamesFlow = MutableStateFlow<List<String>?>(null)
    val tooCrowdedPeerNames: StateFlow<List<String>?> = tooCrowdedPeerNamesFlow.asStateFlow()
    private val crowdCheckPendingFlow = MutableStateFlow(true)
    val crowdCheckPending: StateFlow<Boolean> = crowdCheckPendingFlow.asStateFlow()

    private suspend fun runCrowdCheck() {
        try {
            val raceId = withTimeoutOrNull(RACE_RESOLVE_TIMEOUT_MILLIS) { raceIdFlow.filterNotNull().first() } ?: return
            val location = raceRepository.observeRace(raceId).first()?.location.orEmpty()
            if (!location.equals("Start", ignoreCase = true) && !location.equals("Finish", ignoreCase = true)) return
            when (val outcome = peerSyncEngine.awaitCrowdCheck()) {
                is CrowdCheckOutcome.TooCrowded -> tooCrowdedPeerNamesFlow.value = outcome.otherPeerNames
                CrowdCheckOutcome.Excluded, CrowdCheckOutcome.Proceed -> Unit
            }
        } finally {
            crowdCheckPendingFlow.value = false
        }
    }

    fun setPeerSelected(shortDeviceId: Long, selected: Boolean) {
        peerSyncEngine.setPeerSelected(shortDeviceId, selected)
    }

    private val digitsFlow = MutableStateFlow("")
    // True whenever the digits currently on screen are already committed (either just
    // auto-saved, or redisplayed by undoLast) rather than mid-entry — the next onDigit call
    // clears them first instead of appending. Kept separate from canRetagFlow below: an
    // undo-repopulated bib is frozen for display purposes but isn't a live entry Event can
    // retag.
    private val digitsFrozenFlow = MutableStateFlow(false)
    // True only immediately after this device's own auto-save (never after undoLast) — gates
    // whether the Event button's selection retags that just-saved entry or logs a fresh
    // standalone one (see onEventTypeSelected).
    private val canRetagFlow = MutableStateFlow(false)

    init {
        // TODO.md "one of the pair exiting the count mode screen must implicitly un-pair
        // itself" — the identical gap exists here too (PeerSyncEngine is a process-lifetime
        // engine, independent of this screen, shared with Count Mode's own fix for the same
        // issue); see onCleared's own matching setActive(false) and PeerSyncEngine.setActive's
        // own doc.
        bleConnectionLog.log("lifecycle", "BibsModeViewModel init (instance=${System.identityHashCode(this)})")
        peerSyncEngine.setActive(true)
        viewModelScope.launch { runCrowdCheck() }
        // Hydrate the above three from whatever is actually on top of this race's history the
        // moment it's selected — not just what THIS ViewModel instance has personally
        // auto-saved. Without this, they default to blank/false on every fresh ViewModel (a
        // screen navigation away and back, the app backgrounded and killed under memory
        // pressure, a plain restart), even though the operator can still see a real entry
        // sitting on top of the list — e.g. a Retire from a prior session — and has no way to
        // tell Event "fix that one" once eventOptions has silently fallen back to
        // BIBS_STANDALONE_OPTIONS (which excludes Finish/Start/Retire, since none of them mean
        // anything without a live bib to retag). Runs once per race selection AND once again
        // every time this race's own location changes (a Relocate) — never on every entries
        // update, so it can't clobber the operator's own later typing, undo, or retag calls, but
        // a Relocate always moves this device onto a different (often empty) segment, so the
        // field needs to catch up to whatever — if anything — is already on top of THAT segment,
        // rather than keep showing a bib left over from the one just left.
        viewModelScope.launch {
            raceIdFlow.filterNotNull().flatMapLatest { raceId ->
                raceRepository.observeRace(raceId).map { it?.location }.distinctUntilChanged()
                    .map { raceId }
            }.collectLatest { raceId ->
                val entries = bibsModeRepository.observeCurrentSegmentEntries(raceId).first()
                // A fresh segment opened by its own LOCATION row (so NOT one a Reset just
                // emptied out — that leaves no LOCATION row in the current segment at all, see
                // HistoryFold's own doc), with no Clock marker of its own yet, on a race whose
                // Bibs mode has been visited more than this once ever (so NOT the race's first-
                // ever Bibs setup, which must still show the manual Start button) — i.e. a
                // genuine Relocate (or a later mode-switch back into Bibs). TODO.md's "Bugs":
                // relocating mid-race used to show "START @cp2" before the keypad, when beacons
                // already visible there were correctly being announced in the background; the
                // Start screen itself was the only thing wrong. Auto-writes the real Clock
                // marker the operator would otherwise have to tap Start for, same effect as
                // startBibsMode() below, just triggered automatically instead of manually — it's
                // still a real logged row, not a UI-only fake "already started".
                if (entries.any { it.action == HistoryAction.LOCATION } &&
                    entries.none { it.action == HistoryAction.CLOCK } &&
                    bibsModeRepository.observeHasMultipleVisitsEver(raceId).first()
                ) {
                    bibsModeRepository.startBibsMode(raceId)
                }
                val topEntry = entries.firstOrNull()
                digitsFlow.value = topEntry?.bibNumber?.let { it.toString().padStart(MAX_BIB_DIGITS, '0') }.orEmpty()
                digitsFrozenFlow.value = topEntry?.bibNumber != null
                canRetagFlow.value = topEntry?.bibNumber != null
            }
        }
    }

    private val raceAndEntriesFlow = raceIdFlow.flatMapLatest { raceId ->
        if (raceId == null) {
            flowOf(RaceContext(null, emptyList(), 0, null, emptySet(), ServerStatusState(ServerStatus.UNKNOWN, null), emptyList(), emptyList()))
        } else {
            combine(
                raceRepository.observeRace(raceId),
                bibsModeRepository.observeCurrentSegmentEntries(raceId),
                bibsModeRepository.observeUnsyncedCount(raceId),
                // Triple-packed rather than added as the combine's own 6th/7th argument —
                // kotlinx coroutines' typed combine() overloads only go up to 5, and this stays
                // a plain, directly-typed lambda without needing MuleModeViewModel's own
                // Array<*>-based vararg + @Suppress("UNCHECKED_CAST") approach.
                combine(
                    bibsModeRepository.observeLastSyncedAtMillis(raceId),
                    serverStatusRepository.state,
                    progressRepository.observeEntries(raceId),
                ) { lastSyncedAtMillis, serverStatus, progress -> Triple(lastSyncedAtMillis, serverStatus, progress) },
                combine(
                    raceRepository.observeLineSyncs(raceId),
                    raceRepository.observeOpenLocations(raceId, HistoryMode.BIBS),
                ) { lineSyncs, openLocations -> lineSyncs to openLocations },
            ) { race, entries, unsyncedCount, (lastSyncedAtMillis, serverStatus, progress), (lineSyncs, openLocations) ->
                val progressEntries = progress
                RaceContext(race, entries, unsyncedCount, lastSyncedAtMillis, linesWithAnySync(lineSyncs), serverStatus, progressEntries, openLocations)
            }
        }
    }

    // Same-mode peer-sync feature, Phase 4 — see CountModeViewModel.peerSeenBeaconsFlow's own
    // doc for the general shape; every bib a same-group Bibs/Finish peer has reported, mapped to
    // its most recent reporting peer. Unlike Count's own full union (there's no equivalent
    // "unexpected location" concept to piggyback on there), this feeds a per-entry warning via
    // the existing unexpectedBibWarning slot below rather than a separate visible list — see the
    // design doc's own "Merge into local state" section for why Bibs/Finish's own convergence
    // need is answered by a plain duplicate-recording warning, not a full peer-rows view.
    private val peerGroupKeyFlow: Flow<String?> = raceIdFlow.flatMapLatest { raceId ->
        if (raceId == null) {
            flowOf(null)
        } else {
            raceRepository.observeRace(raceId)
                .map { race -> race?.let { peerGroupDetector.ownGroupKey(it.label, it.location, HistoryMode.BIBS) } }
                .distinctUntilChanged()
        }
    }

    private val peerSeenBibsFlow: Flow<Map<Int, String>> = peerGroupKeyFlow.flatMapLatest { groupKey ->
        if (groupKey == null) flowOf(emptyMap()) else peerSyncRepository.observeLatestOriginByBib(groupKey, HistoryMode.BIBS)
    }

    // Phase 5 (Dedup/canonicalization): the same group's rows — folded (see foldPeerRows) so a peer's retag, re-stamp or undo
    // replaces the entry it edits instead of counting as a second one —  alongside peerSeenBibsFlow's
    // own collapsed-to-latest-origin view — findCanonicalDuplicates below needs every row, not
    // just the most recent one per bib, to tell a genuine same-slot conflict (two Finishes for
    // bib 42) apart from an unrelated mention (a Start and a Finish legitimately coexisting).
    private val peerGroupRowsFlow: Flow<List<PeerSeenRecordEntity>> = peerGroupKeyFlow.flatMapLatest { groupKey ->
        if (groupKey == null) flowOf(emptyList()) else peerSyncRepository.observeGroup(groupKey, HistoryMode.BIBS).map { foldPeerRows(it) }
    }

    // Packed into one Pair rather than added as the outer combine's own 6th argument — see
    // raceAndEntriesFlow's own Triple/Pair-packing doc above for why (combine()'s typed overloads
    // only go up to 5).
    private val peerSyncFlow: Flow<Pair<Map<Int, String>, List<PeerSeenRecordEntity>>> =
        combine(peerSeenBibsFlow, peerGroupRowsFlow) { peerSeenBibs, peerGroupRows -> peerSeenBibs to peerGroupRows }

    // True while beacon timing applies to this screen: the race's timing method is Beacons and it is at Start. Eagerly, with a
    // .value read in onDigit, like the flows above.
    private val beaconTimingActive: StateFlow<Boolean> = raceIdFlow.flatMapLatest { raceId ->
        if (raceId == null) {
            flowOf(false)
        } else {
            combine(progressRepository.observeTimingMethod(raceId), raceRepository.observeRace(raceId).map { it?.location }) { timing, location ->
                usesBeaconTiming(timing) && location.equals("Start", ignoreCase = true)
            }.distinctUntilChanged()
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    // bib -> issued beacon, from the race's progress (the web app pairs them at registration).
    private val beaconByBib: StateFlow<Map<Int, Int>> = raceIdFlow.flatMapLatest { raceId ->
        if (raceId == null) flowOf(emptyMap()) else progressRepository.observeIssuedBeacons(raceId).map { issued ->
            issued.mapNotNull { entry -> entry.beaconNumber?.takeIf { it != SWEEP_BEACON_NUMBER }?.let { entry.bibNumber to it } }.toMap()
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    private val startBeaconTracker = StartBeaconTracker(BibsModeTuning.START_BEACON_STALE_AFTER_MILLIS)
    private val nearbyBeaconsFlow = MutableStateFlow<List<NearbyBeacon>>(emptyList())

    // A start refused because its beacon is not in range — see [onDigit] and [startAnyway].
    private val startRefusalFlow = MutableStateFlow<StartRefusalUi?>(null)
    val startRefusal: StateFlow<StartRefusalUi?> = startRefusalFlow.asStateFlow()

    private val startBeaconFlow: Flow<Pair<Boolean, List<NearbyBeacon>>> =
        combine(beaconTimingActive, nearbyBeaconsFlow) { active, nearby -> active to nearby }

    // This phone's id and the entries it has pressed GO for (its GO rows). The paired phone's come in with its rows (peerGroupRows).
    // GO acts once per entry: a GO row names it, so a key bounce or a second press cannot move a time that was just fixed. A new
    // entry (or an undo exposing an older one) is not named, so GO is armed for it.
    private val goStateFlow: Flow<Pair<String, Set<GoTarget>>> = combine(
        flow { emit(settingsRepository.getOrCreateDeviceId()) },
        raceIdFlow.flatMapLatest { raceId -> if (raceId == null) flowOf(emptySet()) else bibsModeRepository.observeGoTargets(raceId) },
    ) { ownDeviceId, ownGoTargets -> ownDeviceId to ownGoTargets }

    // The entry the last GO press acted on, so a second press before its GO row has come back through the database is ignored.
    private var lastGoPressed: GoTarget? = null

    // Started here, below the properties it reads, and not in the main init block above: a property declared after an init block
    // is still null while that block runs, and the watch reads [beaconTimingActive] the moment it starts (it crashed the screen).
    init {
        viewModelScope.launch { runStartBeaconWatch() }
    }
    val uiState: StateFlow<BibsModeUiState> = combine(
        raceAndEntriesFlow,
        digitsFlow,
        canRetagFlow,
        defaultBibsActionFlow,
        combine(peerSyncFlow, startBeaconFlow, goStateFlow) { peerSync, startBeacon, goState -> Triple(peerSync, startBeacon, goState) },
    ) { context, digits, canRetag, defaultBibsAction, (peerSync, startBeacon, goState) ->
        val (peerSeenBibs, peerGroupRows) = peerSync
        val (beaconTiming, nearbyBeacons) = startBeacon
        val (race, entries, unsyncedCount, lastSyncedAtMillis, linesWithAnySync, serverStatus, progressEntries, openLocations) = context
        val dupRefs = findDuplicateSplitRefs(entries)
        val raceLocation = race?.location.orEmpty()
        val expectedBibs = expectedBibsAtLocation(progressEntries, raceLocation)
        val (ownDeviceId, ownGoTargets) = goState
        val showGo = race?.location.orEmpty().equals("Start", ignoreCase = true)
        // Every entry GO has been pressed for, by this phone or by its pair (whose GO rows arrive with its other rows).
        val goTargets = ownGoTargets + peerGroupRows.filter { it.toHistoryAction() == HistoryAction.GO }.mapNotNull { parseGoNote(it.note) }
        val peerShown = peerEntries(peerGroupRows, goTargets, showGo)
        val outstanding = outstandingAtLocation(
            entries, progressEntries, raceLocation,
            peerAccountedFor = peerAccountedForBibs(peerShown.map { it.uiRow.bibNumber to it.uiRow.type }),
        )
        // Phase 5: cross-device duplicate detection over the local+peer union — see
        // UnionBibEntry's own doc for the composite key, and BibValidation.findCanonicalDuplicates
        // for the rule this mirrors from findDuplicateSplitRefs above (unchanged, local-only,
        // still what dupSplitRefs/dupCount/duplicateBibNumbers below report).
        val unionEntries = entries.map {
            UnionBibEntry(null, null, it.lineNumber, it.bibNumber, it.action, extractRssi(it.note), it.timestampMillis)
        } + peerGroupRows.map {
            UnionBibEntry(it.originDeviceId, it.originDeviceName, it.lineNumber, it.bibNumber, it.toHistoryAction(), extractRssi(it.note), it.timestampMillis)
        }
        val canonicalDuplicates = findCanonicalDuplicates(
            unionEntries,
            keyOf = { it.originDeviceId to it.lineNumber },
            bibNumberOf = { it.bibNumber },
            actionOf = { it.action },
            comparator = strongestSignalFirst(rssiOf = { it.rssi }, timestampOf = { it.timestampMillis }),
        )
        // This phone's own rows for the list, each with its time (see mergeNewestFirst).
        // LOCATION rows are deliberately left out of the rendered list — the race's own
        // current location is already echoed on its own line in EntryModeHeaderInfo right
        // above, so listing it again here too was just confusing noise. Still fully present
        // in (and undoable via) the underlying `entries` list this is filtered from —
        // eventOptions/dupCount/canUndo above are all computed from that unfiltered list,
        // not this one, so undoing a relocate the operator can't see listed still works
        // exactly as before.
        val ownRows = entries.filterNot { it.action == HistoryAction.LOCATION }.map {
            val duplicate = canonicalDuplicates[null to it.lineNumber]
            val peerConflicts = duplicate?.othersInGroup.orEmpty().filter { other -> other.originDeviceId != null }
            // Only a genuine same-slot conflict (two Starts, or two crossings, for this bib —
            // see findCanonicalDuplicates' own rule) gets this specific message; a duplicate
            // that's entirely local (every other entry in the group also has originDeviceId
            // null) is already covered by dupSplitRefs below, so this stays null for it.
            val crossDeviceDuplicateWarning = if (peerConflicts.isEmpty()) {
                null
            } else if (duplicate!!.canonical.originDeviceId == null && duplicate.canonical.lineNumber == it.lineNumber) {
                "duplicate ${it.action.displayName()} — also recorded by " +
                    peerConflicts.joinToString { conflict -> conflict.originDeviceName.orEmpty() } + "; this one is canonical"
            } else {
                "duplicate ${it.action.displayName()} — superseded by ${duplicate.canonical.originDeviceName}'s record"
            }
            EntryLogUi(
                id = it.id,
                bibNumber = it.bibNumber,
                splitNumber = it.splitNumber,
                type = it.action,
                note = it.note,
                dupSplitRefs = dupRefs[it.id].orEmpty(),
                syncState = lineSyncState(it.syncedAtMillis, it.lineNumber in linesWithAnySync),
                go = goStateOf(it.action, GoTarget(ownDeviceId, it.refLineNumber ?: it.lineNumber), goTargets, showGo),
                // "Not expected at this location" takes priority when it applies — the
                // established warning an operator already knows this slot can show. Next, a
                // genuine cross-device duplicate (Phase 5) — more specific and more actionable
                // than the plain "also recorded by" mention below it falls back to, which
                // still covers a peer merely mentioning this bib without an actual slot
                // conflict (e.g. a peer's Start alongside this device's own Finish — legitimate,
                // not a duplicate at all). Always warn, never block — same posture
                // unexpectedBibWarning's own doc describes.
                expectationWarning = unexpectedBibWarning(it.bibNumber, expectedBibs)
                    ?: crossDeviceDuplicateWarning
                    ?: it.bibNumber?.let { bib -> peerSeenBibs[bib]?.let { origin -> "also recorded by $origin" } },
            ) to it.timestampMillis
        }
        BibsModeUiState(
            raceId = race?.id,
            raceLabel = race?.label.orEmpty(),
            raceLocation = race?.location.orEmpty(),
            started = entries.any { it.action == HistoryAction.CLOCK },
            currentDigits = digits,
            // Bib-required types (Finish/Start/Retire) only ever make sense against a real bib,
            // so they're withheld even while canRetag is otherwise true if the top entry itself
            // has none — a bib-less marker (Seniors/Juniors/...) can still be sitting on top
            // after undoLast exposes one, or after canRetag defaults false on a fresh ViewModel
            // (see this class's own init doc), with nothing here Event could retag into one of
            // them. Undo last is the only way back from there: it removes the marker outright
            // and exposes whatever bib-carrying entry was under it.
            eventOptions = (if (canRetag && entries.firstOrNull { it.action != HistoryAction.LOCATION }?.bibNumber != null) EVENT_PICKER_OPTIONS else BIBS_STANDALONE_OPTIONS)
                .filter { isBibsActionAllowedAtLocation(it, raceLocation) },
            defaultBibsAction = defaultBibsAction,
            defaultActionOptions = BIBS_DEFAULT_ACTION_OPTIONS.filter { isBibsActionAllowedAtLocation(it, raceLocation) },
            goVisible = showGo,
            // This phone's own entries and its own GO rows only: the paired phone's reflected starts (and its GO rows, which name its own
            // device id) can neither retarget nor spend this phone's GO.
            goTarget = ownGoCandidate(entries.firstOrNull { it.action != HistoryAction.LOCATION }, ownDeviceId, ownGoTargets),
            beaconTiming = beaconTiming,
            nearbyUnstarted = if (beaconTiming) {
                // Started = this phone's own visible Starts plus the paired phone's (folded) ones.
                val startedBibs = entries.filter { it.action == HistoryAction.START }.mapNotNull { it.bibNumber }.toSet() +
                    peerGroupRows.filter { it.toHistoryAction() == HistoryAction.START }.mapNotNull { it.bibNumber }
                nearbyUnstarted(
                    nearbyBeacons,
                    progressEntries.mapNotNull { e -> e.beaconNumber?.takeIf { it != SWEEP_BEACON_NUMBER }?.let { it to e.bibNumber } }.toMap(),
                    startedBibs,
                )
            } else {
                emptyList()
            },
            nextSplitNumber = race?.bibsModeNextSplit ?: 1,
            dupCount = countDuplicateExtras(entries),
            entries = ownRows.map { it.first },
            displayEntries = mergeNewestFirst(ownRows, peerShown),
            entryCount = combinedEntryCount(ownRows.map { it.first }, peerShown) { it !in NON_ENTRY_ACTIONS },
            canUndo = entries.hasRealEntries(),
            raceInProgress = isRaceActive(race?.timeModeStartedAtMillis, race?.bibsModeStartedAtMillis, race?.mode, race?.location),
            unsyncedCount = unsyncedCount,
            lastSyncedAtMillis = lastSyncedAtMillis,
            expectedCount = expectedBibs.size,
            outstandingCount = outstanding.size,
            outstandingBibs = outstanding,
            duplicateBibNumbers = duplicateBibNumbers(entries),
            unexpectedBibNumbers = unexpectedBibNumbers(entries, progressEntries, raceLocation),
            serverStatus = serverStatus,
            otherOpenLocations = openLocations.filterNot { it == raceLocation },
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), BibsModeUiState())

    // A device now records against exactly one race for its whole lifetime (see TODO.md's
    // phase 1 — the course concept is gone), so Start no longer needs to resolve WHICH row to
    // record into — it's always this device's own active race. Guarded against uiState's own
    // derived `started` (this current segment's own rows), not RaceEntity.bibsModeStartedAtMillis
    // (see BibsModeUiState.started's own doc for why that field alone is unsafe here: it's
    // race-wide, so a segment resumed via "Also open" while a DIFFERENT segment happens to still
    // hold a truthy value there would otherwise skip writing this segment's own Clock row
    // entirely). Effectively unreachable through the main button in normal use (the button itself
    // only shows once uiState.started is false) — kept as a backstop since Race History's own
    // "Resume" action (RaceRepository.switchActiveRace) could in principle still land here before
    // this screen's own reactive state has caught up.
    fun startBibsMode() {
        val raceId = raceIdFlow.value ?: return
        if (uiState.value.started) return
        // Not while the crowd check is still running, or after it found the place already taken.
        if (crowdCheckPendingFlow.value || tooCrowdedPeerNamesFlow.value != null || excludedNotice.value != null) return
        viewModelScope.launch { bibsModeRepository.startBibsMode(raceId) }
    }

    // Jumps directly to a DIFFERENT location this mode still has an un-Reset segment at (see
    // RaceRepository.observeOpenLocations/BibsModeUiState.otherOpenLocations' own docs) — reuses
    // recordModeStart's own resume-on-relocate-back behavior, exactly what Relocate's own
    // location field already triggers for a same-mode move, rather than a second code path.
    fun goToLocation(location: String) {
        val raceId = raceIdFlow.value ?: return
        viewModelScope.launch { raceRepository.recordModeStart(raceId, AppMode.BIBS, location) }
    }

    // A fresh digit always starts a new entry — if the digits on screen are a frozen (already
    // committed, or undo-repopulated) value, clear them first rather than appending onto a
    // number that's already 3 digits long. Reaching the 3rd digit immediately auto-saves it as
    // whichever action defaultBibsActionFlow currently holds (FINISH unless the operator has
    // picked Start via BibsModeScreen's DefaultBibsActionSelector — see this file's own doc /
    // TODO.md's "Re-jig bibs mode" for why FINISH is the default): the vast majority of entries
    // are ordinary finishes, and a wrong guess is one Event tap away from being corrected via
    // onEventTypeSelected rather than costing an extra keystroke on every single entry.
    fun onDigit(digit: Int) {
        if (digitsFrozenFlow.value) {
            digitsFlow.value = ""
            digitsFrozenFlow.value = false
            canRetagFlow.value = false
        }
        if (digitsFlow.value.length >= MAX_BIB_DIGITS) return
        digitsFlow.value += digit.toString()
        if (digitsFlow.value.length == MAX_BIB_DIGITS) {
            val raceId = raceIdFlow.value ?: return
            val typedDigits = digitsFlow.value
            val bib = typedDigits.toIntOrNull() ?: return
            viewModelScope.launch {
                val action = defaultBibsActionFlow.value
                // Beacon timing at Start: the bib's own beacon must be in range, else the start is held back for the operator
                // to cancel or deliberately override (see startAnyway).
                if (action == HistoryAction.START && beaconTimingActive.value) {
                    val nearby = startBeaconTracker.snapshot(AppClock.nowMillis(), DetectionTuning.MAX_DETECTION_DISTANCE_METERS)
                    val refusedBeacon = when (val check = checkStart(bib, beaconByBib.value, nearby)) {
                        StartCheck.Present -> null
                        is StartCheck.Absent -> check.beaconNumber
                        StartCheck.NoBeaconIssued -> NO_BEACON_ISSUED
                    }
                    if (refusedBeacon != null) {
                        digitsFrozenFlow.value = true
                        canRetagFlow.value = false
                        startRefusalFlow.value = StartRefusalUi(bib, refusedBeacon.takeIf { it != NO_BEACON_ISSUED })
                        return@launch
                    }
                }
                saveTypedBib(raceId, action, bib, typedDigits, note = null)
            }
        }
    }

    // Everything that follows a bib being committed: freeze the digits, make the entry retaggable, and confirm by voice or beep.
    private suspend fun saveTypedBib(raceId: Long, action: HistoryAction, bib: Int, typedDigits: String, note: String?) {
        bibsModeRepository.recordEntry(raceId, action, bib, note = note)
        digitsFrozenFlow.value = true
        canRetagFlow.value = true
        // Spoken digits (preserving any leading zeros exactly as typed, unlike bib above) serve as the richer confirmation when
        // the operator's opted in — see SettingsRepository.speakBibsAloud's own doc — so this replaces, rather than adds to,
        // the plain beep rather than overlapping both sounds.
        if (speakBibsAloudFlow.value) {
            bibSpeaker.speak(typedDigits, bibSpeechVoiceFlow.value)
        } else {
            beeper.beep()
        }
    }

    /** The operator confirms a refused start (its beacon was not in range) and starts the bib anyway. Recorded with
     *  [START_NO_BEACON_NOTE] so the start can be told apart from a beacon-checked one. */
    fun startAnyway() {
        val refusal = startRefusalFlow.value ?: return
        val raceId = raceIdFlow.value ?: return
        startRefusalFlow.value = null
        viewModelScope.launch {
            saveTypedBib(raceId, HistoryAction.START, refusal.bibNumber, "%03d".format(refusal.bibNumber), START_NO_BEACON_NOTE)
        }
    }

    /** The operator drops a refused start: nothing is recorded and the keypad is cleared for the next bib. */
    fun dismissStartRefusal() {
        startRefusalFlow.value = null
        digitsFlow.value = ""
        digitsFrozenFlow.value = false
    }

    // Listens for beacons while beacon timing applies (Beacons timing, at Start), at full scan duty like the other beacon
    // screens, and republishes the nearest-first list a few times a second. collectLatest cancels it the moment timing stops
    // applying, which also gives the low-latency request back.
    private suspend fun runStartBeaconWatch() {
        beaconTimingActive.collectLatest { active ->
            startBeaconTracker.clear()
            nearbyBeaconsFlow.value = emptyList()
            if (!active) return@collectLatest
            muleRepository.setLowLatencyScanning(LOW_LATENCY_OWNER, true)
            try {
                coroutineScope {
                    launch {
                        while (isActive) {
                            nearbyBeaconsFlow.value = startBeaconTracker.snapshot(AppClock.nowMillis(), DetectionTuning.MAX_DETECTION_DISTANCE_METERS)
                            delay(DetectionTuning.LIVE_LIST_RECOMPUTE_INTERVAL)
                        }
                    }
                    collectScanResiliently("start-beacon-scan", bleConnectionLog, source = { muleRepository.scanForAdvertisements() }) { advertisement ->
                        val beacon = BeaconScanDecoder.decodeFromAdvertisement(advertisement) ?: return@collectScanResiliently
                        startBeaconTracker.heard(beacon.beaconNumber, beacon.measuredPowerDbm, beacon.rssi, AppClock.nowMillis())
                    }
                }
            } finally {
                muleRepository.setLowLatencyScanning(LOW_LATENCY_OWNER, false)
            }
        }
    }

    fun onDefaultBibsActionSelected(action: HistoryAction) {
        viewModelScope.launch { settingsRepository.setBibsAutoSaveAction(action) }
    }

    /** GO (TODO.md: replaces backspace; also fired by the volume and clicker keys): sets the time of this phone's last entry to now, so a
     *  start can be staged — the bib typed (or the mass-start event picked) and saved — and its real time fixed at the instant
     *  GO is pressed. Only this phone's own top entry, only a start or a start-type marker, once per entry (see [GoTargetUi]). */
    fun onGo() {
        val state = uiState.value
        val target = state.takeIf { it.goVisible }?.goTarget ?: return
        val raceId = state.raceId ?: return
        if (target.target == lastGoPressed) return
        lastGoPressed = target.target
        viewModelScope.launch {
            bibsModeRepository.go(raceId, target.target, target.id)
            beeper.beep()
        }
    }

    fun onClear() {
        digitsFlow.value = ""
        digitsFrozenFlow.value = false
        canRetagFlow.value = false
    }

    // Bibs' Event button is dual-purpose depending on whether the picked type needs a bib (see
    // BIB_REQUIRED_ACTIONS) and whether there's a just-auto-saved entry on screen to apply it to
    // (see canRetagFlow). Picking a bib-required type (Finish/Start/Retire) with one retags that
    // entry in place, keeping its bib — this is what makes a non-finish entry only 5 keystrokes
    // (3 digits + Event + the picked type) instead of the old flow's 6. Picking a marker type
    // (Seniors/Juniors/Male/Female/Ignore) never retags, even with a bib entry on screen: it
    // always logs a fresh, bib-less standalone entry ON TOP of whatever's there, leaving that
    // bib entry untouched underneath — e.g. "001 [auto-saves Finish] Event Ignore 002 [auto-saves
    // Finish]" ends up as three separate rows (001/Finish, Ignore, 002/Finish), not a
    // 001/Finish overwritten into Ignore. A marker is a flag about the moment ("the next runner
    // through was ignored"), not a correction to the last bib, so it should never cost that bib
    // its own entry.
    fun onEventTypeSelected(type: HistoryAction) {
        val raceId = raceIdFlow.value ?: return
        val needsBib = type in BIB_REQUIRED_ACTIONS
        viewModelScope.launch {
            if (canRetagFlow.value && needsBib) {
                // The entry field keeps reflecting the top of the list after this, same as
                // undoLast — never blanked outright, since the operator still needs to see what
                // they can act on next.
                val targetId = uiState.value.entries.firstOrNull()?.id ?: return@launch
                val bib = digitsFlow.value.toIntOrNull()
                bibsModeRepository.updateEntry(targetId, bib, type, note = null)
                digitsFlow.value = bib?.let { it.toString().padStart(MAX_BIB_DIGITS, '0') }.orEmpty()
                digitsFrozenFlow.value = bib != null
                // canRetagFlow stays true (not reset to false): a picked type is only a best
                // guess until the operator sees it land, e.g. meaning to tap Start but hitting
                // Retire — leaving Event still targeting this same entry (by id, so it keeps
                // working whether or not a bib is currently showing) is what makes "event retire
                // event start" a correction rather than a second, wrong entry to undo.
            } else {
                bibsModeRepository.recordEntry(raceId, type, bibNumber = null, note = null)
                digitsFlow.value = ""
                digitsFrozenFlow.value = false
                canRetagFlow.value = false
            }
            beeper.beep()
        }
    }

    fun undoLast() {
        val raceId = raceIdFlow.value ?: return
        // The entry field should show whatever the operator can now SEE on top of the list —
        // the newly-exposed entry (index 1 of the pre-undo list, since undo always hides
        // index 0 — see EntryLogModeEngine.undoMostRecent's own doc), not the one that was just
        // undone and is no longer visible at all. Snapshotted from the pre-undo list rather than
        // read back from uiState after the repository call returns: the entries Flow updates
        // asynchronously off Room's own invalidation, so it isn't guaranteed to already reflect
        // the undo by the time this suspend call resumes, whereas "index 1 becomes the new
        // index 0" is already known from the list as it stands right now. canRetagFlow follows
        // it (true, not false) so Event applies to that same newly-exposed entry, matching what
        // the operator sees — undoing a bad Finish and then wanting to immediately mark the
        // real last one as Retire is exactly this two-step correction.
        val newlyExposedBib = uiState.value.entries.getOrNull(1)?.bibNumber
        viewModelScope.launch {
            bibsModeRepository.undoMostRecent(raceId)
            digitsFlow.value = newlyExposedBib?.let { it.toString().padStart(MAX_BIB_DIGITS, '0') }.orEmpty()
            digitsFrozenFlow.value = newlyExposedBib != null
            canRetagFlow.value = newlyExposedBib != null
        }
    }

    // See RaceRepository.closeCurrentSegment's own doc for the walk-back-by-segment behavior a
    // Reset press triggers.
    fun resetBibsMode() {
        val raceId = raceIdFlow.value ?: return
        viewModelScope.launch { bibsModeRepository.resetBibsMode(raceId) }
    }

    override fun onCleared() {
        bleConnectionLog.log("lifecycle", "BibsModeViewModel onCleared (instance=${System.identityHashCode(this)})")
        beeper.release()
        // See init's own matching setActive(true) doc.
        peerSyncEngine.setActive(false)
    }

    companion object {
        // How long the crowd check waits for the active race to resolve before giving up (it normally already has).
        private const val RACE_RESOLVE_TIMEOUT_MILLIS = 3_000L

        private const val MAX_BIB_DIGITS = 3

        // This screen's name in MuleRepository.setLowLatencyScanning's registry of who wants the scan at full duty.
        private const val LOW_LATENCY_OWNER = "bibs-start"

        // Stands for "this bib has no beacon" inside onDigit's refusal path (no real beacon has a negative number).
        private const val NO_BEACON_ISSUED = -1

        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val container = appContainer()
                BibsModeViewModel(
                    container.bibsModeRepository,
                    container.raceRepository,
                    container.settingsRepository,
                    container.serverStatusRepository,
                    container.progressRepository,
                    container.muleRepository,
                    container.bluetoothStateRepository,
                    container.locationStateRepository,
                    Beeper(applicationContext()),
                    container.bibSpeaker,
                    container.peerGroupDetector,
                    container.peerSyncRepository,
                    container.peerSyncEngine,
                    container.bleConnectionLog,
                )
            }
        }
    }
}

/** The entry GO acts on: this phone's own newest entry ([ownTop]) when it is a start or start-type marker (see [GO_TARGET_ACTIONS]) that
 *  none of this phone's own GO rows ([ownGoTargets]) names yet, else null. Deliberately takes no paired-phone input, so a reflected peer
 *  start (or the peer's GO) can never mask, retarget or spend the staged start of this phone. */
internal fun ownGoCandidate(ownTop: HistoryLineEntity?, ownDeviceId: String, ownGoTargets: Set<GoTarget>): GoTargetUi? =
    ownTop?.takeIf { it.action in GO_TARGET_ACTIONS }
        ?.let { GoTargetUi(it.id, GoTarget(ownDeviceId, it.refLineNumber ?: it.lineNumber)) }
        ?.takeIf { it.target !in ownGoTargets }
