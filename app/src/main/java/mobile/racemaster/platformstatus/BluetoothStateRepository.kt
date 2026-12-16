package mobile.racemaster.platformstatus

import android.bluetooth.BluetoothManager
import android.content.Context
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import mobile.racemaster.ble.BleTuning
import mobile.racemaster.ble.ScanGapMonitor
import mobile.racemaster.ble.ScanStallHold
import mobile.racemaster.mule.AckPayload
import mobile.racemaster.mule.DiscoveredDevice
import mobile.racemaster.mule.MulePullClient
import mobile.racemaster.mule.MuleRepository
import mobile.racemaster.mule.MuleTuning
import mobile.racemaster.mule.PeripheralSyncService
import mobile.racemaster.mule.PullRequest

/** A rolling snapshot of this device's own recent BLE *central* connect attempts (see
 *  [BluetoothStateRepository.recordConnectAttempt]) — every [MuleRepository.readDeviceInfo]/
 *  `pullFrom`/`pullRelayManifest` call MuleSyncEngine makes, regardless of which peer, since
 *  what this is meant to surface is this *phone's own* radio health, not any one peer's.
 *  Confirmed in the field as a real, chipset-dependent split: a phone's peripheral role
 *  (advertising, serving GATT reads to others) can work perfectly while its own central role
 *  fails on the majority of connect attempts, on hardware no code fix here can improve — the
 *  practical remedy is running a different phone as Mule, which an operator can only act on if
 *  something in the app actually tells them, since this failure mode is otherwise invisible
 *  without a laptop and logcat. */
data class ConnectHealth(
    val recentAttempts: Int = 0,
    val recentSuccesses: Int = 0,
    // When the oldest attempt still counted in [recentAttempts] happened — null only when
    // recentAttempts is 0. Lets a caller show *how far back* "recent" actually reaches (a
    // struggling/quiet Mule can take several minutes to fill even a 20-attempt window, since a
    // real reconnect to an already-resolved peer is throttled to once every MuleTuning.VERIFY_INTERVAL —
    // see MuleSyncEngine.shouldConnect's own doc), rather than a bare count that reads as "just
    // now" regardless of how stale it actually is.
    val oldestAttemptAtMillis: Long? = null,
    // Non-null only when the failures within this window are concentrated against a single
    // peer (see BluetoothStateRepository.recordConnectAttempt's own doc for the exact
    // threshold) rather than spread across several — the whole point of this being a
    // *phone-wide* signal, not a per-device one, is to attribute failures to this phone's own
    // radio; a Mule sitting next to one genuinely bad peer would otherwise get blamed for that
    // peer's problem and get needlessly swapped out, when swapping wouldn't help at all since
    // the same bad peer would still be just as bad against whatever replaced it.
    val dominantFailurePeerName: String? = null,
) {
    val recentFailures: Int get() = recentAttempts - recentSuccesses

    // 0.0 (no data yet, or a clean run) rather than NaN for the recentAttempts == 0 case —
    // callers comparing this against a threshold shouldn't each have to special-case "no
    // attempts yet" separately from "attempts so far all succeeded".
    val failureRate: Double get() = if (recentAttempts == 0) 0.0 else recentFailures.toDouble() / recentAttempts

    // Gated on a minimum sample size as well as the rate itself — two failed attempts out of
    // two is a 100% rate but tells an operator nothing yet; PlatformStatusTuning.CONNECT_HEALTH_MIN_SAMPLE is what
    // this waits for before it's willing to say anything at all.
    val isStruggling: Boolean get() = recentAttempts >= PlatformStatusTuning.CONNECT_HEALTH_MIN_SAMPLE && failureRate >= PlatformStatusTuning.CONNECT_HEALTH_WARNING_THRESHOLD

    companion object {

    }
}

