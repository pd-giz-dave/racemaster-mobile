package mobile.racemaster.mule

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import mobile.racemaster.bibsmode.BibSpeaker
import mobile.racemaster.bibsmode.BibSpeakerStatus
import mobile.racemaster.di.appContainer
import mobile.racemaster.localserver.WifiWebAppStatusRepository
import mobile.racemaster.platformstatus.BluetoothStateRepository
import mobile.racemaster.platformstatus.DataTransferState
import mobile.racemaster.platformstatus.ConnectHealth
import mobile.racemaster.race.RaceRepository
import mobile.racemaster.serverstatus.ServerStatus
import mobile.racemaster.serverstatus.ServerStatusRepository
import mobile.racemaster.serverstatus.ServerStatusState
import mobile.racemaster.settings.BibVoice
import mobile.racemaster.settings.DEFAULT_BIB_SPEECH_VOICE
import mobile.racemaster.settings.SettingsRepository

data class MuleModeUiState(
    // Live BLE-discovered/relayed devices, self, and stale entries from the persisted
    // known-devices roster (see DiscoveredDevice.isStale's own doc) — one flat list, sorted
    // most-recently-seen first, so a device that's gone quiet sinks toward the bottom in place
    // rather than living in a separate section.
    val discoveredDevices: List<DiscoveredDevice> = emptyList(),
    val unsyncedCount: Int = 0,
    val lastSyncedAtMillis: Long? = null,
    val isLoggedIn: Boolean = false,
    val statusMessage: String? = null,
    val autoWarning: String? = null,
    val bluetoothWarning: String? = null,
    val isBusy: Boolean = false,
    // Transfers running right now (Bluetooth visits, server push/fetch) — see TransferTracker.
    val transfers: List<MuleTransfer> = emptyList(),
    val dataTransfers: DataTransferState = DataTransferState(),
    val wifiActive: List<String> = emptyList(),
    val autoSyncStopped: Boolean = false,
    val autoSyncArmed: Boolean = false,
    val bluetoothOff: Boolean = false,
    // The OS Bluetooth radio's own actual on/off state (BluetoothStateRepository.isEnabled, live
    // via observeEnabled) — distinct from bluetoothOff above, which is this app's own in-app kill
    // switch. Confirmed in the field as a real gap: a fresh phone whose Bluetooth was simply
    // never turned on has bluetoothOff == false (kill switch not engaged, default) but the radio
    // itself off, and ConnectivityStatusText used to show "Bluetooth: ON — visible to nearby
    // Mule devices" in exactly that state — true about the kill switch, false about reality.
    // Defaults true (optimistic "assume fine" seed, same reasoning as BtPollingStatus.locationServicesEnabled's
    // own doc) so the very first composition before observeEnabled's first poll lands doesn't
    // flash a false warning.
    val radioEnabled: Boolean = true,
    val serverSyncOff: Boolean = false,
    val peerSyncOff: Boolean = false,
    val advertisingWarning: String? = null,
    // Whether this phone is actually the active BT puller right now (see MuleSyncEngine's own
    // doc on the source/sink role split) — SettingsRepository.muleSyncEnabled's live value,
    // independent of (and combinable with) whichever recording mode this phone is itself in.
    val muleSyncEnabled: Boolean = false,
    // The three "is everything actually working" timestamps Mule Mode shows: this one is when
    // this device's own data was last pushed to the server (see MuleRepository.lastPushAttemptAtMillis's
    // own doc for why it's a distinct signal from lastSyncedAtMillis above); per-device pull
    // times live on each discoveredDevices row instead (see DiscoveredDevice.lastPulledAtMillis).
    val lastPushAttemptAtMillis: Long? = null,
    // The web app equivalent of a nearby device row's own "Last seen"/"Last pulled" pair (see
    // DiscoveredDevice's own doc): lastWebAppSeenAtMillis bumps on any contact from it, whether
    // or not it turned up new data; lastWebAppPushedAtMillis only bumps when this device's own
    // data actually reached it (named from this device's own point of view, like
    // lastPushAttemptAtMillis above — see BluetoothStateRepository.lastWebAppPushedAtMillis's
    // own doc for why "pushed", not "pulled").
    val lastWebAppSeenAtMillis: Long? = null,
    val lastWebAppPushedAtMillis: Long? = null,
    // Shown directly above lastPushAttemptAtMillis's own line (see ui/components/
    // ServerStatusLine.kt and MuleModeScreen) — the same server-reachability feedback every
    // other mode now shows too, not just Mule.
    val serverStatus: ServerStatusState = ServerStatusState(ServerStatus.UNKNOWN, null),
    // This phone's own recent BLE central connect success/failure rate — see ConnectHealth's
    // own doc for why this exists at all: some phones' peripheral role works fine while their
    // central role fails on most connect attempts, purely a chipset/driver limitation no code
    // fix here can overcome, but invisible to an operator without this without a laptop and
    // logcat. Lets them notice and swap to a different phone as Mule before a race rather than
    // during one.
    val connectHealth: ConnectHealth = ConnectHealth(),
    // Setup Device screen feedback lines (TODO.md: "add the race name as a feedback line to
    // the setup device screen, and the server url and logged-in user") — all three null until
    // their underlying DataStore/race read lands, same "not yet loaded" convention as the rest
    // of this state, and each rendered as a "none/not configured/not logged in" placeholder by
    // the screen rather than by this state itself.
    val activeRaceName: String? = null,
    val serverUrl: String? = null,
    val loggedInUsername: String? = null,
)

