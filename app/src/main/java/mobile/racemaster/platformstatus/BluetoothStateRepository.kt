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
import mobile.racemaster.ble.ScanStallHold
import mobile.racemaster.mule.AckPayload
import mobile.racemaster.mule.DiscoveredDevice
import mobile.racemaster.mule.MulePullClient
import mobile.racemaster.mule.MuleRepository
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
     *  Covers both: (1) any central (an ordinary Mule phone or the web app alike — unlike
     *  [lastWebAppSeenAtMillis], this is never scoped to one identified address) reading this
     *  device's own DEVICE_INFO characteristic while THIS device is the peripheral, and (2) this
     *  device successfully reading a peer's DEVICE_INFO while acting as the central itself (see
     *  [MuleRepository.readDeviceInfo]'s own call to [recordPolled]) — confirmed in the field as
     *  a real asymmetry otherwise: a device that only ever pulls (never gets polled) used to show
     *  a permanent "never" here despite actively, successfully exchanging data the other way,
     *  e.g. the puller's own side of a Count Mode same-mode peer pairing. What lets a Time/Bibs/
     *  CP phone show the operator a plain timestamp to judge BT aliveness by eye, the same way
     *  [lastWebAppSeenAtMillis] already lets Mule Mode judge the web app specifically (see that
     *  field's own doc for why a plain timestamp, not a computed live "stopped" state, is this
     *  app's established way of surfacing this). */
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
    fun recordScanSilenceEnded(denseBefore: Boolean) = scanStallHold.silenceEnded(System.currentTimeMillis(), denseBefore)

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

    // Identified by either PullRequest.isSink or AckPayload.isSink (see recordWebAppSeen/
    // recordWebAppPush) — both are set only by the racemaster web app's own BLE client, never
    // by an ordinary phone-to-phone Mule. Reassigned to whichever address most recently
    // self-identified, so a browser reconnecting under a rotated MAC address (Web Bluetooth
    // periodically rotates it) is followed rather than left pointing at a now-stale address.
    @Volatile
    private var webAppAddress: String? = null

    private val lastWebAppSeenAtMillisFlow = MutableStateFlow<Long?>(null)

    /** Null until the web app has identified itself at least once this process's life (see
     *  [recordWebAppSeen]); the timestamp of the most recent contact after that. Bumped on
     *  every poll tick regardless of whether it turned up new data — the web app's own
     *  `pullFromConnectedPhone` writes a self-identifying PullRequest.isSink on every single
     *  tick, whether or not anything ends up being pulled (see [recordWebAppSeen]'s own doc) —
     *  unlike [lastWebAppPushedAtMillis] below, which only bumps when something actually went
     *  out. Mirrors [DiscoveredDevice.lastReachableAtMillis]'s own "successful contact, not
     *  necessarily new data" role for a nearby device row. */
    val lastWebAppSeenAtMillis: StateFlow<Long?> = lastWebAppSeenAtMillisFlow.asStateFlow()

    private val lastWebAppPushedAtMillisFlow = MutableStateFlow<Long?>(null)

    /** Null until this device's own data has actually reached a Bluetooth-connected sink
     *  (currently only ever the racemaster web app's own BLE client, identified by
     *  [AckPayload.isSink] — see its own doc) at least once this process's life; the timestamp
     *  of the most recent one after that. Named from this device's own point of view — the web
     *  app's `pullFromConnectedPhone` is doing the pulling on its end, but from here it's this
     *  device pushing its own data out, the same direction [MuleRepository.lastPushAttemptAtMillis]
     *  names for the server. Mirrors [DiscoveredDevice.lastPulledAtMillis]'s own role for a
     *  nearby device row (that one *is* named from a pull's own point of view, since that's
     *  genuinely this device pulling from someone else). */
    val lastWebAppPushedAtMillis: StateFlow<Long?> = lastWebAppPushedAtMillisFlow.asStateFlow()

    /** Called on every CONTROL write, from any central, with that request's own
     *  [PullRequest.isSink] — true only for the racemaster web app's own BLE client, and
     *  present on every single poll tick regardless of whether anything ends up being pulled
     *  (see that field's own doc for why this exists at all: without it, [address] could only
     *  ever be identified via [recordWebAppPush], which the web app skips entirely whenever it
     *  has nothing new to ack — leaving this permanently "never" for a phone that simply has no
     *  fresh data to push, even while the web app keeps polling it fine every few seconds).
     *  [isSink] true (re-)identifies [address] as the web app's own for future calls (covering
     *  a browser reconnecting under a rotated MAC address) and always bumps
     *  [lastWebAppSeenAtMillis]; false only bumps it if [address] was already identified — an
     *  ordinary phone-to-phone Mule's own PullRequest, which never sets isSink, must never bump
     *  this at all. */
    fun recordWebAppSeen(address: String, isSink: Boolean) {
        if (isSink) webAppAddress = address
        if (address != webAppAddress) return
        lastWebAppSeenAtMillisFlow.value = System.currentTimeMillis()
    }

    /** Called on every ack a connected central identifies itself as a genuine sink with (see
     *  [AckPayload.isSink]) — the racemaster web app's own `sendSinkAck` only ever writes one
     *  when it actually has new lines to report (an empty batch never reaches the wire — see
     *  its own doc), so every call here is itself proof this device's data genuinely reached
     *  it, with no separate "was it actually non-empty" check needed. Also (re-)identifies
     *  [address] as the web app's own, the same as a [PullRequest.isSink] CONTROL write does
     *  (see [recordWebAppSeen]) — redundant in the common case (the same tick's own CONTROL
     *  write already did this), but a useful backstop if that field is ever missing (an older
     *  build of the web app). */
    fun recordWebAppPush(address: String) {
        webAppAddress = address
        val now = System.currentTimeMillis()
        lastWebAppSeenAtMillisFlow.value = now
        lastWebAppPushedAtMillisFlow.value = now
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