/** What Time/Bibs mode's own "am I actually being polled over BT" line is built from — see
 *  [mobile.racemaster.platformstatus.BtPollingStatusLine]. [advertisingWarning] (a definite, actively-detected
 *  failure — see [BluetoothStateRepository.advertisingWarning]'s own doc) takes priority when
 *  present; otherwise [lastPolledAtMillis] is shown plain, same "operator judges staleness by
 *  eye" reasoning as every other "last X" timestamp in this app. Bundled into one class (rather
 *  than each mode's UiState combining the two repository flows itself) so that combining and
 *  the display logic both live in one place.
 *
 *  [locationServicesEnabled] (see [LocationStateRepository.isEnabled]'s own doc) defaults to
 *  true — an optimistic "assume fine" seed shown only for the instant before the real first
 *  poll tick lands, rather than flashing a false warning on every screen open.
 *
 *  [bluetoothOff] mirrors [mobile.racemaster.settings.SettingsRepository.bluetoothOff] —
 *  this app's own in-app Bluetooth toggle, set from Mule Mode's own Setup Options screen, not
 *  the OS Bluetooth toggle. Confirmed in the field: a device left in this state shows nothing
 *  but a plain "Last BT transaction: never" on Count/Bibs/Time/Close mode's own screen —
 *  indistinguishable from "nobody's nearby yet" — since nothing surfaced this setting outside
 *  the one screen that can actually flip it. Takes priority over [advertisingWarning] when both
 *  are set (advertising never even attempts to start while this is on, so any
 *  [advertisingWarning] showing is stale, from before it was switched on).
 *
 *  [radioEnabled] mirrors [BluetoothStateRepository.isEnabled] (the OS radio itself, via
 *  [BluetoothStateRepository.observeEnabled]) — distinct from [bluetoothOff] above, which is
 *  this app's own in-app kill switch. Same gap confirmed in the field as the in-app one: a fresh
 *  phone whose Bluetooth was simply never turned on has bluetoothOff == false (kill switch not
 *  engaged, default) but the radio itself off, so nothing is actually being advertised despite
 *  that. Defaults true, same "assume fine before the first poll lands" reasoning as
 *  [locationServicesEnabled]. */
data class BtPollingStatus(
    val advertisingWarning: String? = null,
    val lastPolledAtMillis: Long? = null,
    val locationServicesEnabled: Boolean = true,
    val bluetoothOff: Boolean = false,
    val radioEnabled: Boolean = true,
    // Server and WiFi transfers, shown on the line below "Last BT transaction" so the three kinds
    // of traffic read together (see [DataTransferLog]). Rides on this object because it is already
    // what every mode screen's status block is fed from.
    val dataTransfers: DataTransferState = DataTransferState(),
)

/** Whether the device's Bluetooth radio is currently on — checked before starting a Kable
 *  scan, since scanning with it off throws (com.juul.kable.UnmetRequirementException)
 *  instead of just failing, and Kable's own reconnection handling doesn't cover "the radio
 *  itself is off" the same way it covers a dropped peripheral connection. */
class BluetoothStateRepository(private val context: Context) {
    /** Server and WiFi transfers, held here because this is the shared status hub every screen's
     *  status block already reads from; nothing about it is Bluetooth. */
    val dataTransfers = DataTransferLog()

    fun isEnabled(): Boolean {
        val manager = context.getSystemService(BluetoothManager::class.java) ?: return false
        return manager.adapter?.isEnabled == true
    }

    /** A live, polled view of [isEnabled] — for a UI status line to combine against, rather than
     *  the one-shot read every other caller uses (gate loops that just need the current value on
     *  each of their own poll ticks). Confirmed in the field as a real gap: Mule Mode's own
     *  "Bluetooth: ON/OFF — visible to nearby devices" status line used to be driven entirely by
     *  [mobile.racemaster.settings.SettingsRepository.bluetoothOff] — this app's own in-app
     *  kill switch — with no check of the actual OS radio at all, so a fresh phone whose
     *  Bluetooth had simply never been turned on (kill switch off by default, radio also off)
     *  showed "ON — visible to nearby Mule devices" while genuinely broadcasting nothing.
     *  Same poll interval as [mobile.racemaster.peersync.PeerSyncEngine]'s/
     *  [mobile.racemaster.beacons.BeaconScanEngine]'s own bluetoothOff gate loops, since
     *  that's already the established cadence this app checks this exact value on elsewhere. */
    fun observeEnabled(): Flow<Boolean> = flow {
        while (true) {
            emit(isEnabled())
            delay(BleTuning.RADIO_STATE_POLL_INTERVAL)
        }
    }

