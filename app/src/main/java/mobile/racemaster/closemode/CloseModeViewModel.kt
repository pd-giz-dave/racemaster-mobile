package mobile.racemaster.closemode

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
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
import mobile.racemaster.beacons.BeaconRepository
import mobile.racemaster.beacons.BeaconScanDecoder
import mobile.racemaster.beacons.DetectionTuning
import mobile.racemaster.beacons.DxCp27Protocol
import mobile.racemaster.ble.AdvertisementDto
import mobile.racemaster.clocksync.AppClock
import mobile.racemaster.di.appContainer
import mobile.racemaster.entrylog.HistoryAction
import mobile.racemaster.localserver.WifiWebAppStatusRepository
import mobile.racemaster.mule.MuleRepository
import mobile.racemaster.mule.collectScanResiliently
import mobile.racemaster.platformstatus.BleConnectionLog
import mobile.racemaster.platformstatus.BluetoothStateRepository
import mobile.racemaster.platformstatus.BtPollingStatus
import mobile.racemaster.platformstatus.LocationStateRepository
import mobile.racemaster.progress.ProgressRepository
import mobile.racemaster.race.RaceRepository
import mobile.racemaster.serverstatus.ServerStatus
import mobile.racemaster.serverstatus.ServerStatusRepository
import mobile.racemaster.serverstatus.ServerStatusState
import mobile.racemaster.settings.AppMode
import mobile.racemaster.settings.DEFAULT_BEACON_IDENTIFY_DISTANCE_METERS
import mobile.racemaster.settings.SettingsRepository
import mobile.racemaster.uikit.btPollingStatusFlow
import mobile.racemaster.uikit.deviceNameFlow
import java.util.concurrent.ConcurrentHashMap

/** One beacon currently audible, nearest-first — shown regardless of whether it's already been
 *  closed (see [CloseModeUiState.nearbyBeacons]'s own doc for why). [closeCount] is 0 for a
 *  beacon never closed this race. */
data class NearbyBeaconUi(
    val advertisement: AdvertisementDto,
    val beaconNumber: Int,
    val rssi: Int,
    val distanceMeters: Double,
    val bibNumber: Int?,
    val closeCount: Int,
)

/** One already-closed beacon, for the "Closed" list in bib order (TODO.md: the old "Outstanding"
 *  list here was redundant with the nearby list's own status tags) — [closedAtMillis]/
 *  [batteryPercent] are this beacon's own latest CLOSE row (TODO.md: a re-presented beacon may be
 *  closed more than once, so [closeCount] can be > 1); stays in this list
 *  for as long as the mode is up, even once a CLOSE_REOPENED row supersedes its CLOSE (see
 *  [CloseModeViewModel.everClosedBeaconNumbers]'s own doc). */
data class ClosedBeaconUi(val bibNumber: Int?, val beaconNumber: Int, val closedAtMillis: Long, val batteryPercent: Int, val closeCount: Int)

enum class CloseOutcome { SUCCESS, FAILURE }

/** Self-clearing, same shape as [mobile.racemaster.beacons.ProgramResultUi]. */
data class CloseResultUi(val outcome: CloseOutcome, val message: String)