/**
 * Thin presentation layer over [MuleSyncEngine]: renders its flows and forwards this
 * screen's button taps to it, but owns none of the actual scanning/pulling/pushing itself.
 * That all lives in the engine, which [mobile.racemaster.mule.PeripheralSyncService]
 * starts once for the life of the process — so it keeps running (and this phone keeps
 * acting as a Mule for every other nearby device, in parallel with whatever mode it's
 * itself recording) regardless of whether this screen/ViewModel is even alive.
 */
class MuleModeViewModel(
    private val muleRepository: MuleRepository,
    private val muleSyncEngine: MuleSyncEngine,
    private val settingsRepository: SettingsRepository,
    private val serverStatusRepository: ServerStatusRepository,
    private val bibSpeaker: BibSpeaker,
    private val bluetoothStateRepository: BluetoothStateRepository,
    private val raceRepository: RaceRepository,
    private val wifiWebAppStatusRepository: WifiWebAppStatusRepository,
) : ViewModel() {

    val deviceName: StateFlow<String?> = muleRepository.deviceName
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    // See SettingsRepository.raceStaleAfterDays's own doc — surfaced here (rather than baked
    // into uiState's own combine()) the same way deviceName above is: a plain settings value
    // SetupOptionsScreen edits directly, unrelated to the live BLE/sync state the big combine()
    // otherwise exists to assemble. null (not yet loaded), like deviceName above, rather than
    // eagerly defaulting to DEFAULT_RACE_STALE_AFTER_DAYS — a fast-firing prefill effect on the
    // Options screen couldn't otherwise tell "genuinely persisted as 2" apart from "DataStore
    // hasn't answered yet", locking the field in at the default before the real read landed;
    // confirmed live as an edited-and-saved value reverting to 2 on the very next app restart.
    val raceStaleAfterDays: StateFlow<Int?> = settingsRepository.raceStaleAfterDays
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun setRaceStaleAfterDays(days: Int) {
        viewModelScope.launch { settingsRepository.setRaceStaleAfterDays(days) }
    }

    // See SettingsRepository.pingIntervalSeconds's own doc — same null-until-loaded reasoning as
    // raceStaleAfterDays above.
    val pingIntervalSeconds: StateFlow<Int?> = settingsRepository.pingIntervalSeconds
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun setPingIntervalSeconds(seconds: Int) {
        viewModelScope.launch { settingsRepository.setPingIntervalSeconds(seconds) }
    }

    // See SettingsRepository.speakBibsAloud's own doc — same direct pass-through pattern as
    // raceStaleAfterDays/pingIntervalSeconds above: a general operator setting unrelated to
    // Mule syncing itself, surfaced on this same Options screen. Unlike those two, this renders
    // as an immediate-effect toggle (no text field to prefill), so it defaults to true/the real
    // default rather than null — same reasoning as bluetoothOff/muleSyncEnabled below.
    val speakBibsAloud: StateFlow<Boolean> = settingsRepository.speakBibsAloud
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    fun setSpeakBibsAloud(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setSpeakBibsAloud(enabled) }
    }

    val bibSpeechVoice: StateFlow<BibVoice> = settingsRepository.bibSpeechVoice
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DEFAULT_BIB_SPEECH_VOICE)

    fun setBibSpeechVoice(voice: BibVoice) {
        viewModelScope.launch { settingsRepository.setBibSpeechVoice(voice) }
    }

    // See BibSpeaker's own class doc for why UNAVAILABLE can't just be fixed with a single
    // in-app tap — SpeakBibsAloudControl uses this (and bibSpeakerEnginePackage below) to tell
    // the operator why nothing's being spoken instead of leaving the feature silently inert.
    val bibSpeakerStatus: StateFlow<BibSpeakerStatus> = bibSpeaker.status
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), BibSpeakerStatus.UNKNOWN)

    fun bibSpeakerEnginePackage(): String? = bibSpeaker.enginePackageName()

    fun retryBibSpeakerIfUnavailable() = bibSpeaker.retryIfUnavailable()

    // See SettingsRepository.muleSyncEnabled's own doc — the explicit "Enable/Disable Mule
    // syncing" control on SetupOptionsScreen, independent of whichever recording mode (if any)
    // this phone is itself in.
    fun setMuleSyncEnabled(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setMuleSyncEnabled(enabled) }
    }

    // See SettingsRepository.bluetoothLoggingEnabled's own doc — same direct pass-through
    // pattern as speakBibsAloud/muleSyncEnabled above, not part of the live-BLE-state uiState
    // combine below since this is a plain settings toggle.
    val bluetoothLoggingEnabled: StateFlow<Boolean> = settingsRepository.bluetoothLoggingEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    fun setBluetoothLoggingEnabled(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setBluetoothLoggingEnabled(enabled) }
    }

    // See MuleModeUiState.activeRaceName's own doc — mirrors ModePickerViewModel.raceMode's own
    // flatMapLatest-over-activeRaceId pattern.
    private val activeRaceNameFlow: Flow<String?> = settingsRepository.activeRaceId
        .flatMapLatest { raceId ->
            if (raceId == null) flowOf(null) else raceRepository.observeRace(raceId).map { it?.name }
        }

    @Suppress("UNCHECKED_CAST")
    val uiState: StateFlow<MuleModeUiState> = combine(
        muleSyncEngine.discoveredDevices,
        muleRepository.unsyncedCount,
        muleRepository.lastSyncedAtMillis,
        muleRepository.isLoggedIn,
        muleSyncEngine.statusMessage,
        muleSyncEngine.autoWarning,
        muleSyncEngine.isBusy,
        muleRepository.autoSyncStopped,
        muleSyncEngine.bluetoothWarning,
        muleSyncEngine.selfDevice,
        muleRepository.bluetoothOff,
        muleRepository.serverSyncOff,
        muleSyncEngine.relayDevices,
        muleRepository.knownDevices,
        muleSyncEngine.advertisingWarning,
        settingsRepository.muleSyncEnabled,
        muleRepository.sourceSummaries,
        muleRepository.lastPushAttemptAtMillis,
        muleSyncEngine.lastWebAppSeenAtMillis,
        muleSyncEngine.lastWebAppPushedAtMillis,
        serverStatusRepository.state,
        muleSyncEngine.connectHealth,
        muleRepository.peerSyncOff,
        bluetoothStateRepository.observeEnabled(),
        activeRaceNameFlow,
        settingsRepository.serverBaseUrl,
        settingsRepository.authUsername,
        wifiWebAppStatusRepository.lastSeenAtMillis,
        wifiWebAppStatusRepository.lastPushedAtMillis,
        muleSyncEngine.transfers,
        bluetoothStateRepository.dataTransfers.state,
        bluetoothStateRepository.dataTransfers.active,
    ) { values ->
        val isLoggedIn = values[3] as Boolean
        val autoSyncStopped = values[7] as Boolean
        val selfDevice = values[9] as DiscoveredDevice
        val bluetoothOff = values[10] as Boolean
        val serverSyncOff = values[11] as Boolean
        val relayDevices = values[12] as Map<String, DiscoveredDevice>
        val knownDevices = values[13] as List<KnownDeviceEntity>
        val advertisingWarning = values[14] as String?
        val muleSyncEnabled = values[15] as Boolean
        val sourceSummaries = values[16] as List<PulledSourceSummary>
        val lastPushAttemptAtMillis = values[17] as Long?
        // Merged across both transports — see WifiWebAppStatusRepository's own doc for why the
        // BLE-only pair at [18]/[19] can't see a phone the web app only ever reaches over WiFi.
        val lastWebAppSeenAtMillis = listOfNotNull(values[18] as Long?, values[27] as Long?).maxOrNull()
        val lastWebAppPushedAtMillis = listOfNotNull(values[19] as Long?, values[28] as Long?).maxOrNull()
        val serverStatus = values[20] as ServerStatusState
        val connectHealth = values[21] as ConnectHealth
        val peerSyncOff = values[22] as Boolean
        val radioEnabled = values[23] as Boolean
        val activeRaceName = values[24] as String?
        val serverUrl = values[25] as String?
        val loggedInUsername = values[26] as String?
        val directDevices = values[0] as Map<String, DiscoveredDevice>
        val liveDeviceIds = (directDevices.values + relayDevices.values).mapNotNull { it.deviceId }.toSet()
        // Stale rows: a device this phone has resolved before but can't currently see, given
        // no live advertisement/unreachable-tracking of its own — see DiscoveredDevice.isStale's
        // own doc. lastReachableAtMillis is repurposed to mean "last resolved at all" for these,
        // which is exactly what sorts them toward the bottom below.
        val staleDevices = previouslySeenDevices(knownDevices, liveDeviceIds).map { known ->
            DiscoveredDevice(
                deviceKey = known.deviceId,
                advertisement = null,
                deviceId = known.deviceId,
                deviceName = known.deviceName,
                lastReachableAtMillis = known.lastSeenAtMillis,
                isStale = true,
            )
        }
        // Per-device "last pulled" feedback (see DiscoveredDevice.lastPulledAtMillis's own doc)
        // — only live rows (direct + relay) get this; self never pulls from itself, and a stale
        // row already shows its own separate "last seen" text instead.
        val liveDevices = withLastPulledAtMillis((directDevices.values + relayDevices.values).toList(), sourceSummaries)
        MuleModeUiState(
            discoveredDevices = (liveDevices + selfDevice + staleDevices)
                .sortedByDescending { it.lastReachableAtMillis },
            unsyncedCount = values[1] as Int,
            lastSyncedAtMillis = values[2] as Long?,
            isLoggedIn = isLoggedIn,
            statusMessage = values[4] as String?,
            autoWarning = values[5] as String?,
            bluetoothWarning = values[8] as String?,
            isBusy = values[6] as Boolean,
            transfers = values[29] as List<MuleTransfer>,
            dataTransfers = values[30] as DataTransferState,
            wifiActive = values[31] as List<String>,
            autoSyncStopped = autoSyncStopped,
            // Armed once logged in, auto-sync hasn't been explicitly stopped, and server sync
            // hasn't been explicitly turned off — no longer gated on any particular device
            // being visible, since every device seen (plus self) is synced automatically each
            // tick anyway. Deliberately not gated on bluetoothOff: that only affects the pull
            // side (nothing to discover), not whether this device still pushes to the server.
            autoSyncArmed = isLoggedIn && !autoSyncStopped && !serverSyncOff,
            bluetoothOff = bluetoothOff,
            radioEnabled = radioEnabled,
            serverSyncOff = serverSyncOff,
            peerSyncOff = peerSyncOff,
            advertisingWarning = advertisingWarning,
            muleSyncEnabled = muleSyncEnabled,
            lastPushAttemptAtMillis = lastPushAttemptAtMillis,
            lastWebAppSeenAtMillis = lastWebAppSeenAtMillis,
            lastWebAppPushedAtMillis = lastWebAppPushedAtMillis,
            serverStatus = serverStatus,
            connectHealth = connectHealth,
            activeRaceName = activeRaceName,
            serverUrl = serverUrl,
            loggedInUsername = loggedInUsername,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), MuleModeUiState())

    fun forceSyncNow() {
        muleSyncEngine.forceSyncNow()
    }

    fun stopAutoSync() {
        viewModelScope.launch { muleRepository.setAutoSyncStopped(true) }
    }

    fun resumeAutoSync() {
        viewModelScope.launch { muleRepository.setAutoSyncStopped(false) }
    }

    fun turnBluetoothOff() {
        viewModelScope.launch { muleRepository.setBluetoothOff(true) }
    }

    fun turnBluetoothOn() {
        viewModelScope.launch { muleRepository.setBluetoothOff(false) }
    }

    fun turnServerSyncOff() {
        viewModelScope.launch { muleRepository.setServerSyncOff(true) }
    }

    fun turnServerSyncOn() {
        viewModelScope.launch { muleRepository.setServerSyncOff(false) }
    }

    // See SettingsRepository.peerSyncOff's own doc — the whole fast same-mode peer-sync
    // feature's kill switch, independent of turnBluetoothOff/turnServerSyncOff above.
    fun turnPeerSyncOff() {
        viewModelScope.launch { muleRepository.setPeerSyncOff(true) }
    }

    fun turnPeerSyncOn() {
        viewModelScope.launch { muleRepository.setPeerSyncOff(false) }
    }

    fun dismissStatusMessage() {
        muleSyncEngine.dismissStatusMessage()
    }

    // See MuleSyncEngine.forgetDevice's own doc — key is a resolved device's deviceId (also
    // works for a relay-only row, matched by its true origin id) or an unresolved ghost's raw
    // BLE address, whichever MuleModeScreen had on hand for the row being forgotten.
    fun forgetDevice(key: String) {
        muleSyncEngine.forgetDevice(key)
    }

    companion object {
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val container = appContainer()
                MuleModeViewModel(
                    container.muleRepository,
                    container.muleSyncEngine,
                    container.settingsRepository,
                    container.serverStatusRepository,
                    container.bibSpeaker,
                    container.bluetoothStateRepository,
                    container.raceRepository,
                    container.wifiWebAppStatusRepository,
                )
            }
        }
    }
}