    // Tracks whether PeripheralSyncService's own BLE advertising (this device being visible to
    // *other* phones as a Mule) has been failing repeatedly — confirmed in the field on a
    // device whose BLE chipset firmware got wedged such that startAdvertising() kept being
    // rejected by the OS even across a manual Bluetooth off/on toggle in Settings, and only a
    // full phone restart (power cycle) actually recovered it. That's below anything this app's
    // retry loop can reach, so the best it can do is stop failing silently and tell the
    // operator what actually worked in the field, rather than leave them retrying a Bluetooth
    // toggle that (for this class of failure) won't help.
    @Volatile
    private var consecutiveAdvertisingFailures = 0
    private val advertisingWarningFlow = MutableStateFlow<String?>(null)

    /** Non-null once advertising has failed [PlatformStatusTuning.ADVERTISING_FAILURE_THRESHOLD] times in a row
     *  with no intervening success — see [recordAdvertisingFailure]'s own doc for why a plain
     *  Bluetooth toggle is called out by name here rather than left implicit. */
    val advertisingWarning: StateFlow<String?> = advertisingWarningFlow.asStateFlow()

    @Synchronized
    fun recordAdvertisingSuccess() {
        consecutiveAdvertisingFailures = 0
        advertisingWarningFlow.value = null
        gattServerOpenFailingSinceMillis = null
        lastAdvertisingSucceededAtMillis = System.currentTimeMillis()
    }

    /** When advertising last started or refreshed successfully — the watchdog's evidence that a `:ble` restart (or adapter
     *  reset) cured an advertise wedge. */
    @Volatile
    var lastAdvertisingSucceededAtMillis: Long? = null
        private set

    /** When the current unbroken run of "the stack would not open a GATT server" failures began, null when not failing.
     *  The stack's GATT registrations were exhausted ([mobile.racemaster.ble.BleSubprocessConnection.OPEN_GATT_SERVER_FAILED_REASON]);
     *  only a `:ble` restart or a Bluetooth adapter reset frees them, and nothing else retries usefully, so
     *  [PeripheralSyncService]'s watchdog acts on this once it has lasted long enough. Cleared by [recordAdvertisingSuccess]
     *  and by [resetGattServerOpenFailure]. */
    @Volatile
    var gattServerOpenFailingSinceMillis: Long? = null
        private set

    @Synchronized
    fun recordGattServerOpenFailure() {
        if (gattServerOpenFailingSinceMillis == null) gattServerOpenFailingSinceMillis = System.currentTimeMillis()
    }

    /** Called once the watchdog has acted, so the failure run is timed afresh against the rebound subprocess. */
    @Synchronized
    fun resetGattServerOpenFailure() {
        gattServerOpenFailingSinceMillis = null
    }

    @Synchronized
    fun recordAdvertisingFailure() {
        consecutiveAdvertisingFailures++
        if (consecutiveAdvertisingFailures >= PlatformStatusTuning.ADVERTISING_FAILURE_THRESHOLD) {
            advertisingWarningFlow.value =
                "Not visible to nearby devices — restart the phone to fix it (a Bluetooth off/on toggle alone won't)"
        }
    }

    private val lastPolledAtMillisFlow = MutableStateFlow<Long?>(null)