data class CloseModeUiState(
    // Every beacon currently heard, closed or not — never filtered by close state, which is
    // exactly what lets an already-closed beacon that's been turned back on keep showing up
    // instead of silently vanishing or being rejected (TODO.md's "allow for a beacon to be
    // re-presented" — see HistoryAction.CLOSE's own doc). A beacon just closed successfully is the exception: it is
    // dropped at once (see CloseModeViewModel.dropFromNearby) and listed again only when a later scan hears it.
    val nearbyBeacons: List<NearbyBeaconUi> = emptyList(),
    // In bib order — replaces an earlier "Outstanding" list here, judged redundant with the
    // nearby list's own "closed ×N" status tags (TODO.md). Reactively derived from
    // [CloseModeViewModel.closedBeaconNumbers], so a closed beacon re-presenting (see
    // [CloseModeViewModel.handleReopenDetection]) drops back out of this list the moment that's
    // detected, the same as it already did for the list this replaced.
    val closed: List<ClosedBeaconUi> = emptyList(),
    val totalIssued: Int = 0,
    val isBusy: Boolean = false,
    val lastResult: CloseResultUi? = null,
    // For the body's own foot-of-page "Stop" button — Close has no Reset of its own (see
    // CloseModeRepository's own doc), so Stop (clearing the race's mode back to null — see
    // RaceRepository.stopMode) is the only way to ever move this race out of Close mode once
    // it's set up. [canStopCloseMode] additionally requires the race's own CURRENT mode/location
    // to actually be Bibs-at-Close (Close no longer has its own AppMode value — see AppMode's own
    // doc on the Count/Close amalgamation) — reached via the Beacons hub's own standing shortcut
    // (see this class's own doc), this screen can be open while the active race is genuinely in
    // Time/Bibs mode at some other location instead, and Stop must never clear a mode this screen
    // had nothing to do with.
    val raceId: Long? = null,
    val canStopCloseMode: Boolean = false,
    // Same feedback RaceProgressSummary already shows for Bibs/Time/Count Mode — Close had none
    // of its own before; see CloseModeScreen's own RaceProgressSummary call.
    val raceLabel: String = "",
    val raceLocation: String = "",
    val unsyncedCount: Int = 0,
    val lastSyncedAtMillis: Long? = null,
    val serverStatus: ServerStatusState = ServerStatusState(ServerStatus.UNKNOWN, null),
    // Whether the web app has talked to this phone over WiFi recently (see isWebAppWifiConnected). Close stations print each
    // runner's split time from the web app, which only reaches this phone over WiFi, so the screen says so and warns when it
    // isn't. Starts true so the warning doesn't flash up before the first recompute.
    val webAppWifiConnected: Boolean = true,
)

// See CloseModeViewModel's own race-progress collector — packed into one small holder rather
// than combine()'s own 6th/7th argument, same reasoning CountModeViewModel's own identical
// RaceProgressInfo gives.
private data class RaceProgressInfo(
    val raceLabel: String = "",
    val raceLocation: String = "",
    val unsyncedCount: Int = 0,
    val lastSyncedAtMillis: Long? = null,
    val serverStatus: ServerStatusState = ServerStatusState(ServerStatus.UNKNOWN, null),
)

/** Post-race beacon tidy-up: connect to each beacon handed out, read its battery, power it off,
 *  and log the result as an ordinary CLOSE row (see [CloseModeRepository]) — picked up by the
 *  existing periodic Mule sync loop like any other row, no explicit server push from here.
 *  Reuses [MuleRepository.scanForAdvertisements] (the shared Kable scan fan-out), the same
 *  "share, don't duplicate" reasoning every other beacon screen already follows, rather than
 *  [BeaconRepository.scanForDevices]'s own separate scanner (Program Beacon's own scanner, which
 *  needs Mule Mode paused while it runs — this screen doesn't, since it adds no second scan
 *  registration).
 *
 *  Reached two ways — Setup Race's own Bibs mode at the "Close" location (`Routes.BIBS_MODE`'s
 *  own location dispatch) and the Beacons hub's
 *  standing "Close" shortcut (`Routes.CLOSE_BEACONS`), kept for ad-hoc use regardless of the
 *  active race's own mode (see the plan's own Part A doc for why both stay). Recording a close
 *  itself never branches on `race.mode` — it just records CLOSE rows against whatever
 *  `activeRaceId` is — so both routes resolve to the exact same screen/ViewModel with no
 *  special-casing; only the body's own Stop button (see [CloseModeUiState.canStopCloseMode])
 *  cares what the race's current mode actually is. */