    /** Null until this device has taken part in any successful BT transaction, either direction,
     *  at least once this process's life; the timestamp of the most recent one after that —
     *  shown on screen as "Last BT transaction" (see [mobile.racemaster.platformstatus.BtPollingStatusLine]).
     *  Covers both: (1) any central (an ordinary Mule phone) reading this
     *  device's own DEVICE_INFO characteristic while THIS device is the peripheral, and (2) this
     *  device successfully reading a peer's DEVICE_INFO while acting as the central itself (see
     *  [MuleRepository.readDeviceInfo]'s own call to [recordPolled]) — confirmed in the field as
     *  a real asymmetry otherwise: a device that only ever pulls (never gets polled) used to show
     *  a permanent "never" here despite actively, successfully exchanging data the other way,
     *  e.g. the puller's own side of a Count Mode same-mode peer pairing. What lets a Time/Bibs/
     *  CP phone show the operator a plain timestamp to judge BT aliveness by eye (a plain
     *  timestamp, not a computed live "stopped" state, is this app's established way of surfacing
     *  this). */
    val lastPolledAtMillis: StateFlow<Long?> = lastPolledAtMillisFlow.asStateFlow()

    /** Called on every successful BT transaction, either direction — see [lastPolledAtMillis]'s
     *  own doc for both call sites this covers. */
    fun recordPolled() {
        lastPolledAtMillisFlow.value = System.currentTimeMillis()
    }

    private val lastScanResultAtMillisFlow = MutableStateFlow<Long?>(null)

    /** Null until this device's own shared BLE scan ([MulePullClient.sharedAdvertisements]) has
     *  seen *any* advertisement — any nearby device, not just this app's own — at least once
     *  this process's life; the timestamp of the most recent one after that. Fed from
     *  [MulePullClient]'s own `.onEach {}` on that one shared scan, so it reflects whether the
     *  native scan registration is actually delivering results at all, independent of whether
     *  anything matched a filter. Combined with [lastPolledAtMillis] by
     *  [PeripheralSyncService]'s own BLE-wedge watchdog (see that function's own doc) — confirmed
     *  live as a genuine, distinct failure mode: a radio that's gone silent at the HCI/firmware
     *  level reports no exception, no failed callback, nothing [advertisingWarning] or Kable's
     *  own `UnmetRequirementException` retry (see [MulePullClient.sharedAdvertisements]'s own
     *  doc) ever catches — the OS keeps claiming "Bluetooth: ON" and the scan client stays
     *  "Registered" throughout, with zero actual scan/GATT activity for hours. */
    val lastScanResultAtMillis: StateFlow<Long?> = lastScanResultAtMillisFlow.asStateFlow()

    /** Called whenever the BLE process reports the radio delivered results (see
     *  [ScanHealthEvent.Stats]) — see [lastScanResultAtMillis]'s own doc. Fed from the RAW count, not
     *  from what the BLE process forwards: with nothing of ours nearby it forwards nothing, and
     *  that must not read as a dead scan. */
    fun recordScanActivity() {
        lastScanResultAtMillisFlow.value = System.currentTimeMillis()
    }

    private val scanStallHold = ScanStallHold()

    /** The BLE process reports the scan went abruptly silent after a dense stream — see
     *  [ScanStallHold]. */
    fun recordScanStallStarted() = scanStallHold.stallStarted(System.currentTimeMillis())

    /** The BLE process reports results resumed after a silence. */
    fun recordScanSilenceEnded(silentMillis: Long, denseBefore: Boolean) {
        val now = System.currentTimeMillis()
        scanStallHold.silenceEnded(now, denseBefore)
        scanGapMonitor.recordSilence(now, silentMillis, denseBefore)
    }

    private val scanGapMonitor = ScanGapMonitor(
        windowMillis = MuleTuning.SCAN_GAP_WINDOW.inWholeMilliseconds,
        meanThresholdMillis = MuleTuning.SCAN_GAP_DEGRADED_MEAN.inWholeMilliseconds,
        minStallsPerHalf = MuleTuning.SCAN_GAP_MIN_STALLS_PER_HALF,
    )

    /** True when scan stalls have stayed long for a whole window — the Bluetooth stack is degrading and only a
     *  reset of the adapter cures it. See [ScanGapMonitor]. */
    fun isScanGapDegraded(): Boolean = scanGapMonitor.degraded(System.currentTimeMillis())

    /** The mean stall length behind [isScanGapDegraded], for the log. */
    fun scanGapMeanMillis(): Long? = scanGapMonitor.meanMillis(System.currentTimeMillis())

    /** Forget the stall history — call after the adapter was reset. */
    fun resetScanGapMonitor() = scanGapMonitor.reset()

    /** The BLE process died and was rebound: forget any stall it had reported. */
    fun recordScanSubprocessRestarted() = scanStallHold.reset()

    /** True when the shared scan has abruptly gone silent after a dense stream (or only just
     *  resumed) — see [ScanStallHold]. Callers judging "nothing nearby" from scan silence should
     *  hold off while it is: the results are late, not gone. */
    fun isScanStallSuspected(): Boolean = scanStallHold.suspected(System.currentTimeMillis())

    /** When the shared scan last resumed after a stall (see [ScanStallHold]), or null. "Nothing
     *  heard for N seconds" judgements should only count time from here: results held back during a
     *  stall arrive late, and beacons need a fair chance to be heard again once it's over. */
    fun lastScanStallEndedAtMillis(): Long? = scanStallHold.lastStallEndedAtMillis()

    private val connectWedgeStreakFlow = MutableStateFlow(0)

    /** How many BLE central connect attempts in a row have failed, with zero intervening
     *  success — see [nextConnectWedgeStreak]'s own doc for what this is tracking and why it's a
     *  strict streak rather than [ConnectHealth]'s windowed rate. Fed from every
     *  [recordConnectAttempt] call (every connect this device's own `MuleSyncEngine` makes,
     *  against any peer), read by [PeripheralSyncService]'s BLE-wedge watchdog alongside
     *  [lastScanResultAtMillis]/[lastPolledAtMillis] — see that function's own doc for why this
     *  signal exists at all: a stuck central-connect semaphore inside `BleHardwareService`
     *  leaves scanning completely healthy (confirmed live, see that function's doc), so the
     *  scan-staleness check alone can't see it. */
    val connectWedgeStreak: StateFlow<Int> = connectWedgeStreakFlow.asStateFlow()

    /** Called once the watchdog has actually acted on a streak past its own threshold, so the
     *  next tick starts counting fresh against the just-rebound subprocess rather than
     *  immediately re-triggering again before it's had a chance to prove itself. */
    fun resetConnectWedgeStreak() {
        connectWedgeStreakFlow.value = 0
    }

    private val transferWedgeStreakFlow = MutableStateFlow(0)

    /** How many BLE pulls in a row have failed with no pull succeeding between. The connect streak above cannot see this
     *  wedge: field-measured 2026-12-11/12, every visit's DeviceInfo read succeeded (resetting that streak) and then its
     *  CONTROL write failed, for hours, so neither streak nor the scan-staleness check ever reached its threshold while
     *  nothing at all reached the web app. Fed from [recordTransferOutcome]; read by [PeripheralSyncService]'s watchdog. */
    val transferWedgeStreak: StateFlow<Int> = transferWedgeStreakFlow.asStateFlow()