@OptIn(ExperimentalCoroutinesApi::class)
class CloseModeViewModel(
    private val muleRepository: MuleRepository,
    private val beaconRepository: BeaconRepository,
    private val closeModeRepository: CloseModeRepository,
    private val progressRepository: ProgressRepository,
    private val raceRepository: RaceRepository,
    private val settingsRepository: SettingsRepository,
    bluetoothStateRepository: BluetoothStateRepository,
    locationStateRepository: LocationStateRepository,
    private val serverStatusRepository: ServerStatusRepository,
    private val wifiWebAppStatusRepository: WifiWebAppStatusRepository,
    private val bleConnectionLog: BleConnectionLog,
) : ViewModel() {
    private val _uiState = MutableStateFlow(CloseModeUiState())
    val uiState: StateFlow<CloseModeUiState> = _uiState.asStateFlow()

    private val raceIdFlow: StateFlow<Long?> = settingsRepository.activeRaceId
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    // Echoed under the title (TODO.md) — same "Device name: ..." convention every other mode's
    // own RaceProgressSummary already shows; Close reads it directly the same way Count does
    // (see CountModeViewModel's own identical field), since this ViewModel otherwise holds its
    // own state in a single CloseModeUiState rather than RaceProgressSummary's own params.
    val deviceName: StateFlow<String?> = deviceNameFlow(settingsRepository)

    // Same Bluetooth/Location status Bibs/Time/Count Mode already show — see
    // CountModeViewModel's own identical field.
    val btPollingStatus: StateFlow<BtPollingStatus> = btPollingStatusFlow(bluetoothStateRepository, locationStateRepository, settingsRepository)

    /** Per-beacon running state, keyed by advertiser address — deliberately simpler than
     *  [mobile.racemaster.beacons.IdentifyFobViewModel]'s own enter/exit hysteresis:
     *  this screen has no "in range" threshold to decide, just a live list of whatever's
     *  currently audible for the operator to tap, same posture as
     *  [RangeCalibrationViewModel]'s own tracking. [advertisement] is kept live (not just the
     *  decoded fields) since [closeBeacon] needs it to actually connect. */
    private class Tracking(
        val beaconNumber: Int,
        val measuredPowerDbm: Int,
        var advertisement: AdvertisementDto,
        var smoothedRssi: Double,
        var lastSeenAtMillis: Long,
    )

    private val trackingByAddress = ConcurrentHashMap<String, Tracking>()

    // See ClosedBeaconGate: a beacon just closed is ignored for CloseModeTuning.REAPPEAR_MIN_GAP_MILLIS, so it neither comes
    // straight back into the nearby list nor gets recorded as re-presented before it has actually powered down.
    private val closedGate = ClosedBeaconGate(CloseModeTuning.REAPPEAR_MIN_GAP_MILLIS)

    /** One CLOSE/CLOSE_REOPENED row, decoded from
     *  [mobile.racemaster.entrylog.HistoryLineEntity.note] via [parseBeaconClose]/
     *  [parseBeaconReopened]. [batteryPercent] is null for a CLOSE_REOPENED row (it carries no
     *  battery reading — see [HistoryAction.CLOSE_REOPENED]'s own doc). [lineNumber] breaks ties
     *  for "the latest one" — ascending and immutable per row, so it's a cleaner ordering key than
     *  [timestampMillis] alone. */
    private data class CloseEvent(val action: HistoryAction, val batteryPercent: Int?, val timestampMillis: Long, val lineNumber: Long)

    // Snapshots of ProgressRepository/CloseModeRepository, refreshed as raceIdFlow/
    // closeModeRepository's own Flow change — read from recompute() below without a suspend
    // call per tick. eventsByBeaconNumber is grouped by beacon number (not a single latest row)
    // so closeCount can still reflect every CLOSE row for that beacon; closedBeaconNumbers is
    // derived from it separately — a beacon's current closed/outstanding status is always
    // "whichever of CLOSE/CLOSE_REOPENED is its most recent event," never "has it ever had a
    // CLOSE row" (see HistoryAction.CLOSE_REOPENED's own doc).
    private var bibByBeaconNumber: Map<Int, Int> = emptyMap()
    private var eventsByBeaconNumber: Map<Int, List<CloseEvent>> = emptyMap()
    private var closedBeaconNumbers: Set<Int> = emptySet()

    // Every beacon with at least one CLOSE row this race, whether or not a CLOSE_REOPENED row has since superseded it. The
    // "Closed" list shows these and keeps them (TODO.md: "keep it in the closed list until the mode is exited"): a closed
    // beacon that is heard again stays listed, tagged in the nearby list instead. closedBeaconNumbers above is narrower — only
    // beacons whose latest event is a CLOSE — and still drives the CLOSE_REOPENED bookkeeping.
    private var everClosedBeaconNumbers: Set<Int> = emptySet()

    // TODO.md: "close beacon range should be close like the check beacon range" — a Close
    // station is the same "one physical beacon at a time, held close" workflow
    // IdentifyFobViewModel's own registration-desk check is, so this reuses that same setting
    // rather than a separate one: a beacon still 3+ metres off (CountModeViewModel/
    // BeaconScanEngine's own race-time range) is someone else's pile, not the one in the
    // operator's hand. Snapshotted the same way bibByBeaconNumber above is, rather than a
    // suspend .first() call per recompute tick (see that field's own doc).
    private var closeRangeMeters: Double = DEFAULT_BEACON_IDENTIFY_DISTANCE_METERS

    init {
        // Full-duty scanning while this screen is up, like every other beacon-reading mode (Count and
        // Bibs ask via peer sync): a balanced scan listens a quarter of the time, so a beacon is far
        // more likely to be missed. Released in onCleared.
        muleRepository.setLowLatencyScanning(LOW_LATENCY_OWNER, true)
        viewModelScope.launch { collectAdvertisements() }
        viewModelScope.launch { recomputeLoop() }
        viewModelScope.launch { settingsRepository.beaconIdentifyDistanceMeters.collectLatest { closeRangeMeters = it } }
        // Same feedback RaceProgressSummary already derives for Bibs/Time/Count Mode — see
        // CountModeViewModel's own identical collector for why this is a separate, independent
        // one rather than folded into recompute()/the combine below.
        viewModelScope.launch {
            raceIdFlow.flatMapLatest { raceId ->
                if (raceId == null) {
                    flowOf(RaceProgressInfo())
                } else {
                    combine(
                        raceRepository.observeRace(raceId),
                        closeModeRepository.observeUnsyncedCount(raceId),
                        combine(closeModeRepository.observeLastSyncedAtMillis(raceId), serverStatusRepository.state) { lastSyncedAtMillis, serverStatus ->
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
                    it.copy(canStopCloseMode = mode == AppMode.BIBS.name && location.equals("Close", ignoreCase = true))
                }
            }
        }
        viewModelScope.launch {
            raceIdFlow.collectLatest { raceId ->
                _uiState.update { it.copy(raceId = raceId) }
                if (raceId == null) {
                    bibByBeaconNumber = emptyMap()
                    eventsByBeaconNumber = emptyMap()
                    closedBeaconNumbers = emptySet()
                    everClosedBeaconNumbers = emptySet()
                    _uiState.update { it.copy(closed = emptyList(), totalIssued = 0) }
                    return@collectLatest
                }
                combine(
                    progressRepository.observeIssuedBeacons(raceId),
                    closeModeRepository.observeCloses(raceId),
                ) { issued, rows -> issued to rows }.collect { (issued, rows) ->
                    bibByBeaconNumber = issued.associate { it.beaconNumber!! to it.bibNumber }
                    _uiState.update { it.copy(totalIssued = issued.size) }
                    eventsByBeaconNumber = rows
                        .mapNotNull { row ->
                            when (row.action) {
                                HistoryAction.CLOSE -> parseBeaconClose(row.note)?.let { (beaconNumber, battery) ->
                                    beaconNumber to CloseEvent(HistoryAction.CLOSE, battery, row.timestampMillis, row.lineNumber)
                                }
                                HistoryAction.CLOSE_REOPENED -> parseBeaconReopened(row.note)?.let { beaconNumber ->
                                    beaconNumber to CloseEvent(HistoryAction.CLOSE_REOPENED, null, row.timestampMillis, row.lineNumber)
                                }
                                else -> null
                            }
                        }
                        .groupBy({ it.first }, { it.second })
                    closedBeaconNumbers = eventsByBeaconNumber
                        .filterValues { events -> events.maxByOrNull { it.lineNumber }?.action == HistoryAction.CLOSE }
                        .keys
                    everClosedBeaconNumbers = eventsByBeaconNumber
                        .filterValues { events -> events.any { it.action == HistoryAction.CLOSE } }
                        .keys
                    recomputeClosed()
                }
            }
        }
    }

    private fun recomputeClosed() {
        val closed = everClosedBeaconNumbers.map { beaconNumber ->
            val events = eventsByBeaconNumber.getValue(beaconNumber)
            val latest = events.filter { it.action == HistoryAction.CLOSE }.maxBy { it.lineNumber }
            ClosedBeaconUi(
                bibNumber = bibByBeaconNumber[beaconNumber],
                beaconNumber = beaconNumber,
                closedAtMillis = latest.timestampMillis,
                batteryPercent = latest.batteryPercent!!,
                closeCount = events.count { it.action == HistoryAction.CLOSE },
            )
        }.sortedBy { it.bibNumber ?: Int.MAX_VALUE }
        _uiState.update { it.copy(closed = closed) }
    }

    // Retries on failure rather than giving up for the rest of the screen visit — same fix, same
    // reasoning, as CountModeViewModel's own identical collector (confirmed live: a transient
    // upstream failure here silently and permanently ended Close Mode's "nearby beacons" list for
    // hours, recovering only once the operator left and re-entered the screen, which is exactly
    // what re-creating this ViewModel did for CountModeViewModel's own pre-fix bug).
    private suspend fun collectAdvertisements() {
        collectScanResiliently("beacon-scan", bleConnectionLog, source = { muleRepository.scanForAdvertisements() }) { advertisement ->
            val beacon = BeaconScanDecoder.decodeFromAdvertisement(advertisement) ?: return@collectScanResiliently
            val now = AppClock.nowMillis()
            // Just closed: whatever is still arriving from it is its last gasp (or a late-delivered scan burst), not a new sighting.
            if (closedGate.shouldIgnore(beacon.beaconNumber, now)) return@collectScanResiliently
            handleReopenDetection(beacon.beaconNumber)
            trackingByAddress.compute(beacon.address) { _, existing ->
                if (existing == null) {
                    Tracking(
                        beaconNumber = beacon.beaconNumber,
                        measuredPowerDbm = beacon.measuredPowerDbm,
                        advertisement = advertisement,
                        smoothedRssi = beacon.rssi.toDouble(),
                        lastSeenAtMillis = now,
                    )
                } else {
                    existing.apply {
                        this.advertisement = advertisement
                        smoothedRssi = DetectionTuning.RSSI_SMOOTHING_ALPHA * beacon.rssi + (1 - DetectionTuning.RSSI_SMOOTHING_ALPHA) * smoothedRssi
                        lastSeenAtMillis = now
                    }
                }
            }
        }
    }

    /** Auto-reinstates an already-closed beacon as outstanding once it's heard advertising
     *  again — see [CloseModeRepository.recordReopenedIfClosed]'s own doc. [handleReopenDetection]
     *  itself is a cheap, no-suspend guard (skip entirely if this beacon isn't currently flagged
     *  closed), so the common "every other beacon" case costs nothing extra per advertisement.
     *  No debounce, same reasoning [mobile.racemaster.beacons.BeaconScanEngine] and
     *  [mobile.racemaster.countmode.CountModeViewModel] both dropped their own — and no
     *  in-flight guard is needed either, unlike those two: [CloseModeRepository
     *  .recordReopenedIfClosed] re-reads whether this beacon's latest row is genuinely still a
     *  CLOSE fresh, inside its own transaction, before writing, so a burst of repeat calls before
     *  [closedBeaconNumbers] itself catches up just re-confirms the same fact and no-ops rather
     *  than writing a duplicate row. */
    private fun handleReopenDetection(beaconNumber: Int) {
        if (beaconNumber !in closedBeaconNumbers) return
        val raceId = raceIdFlow.value ?: return
        val bibNumber = bibByBeaconNumber[beaconNumber]
        viewModelScope.launch { closeModeRepository.recordReopenedIfClosed(raceId, beaconNumber, bibNumber) }
    }

    private suspend fun recomputeLoop() {
        while (viewModelScope.isActive) {
            recompute()
            delay(DetectionTuning.LIVE_LIST_RECOMPUTE_INTERVAL)
        }
    }

    private fun recompute() {
        val now = AppClock.nowMillis()
        trackingByAddress.entries.removeAll { (_, tracking) -> now - tracking.lastSeenAtMillis > CloseModeTuning.STALE_AFTER_MILLIS }
        val nearby = trackingByAddress.values.mapNotNull { tracking ->
            val distanceMeters = BeaconScanDecoder.estimateDistanceMeters(tracking.measuredPowerDbm, tracking.smoothedRssi)
            // See closeRangeMeters' own doc — someone else's beacon still across the room isn't
            // "nearby" for a Close station's purposes.
            if (distanceMeters > closeRangeMeters) return@mapNotNull null
            NearbyBeaconUi(
                advertisement = tracking.advertisement,
                beaconNumber = tracking.beaconNumber,
                rssi = tracking.smoothedRssi.toInt(),
                distanceMeters = distanceMeters,
                bibNumber = bibByBeaconNumber[tracking.beaconNumber],
                closeCount = eventsByBeaconNumber[tracking.beaconNumber]?.count { it.action == HistoryAction.CLOSE } ?: 0,
            ) to distanceMeters
        }.sortedBy { (_, distanceMeters) -> distanceMeters }.map { (beacon, _) -> beacon }
        val wifiConnected = isWebAppWifiConnected(wifiWebAppStatusRepository.lastSeenAtMillis.value, now, CloseModeTuning.WEB_APP_WIFI_STALE_AFTER_MILLIS)
        _uiState.update { it.copy(nearbyBeacons = nearby, webAppWifiConnected = wifiConnected) }
    }

    /** Connects to [beacon], reads its battery and powers it off — straight from the tap, with no confirmation step (TODO.md:
     *  "remove the confirm on close"). A beacon already closed this race can be closed again; it just adds another record. One
     *  close at a time: taps while [CloseModeUiState.isBusy] are ignored. A failure shows its message and the beacon stays in
     *  the list, so the operator just taps Close again. */
    fun closeBeacon(beacon: NearbyBeaconUi) {
        val raceId = raceIdFlow.value ?: return
        if (_uiState.value.isBusy) return
        _uiState.update { it.copy(isBusy = true) }
        viewModelScope.launch {
            // Every beacon reaching this screen is already race-programmed — skip the
            // factory-default guess, same reasoning BeaconProgrammerViewModel.connect uses.
            beaconRepository.connectAndAuthenticate(beacon.advertisement.address, listOf(DxCp27Protocol.RACEMASTER_PASSWORD))
                .onSuccess { closeConnectedBeacon(raceId, beacon) }
                .onFailure { showCloseResult(beacon.beaconNumber, success = false) }
        }
    }

    private suspend fun closeConnectedBeacon(raceId: Long, beacon: NearbyBeaconUi) {
        val batteryPercent = beaconRepository.loadCurrentConfig().getOrNull()?.deviceInfo?.batteryPercent
        if (batteryPercent == null) {
            showCloseResult(beacon.beaconNumber, success = false)
            return
        }
        // Recorded as soon as the battery is read, without waiting for the power-off to be confirmed (TODO.md): the web app
        // prints the runner's splits once the beacon is closed, so this takes the power-off round trip out of that latency.
        // The gate goes up first, so adverts arriving while the ledger write runs (and while the beacon shuts down) are
        // already being ignored.
        closedGate.beaconClosed(beacon.beaconNumber, AppClock.nowMillis())
        closeModeRepository.recordClose(raceId, beacon.beaconNumber, beacon.bibNumber, batteryPercent)
        beaconRepository.powerOff()
            .onSuccess {
                dropFromNearby(beacon)
                showCloseResult(beacon.beaconNumber, success = true)
            }
            .onFailure {
                // The beacon is still on: it is already recorded closed, so lift the gate and let it be heard again — that
                // lists it, and writes the CLOSE_REOPENED row that marks it outstanding (see handleReopenDetection). The
                // operator taps Close again, which adds a second CLOSE row, the same as any re-presented beacon.
                closedGate.release(beacon.beaconNumber)
                showCloseResult(beacon.beaconNumber, success = false, message = "Beacon ${"%03d".format(beacon.beaconNumber)} recorded closed but power-off failed — tap Close again")
            }
    }

    /** A beacon that has just been powered off is no longer there: remove it from the nearby list now rather than letting
     *  it linger for [CloseModeTuning.STALE_AFTER_MILLIS] after its last advertisement, and refresh the list at once rather
     *  than at the next recompute tick. It comes back only if a scan hears it advertising again after
     *  [CloseModeTuning.REAPPEAR_MIN_GAP_MILLIS] (see [ClosedBeaconGate]) — a beacon turned back on, see [handleReopenDetection] —
     *  which re-adds it through [collectAdvertisements] like any new sighting. */
    private fun dropFromNearby(beacon: NearbyBeaconUi) {
        trackingByAddress.entries.removeAll { (address, tracking) ->
            address == beacon.advertisement.address || tracking.beaconNumber == beacon.beaconNumber
        }
        recompute()
    }

    /** "Stop" — see [CloseModeUiState.canStopCloseMode]'s own doc for why this is gated on the
     *  race's own current mode actually being Close (never called with that false, since the
     *  screen's own Stop button is disabled otherwise, but defensive either way). */
    fun stopMode() {
        if (!_uiState.value.canStopCloseMode) return
        val raceId = raceIdFlow.value ?: return
        viewModelScope.launch { raceRepository.stopMode(raceId) }
    }

    private var resultClearJob: Job? = null

    /** Shows the outcome for [CloseModeTuning.RESULT_DISPLAY_MILLIS]. */
    private fun showCloseResult(beaconNumber: Int, success: Boolean, message: String? = null) {
        val label = "%03d".format(beaconNumber)
        val message = message ?: if (success) "Beacon $label closed" else "Failed to close beacon $label"
        _uiState.update {
            it.copy(
                isBusy = false,
                lastResult = CloseResultUi(if (success) CloseOutcome.SUCCESS else CloseOutcome.FAILURE, message),
            )
        }
        resultClearJob?.cancel()
        resultClearJob = viewModelScope.launch {
            delay(CloseModeTuning.RESULT_DISPLAY_MILLIS)
            _uiState.update { it.copy(lastResult = null) }
        }
    }

    override fun onCleared() {
        muleRepository.setLowLatencyScanning(LOW_LATENCY_OWNER, false)
    }

    companion object {

        // This screen's name in MuleRepository.setLowLatencyScanning's registry of who wants the scan
        // at full duty.
        private const val LOW_LATENCY_OWNER = "close-mode"

        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val container = appContainer()
                CloseModeViewModel(
                    container.muleRepository,
                    container.beaconRepository,
                    container.closeModeRepository,
                    container.progressRepository,
                    container.raceRepository,
                    container.settingsRepository,
                    container.bluetoothStateRepository,
                    container.locationStateRepository,
                    container.serverStatusRepository,
                    container.wifiWebAppStatusRepository,
                    container.bleConnectionLog,
                )
            }
        }
    }
}