    private val lastTransferSuccessByPeer = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Records whether one pull from [peer] (a stable device id; after its DeviceInfo read had already succeeded) completed.
     *
     *  A failure only counts toward [transferWedgeStreak] if no OTHER peer completed a pull within
     *  [MuleTuning.TRANSFER_OTHER_PEER_SUCCESS_WINDOW] ([failureIndicatesStackWedge]): a wedged Bluetooth stack fails every
     *  peer, so one peer failing while another is being served is that peer's fault (out of range, its own stack in
     *  trouble), not this phone's. Measured 2026-12-15: a leaf whose GATT slots were exhausted failed every pull for hours
     *  while the other leaf's pulls kept working, and the mule's watchdog restarted its own healthy `:ble` twice for it. */
    fun recordTransferOutcome(succeeded: Boolean, peer: String) {
        val now = System.currentTimeMillis()
        if (succeeded) {
            lastTransferSuccessByPeer[peer] = now
            transferWedgeStreakFlow.value = 0
        } else if (failureIndicatesStackWedge(peer, now, lastTransferSuccessByPeer)) {
            transferWedgeStreakFlow.value = nextConnectWedgeStreak(transferWedgeStreakFlow.value, false)
        }
        if (succeeded) {
            lastTransferSucceededAtMillis = now
            // Whatever the operator was told about a stuck adapter no longer holds once data is flowing again.
            bluetoothStuckWarningFlow.value = null
        }
    }

    /** When a pull last completed — the watchdog's evidence that a `:ble` restart (or adapter reset) cured a transfer wedge. */
    @Volatile
    var lastTransferSucceededAtMillis: Long? = null
        private set

    /** When a BLE central connect last succeeded — the same evidence for a connect wedge. */
    @Volatile
    var lastConnectSucceededAtMillis: Long? = null
        private set

    private val bluetoothAdapterResetCountFlow = MutableStateFlow(0)

    /** How many times the watchdog has switched the Bluetooth adapter off and on this session (see
     *  [mobile.racemaster.mule.shouldResetBluetoothAdapter]). Shown by [BleAutoRecoveryStatusLine]. */
    val bluetoothAdapterResetCount: StateFlow<Int> = bluetoothAdapterResetCountFlow.asStateFlow()

    @Synchronized
    fun recordBluetoothAdapterReset() {
        bluetoothAdapterResetCountFlow.value += 1
    }

    private val bluetoothStuckWarningFlow = MutableStateFlow<String?>(null)

    /** Set when the watchdog decided the adapter needs a reset but the OS refused it (Android 13+ forbids apps doing so), so the
     *  operator has to switch Bluetooth off and on by hand. Cleared when a pull next succeeds. */
    val bluetoothStuckWarning: StateFlow<String?> = bluetoothStuckWarningFlow.asStateFlow()

    fun recordBluetoothResetRefused() {
        bluetoothStuckWarningFlow.value = "Bluetooth looks stuck — switch it off and on in the phone's settings"
    }

    /** Called once the watchdog has acted on the streak, so the rebound subprocess starts counting from zero. */
    fun resetTransferWedgeStreak() {
        transferWedgeStreakFlow.value = 0
    }

    private val bleAutoRecoveryCountFlow = MutableStateFlow(0)

    /** How many times this session [PeripheralSyncService]'s BLE-wedge watchdog has
     *  self-destructed and let the `:ble` subprocess rebind — see that function's own doc.
     *  Starts at 0 (never shown) and only ever increases; read by
     *  [mobile.racemaster.platformstatus.BleAutoRecoveryStatusLine], which (per the plan this
     *  replaces the old confirm-dialog with) only shows anything once this is positive — the
     *  recovery itself needs no operator action, so there's nothing to ask before it happens,
     *  only a passive record that it did. */
    val bleAutoRecoveryCount: StateFlow<Int> = bleAutoRecoveryCountFlow.asStateFlow()

    @Synchronized
    fun recordBleAutoRecovery() {
        bleAutoRecoveryCountFlow.value += 1
    }

    // See ConnectHealth's own doc for what this is tracking and why. A plain list of records,
    // not a StateFlow of the raw attempts themselves — only the derived ConnectHealth snapshot
    // needs to be observable; the rolling window itself is purely internal bookkeeping.
    // peerLabel (a device name, falling back to its raw BLE address/key if unresolved — see
    // this function's own callers) is what dominantFailurePeerName is computed from below.
    private data class ConnectAttemptRecord(val atMillis: Long, val succeeded: Boolean, val peerLabel: String)

    @Volatile
    private var connectAttempts: List<ConnectAttemptRecord> = emptyList()
    private val connectHealthFlow = MutableStateFlow(ConnectHealth())

    val connectHealth: StateFlow<ConnectHealth> = connectHealthFlow.asStateFlow()

    /** Records the outcome of one BLE central connect attempt against [peerLabel] — see
     *  [ConnectHealth]'s own doc for what "one attempt" means here and why it's counted
     *  regardless of which peer it was against, and [ConnectHealth.dominantFailurePeerName]'s
     *  own doc for what [peerLabel] itself is used for. */
    @Synchronized
    fun recordConnectAttempt(succeeded: Boolean, peerLabel: String) {
        connectAttempts = (connectAttempts + ConnectAttemptRecord(System.currentTimeMillis(), succeeded, peerLabel))
            .takeLast(PlatformStatusTuning.CONNECT_HEALTH_WINDOW)
        connectHealthFlow.value = ConnectHealth(
            recentAttempts = connectAttempts.size,
            recentSuccesses = connectAttempts.count { it.succeeded },
            oldestAttemptAtMillis = connectAttempts.firstOrNull()?.atMillis,
            dominantFailurePeerName = dominantFailurePeer(connectAttempts.filterNot { it.succeeded }.map { it.peerLabel }),
        )
        connectWedgeStreakFlow.value = nextConnectWedgeStreak(connectWedgeStreakFlow.value, succeeded)
        if (succeeded) lastConnectSucceededAtMillis = System.currentTimeMillis()
    }

    private companion object {
    }
}

/** The single peer responsible for most of [recentFailurePeerLabels] (one entry per failed
 *  connect attempt currently in the window, in [BluetoothStateRepository.recordConnectAttempt]'s
 *  own recording order), or null when no one peer dominates — see
 *  [ConnectHealth.dominantFailurePeerName]'s own doc for why this distinction matters. Pulled
 *  out as its own pure top-level function, matching MuleSyncEngine.kt's own shouldConnect
 *  precedent (see that function's own doc), so this decision is directly testable without any
 *  BLE plumbing. */
internal fun dominantFailurePeer(recentFailurePeerLabels: List<String>): String? {
    if (recentFailurePeerLabels.size < PlatformStatusTuning.DOMINANT_FAILURE_MIN_COUNT) return null
    val (peer, count) = recentFailurePeerLabels.groupingBy { it }.eachCount().maxByOrNull { it.value } ?: return null
    return peer.takeIf { count >= recentFailurePeerLabels.size * PlatformStatusTuning.DOMINANT_FAILURE_FRACTION }
}

/** The next value of [BluetoothStateRepository.connectWedgeStreak]: 0 after any success, one
 *  higher than [current] after a failure. Deliberately a strict, unbroken streak rather than
 *  [ConnectHealth.isStruggling]'s windowed rate — that one is tuned to tolerate ordinary
 *  RF-driven flakiness (real successes interleaved with real failures; confirmed in the field,
 *  one phone saw a 76% success rate despite constant churn against one-off addresses) and exists
 *  to give an *operator* a "this phone's radio might be bad, try a different Mule" hint. This one
 *  exists to give the watchdog a near-certain signal that nothing is getting through at all —
 *  confirmed in the field (device "zingy-brook", 2026-12-04) as the actual shape a stuck
 *  central-connect semaphore takes: every single connect() attempt, against dozens of different
 *  addresses over 17+ minutes, failed identically, with not one success breaking the streak. */
internal fun nextConnectWedgeStreak(current: Int, succeeded: Boolean): Int = if (succeeded) 0 else current + 1

/** Whether a failed pull from [peer] at [nowMillis] says anything about this phone's own Bluetooth stack: false when a
 *  different peer completed a pull within [MuleTuning.TRANSFER_OTHER_PEER_SUCCESS_WINDOW] (the stack demonstrably works),
 *  true otherwise (including when no other peer is known, where nothing can tell the two apart). Pure. */
internal fun failureIndicatesStackWedge(peer: String, nowMillis: Long, lastSuccessByPeer: Map<String, Long>): Boolean =
    lastSuccessByPeer.none { (other, at) ->
        other != peer && nowMillis - at <= MuleTuning.TRANSFER_OTHER_PEER_SUCCESS_WINDOW.inWholeMilliseconds
    }
