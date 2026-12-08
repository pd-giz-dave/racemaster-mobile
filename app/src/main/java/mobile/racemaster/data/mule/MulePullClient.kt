package mobile.racemaster.data.mule

import android.os.ParcelUuid
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import mobile.racemaster.data.ble.AdvertisementDto
import mobile.racemaster.data.ble.BLE_WRITE_TYPE_WITH_RESPONSE
import mobile.racemaster.data.ble.BleSubprocessConnection
import mobile.racemaster.data.ble.BleTuning
import mobile.racemaster.data.ble.ConnectResultDto
import mobile.racemaster.data.ble.ScanHealthCounter
import mobile.racemaster.data.ble.ScanHealthEvent
import mobile.racemaster.data.ble.ScanModeDemand
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** BLE central: scans for [MuleGattProfile.SERVICE_UUID], connects to a nearby Time/Bibs/Mule
 *  phone, and pulls whatever unsynced records it's holding. */
@OptIn(ExperimentalCoroutinesApi::class)
class MulePullClient(
    private val bleConnectionLog: BleConnectionLog,
    private val bluetoothStateRepository: BluetoothStateRepository,
    private val bleSubprocessConnection: BleSubprocessConnection,
) {
    // encodeDefaults = true — see PeripheralSyncService's own doc on its identically-configured
    // Json instance for why a default-valued field (e.g. AckPayload.isSink, PullRequest's null
    // origin fields) must not be silently omitted from the wire payload just because it
    // happens to equal its Kotlin default.
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    // The real Scanner/ScanSettings setup (unfiltered-at-the-Scanner-level, SCAN_MODE_BALANCED,
    // two pre-built Scanners for an immediate low-latency/balanced mode switch) now lives in
    // BleHardwareService, which owns the only real Kable Scanner left in the app — see that
    // class's own doc for the field evidence behind all of it (false-negative service-UUID
    // filtering on budget chipsets, scan/advertise/GATT-server radio contention, the
    // accepted-for-now trade-off behind going no lower than BALANCED). This file just remembers
    // the desired mode — see desiredLowLatencyScanning/setLowLatencyScanning below — and reacts
    // to whatever BleSubprocessConnection.scanEvents() delivers across the process boundary.
    private val scanModeDemand = ScanModeDemand()
    private val desiredLowLatencyScanning = MutableStateFlow(false)

    /** Registers [owner]'s want for the underlying native scan to run at full duty (LOW_LATENCY) or
     *  not — it runs at full duty while any owner wants it. Forwarded immediately to
     *  BleHardwareService's own `desiredLowLatencyScanning`, which live-swaps which Scanner backs
     *  whichever scan session [scanEvents] currently has running, with no restart needed on this
     *  side — see [BleSubprocessConnection.setLowLatencyScanning]'s own doc. Affects every consumer
     *  of [scanForAdvertisements] too — there is only one physical radio/one native scan session to
     *  share, so this can't be scoped to "just the Mule-relevant part" of what's currently being
     *  scanned for. The want is also remembered here and handed to every fresh scan session (see
     *  [sharedAdvertisements]), so a request made while the BLE process was away, or a scan
     *  restarted since, still comes up in the right mode. */
    fun setLowLatencyScanning(owner: String, lowLatency: Boolean) {
        val wanted = scanModeDemand.set(owner, lowLatency)
        desiredLowLatencyScanning.value = wanted
        bleSubprocessConnection.setLowLatencyScanning(wanted)
    }

    // Everything this used to guard directly — the Peripheral-reuse cache, the held-connection
    // reuse optimization, the per-address Mutex, the central-connect Semaphore, and
    // connectOrEvict/evictAfterFailedConnect's own eviction logic — now lives inside
    // BleHardwareService, spanning the connect→operate→disconnect sequence across however many
    // separate IPC calls that sequence now takes (see BleSubprocessConnection.connect's own doc
    // for how a lock spanning several Binder calls, instead of one Kotlin withLock block, works).
    // [connectTo] and [endConnection] below are this file's whole remaining interface to that —
    // every read/write/observe helper after them just assumes a connection is already open for
    // the address it's given.

    /** Connects to [advertisement] — composite connect + MTU negotiation + held-connection reuse,
     *  all performed by [BleHardwareService] (mirrors this file's former in-process
     *  `connectOrEvict`). Always pairs with an eventual [endConnection] call once the caller is
     *  done — see that function's own doc. Throws [MulePhaseTimeoutException] if the whole call
     *  (the defense-in-depth outer bound — BleHardwareService's own inner CONNECT_TIMEOUT is what
     *  actually bounds the native connect attempt and reports a clean failure in the ordinary
     *  case) doesn't resolve in time, or a plain exception carrying [ConnectResultDto.errorDescription]
     *  if the subprocess reported a genuine connect failure. */
    private suspend fun connectTo(advertisement: AdvertisementDto): ConnectResultDto {
        // Waits for the one central-connect slot HERE, before the timeout below starts. The BLE
        // process has the same single permit (see BleHardwareService.sharedConnectSemaphore) and
        // used to be where callers queued — but the outer timeout was already running by then, so a
        // call stuck behind another one's 5-16s of failed dialing timed out having never tried to
        // connect, and was logged and counted as a failed connect to its own, perfectly good,
        // address. With the wait on this side the subprocess's permit is always free when we get
        // there, and the "failed after Nms" figures are connect time only.
        val queuedAtMillis = System.currentTimeMillis()
        connectGate.acquire()
        var slotHeld = true
        try {
            val waitedMillis = System.currentTimeMillis() - queuedAtMillis
            if (waitedMillis >= CONNECT_QUEUE_LOG_THRESHOLD.inWholeMilliseconds) {
                bleConnectionLog.log("connect", "waited ${waitedMillis}ms for the connect slot: address=${advertisement.address}")
            }
            bleConnectionLog.log("connect", "attempt: address=${advertisement.address} ${describeSighting(advertisement.address)}")
            val connectStartedAtMillis = System.currentTimeMillis()
            val result = try {
                withTimeout(CONNECT_TIMEOUT + CONNECT_OUTER_SLACK) { bleSubprocessConnection.connect(advertisement.address) }
            } catch (e: TimeoutCancellationException) {
                bleConnectionLog.warn("connect", "failed after ${System.currentTimeMillis() - connectStartedAtMillis}ms: address=${advertisement.address} error=$e")
                throw MulePhaseTimeoutException("connecting", e)
            }
            if (!result.success) {
                bleConnectionLog.warn("connect", "failed after ${System.currentTimeMillis() - connectStartedAtMillis}ms: address=${advertisement.address} error=${result.errorDescription}")
                throw IllegalStateException(result.errorDescription ?: "connect failed: address=${advertisement.address}")
            }
            bleConnectionLog.log("connect", "connected after ${System.currentTimeMillis() - connectStartedAtMillis}ms: address=${advertisement.address}")
            noteAddressUsed(advertisement.address)
            // The slot now belongs to the connection, like the BLE process's own permit: endConnection
            // releases it, and every caller pairs a successful connectTo with an endConnection.
            slotHeld = false
            return result
        } finally {
            if (slotHeld) connectGate.release()
        }
    }

    // The one central-connect slot, mirroring BleHardwareService's own (single-permit) semaphore —
    // held from a connectTo that gets as far as trying until its connection ends (endConnection) or
    // the connect fails.
    private val connectGate = Semaphore(1)

    // When each BLE address was last successfully connected to or finished with. A phone's
    // advertising address changes as a side effect of every inbound connection (confirmed from an
    // HCI trace: the stack re-enables its advertising set right after each connection completes and
    // the controller then advertises under a fresh private address — one rotation per connection,
    // nothing the app does), so an address we've connected to is dead as soon as that link goes away.
    // Dialing it again then fails after ~5s ("Disconnect detected"), three times per call. See
    // [isAddressSpent] and [awaitUnspentAdvertisement].
    private val addressLastUsedAtMillis = ConcurrentHashMap<String, Long>()

    // Addresses that turned out to still work when dialed after being treated as spent — a peer that
    // doesn't rotate — so later calls to them skip the wait.
    private val addressesKnownStable: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // Last advertisement heard per address (time, connectable flag, signal), only so each dial can
    // log how fresh and how connectable its target looked — the evidence for "was this dial ever
    // able to work". Bounded like the other per-address maps.
    private data class Sighting(val atMillis: Long, val connectable: Boolean?, val rssi: Int)
    private val lastSightingByAddress = ConcurrentHashMap<String, Sighting>()

    private fun noteSighting(advertisement: AdvertisementDto) {
        val now = System.currentTimeMillis()
        lastSightingByAddress[advertisement.address] = Sighting(now, advertisement.isConnectable, advertisement.rssi)
        if (lastSightingByAddress.size > ADDRESS_HISTORY_MAX) {
            lastSightingByAddress.entries.removeIf { now - it.value.atMillis > ADDRESS_HISTORY_TTL_MILLIS }
        }
    }

    private fun describeSighting(address: String): String {
        val s = lastSightingByAddress[address] ?: return "lastHeard=never"
        return "lastHeardAgo=${System.currentTimeMillis() - s.atMillis}ms connectable=${s.connectable} rssi=${s.rssi}"
    }

    private fun noteAddressUsed(address: String) {
        val now = System.currentTimeMillis()
        addressLastUsedAtMillis[address] = now
        if (addressLastUsedAtMillis.size > ADDRESS_HISTORY_MAX) {
            addressLastUsedAtMillis.entries.removeIf { now - it.value > ADDRESS_HISTORY_TTL_MILLIS }
        }
    }

    // When a whole dial of each address last failed. A dial that failed is probably to an address the
    // peer has abandoned, and the next call that is handed the same stale address (a caller's
    // snapshot of the peer, taken before the failure) should start from the newer one rather than
    // spend another ~5s finding that out.
    private val addressFailedAtMillis = ConcurrentHashMap<String, Long>()

    private fun noteAddressFailed(address: String) {
        val now = System.currentTimeMillis()
        addressFailedAtMillis[address] = now
        if (addressFailedAtMillis.size > ADDRESS_HISTORY_MAX) {
            addressFailedAtMillis.entries.removeIf { now - it.value > ADDRESS_HISTORY_TTL_MILLIS }
        }
    }

    private fun failedRecently(address: String): Boolean =
        addressFailedAtMillis[address]?.let { System.currentTimeMillis() - it < FAILED_ADDRESS_WINDOW.inWholeMilliseconds } == true

    private fun isSpent(address: String, reuseWindow: Duration = SPENT_ADDRESS_REUSE_WINDOW): Boolean =
        address !in addressesKnownStable &&
            (isAddressSpent(addressLastUsedAtMillis[address], System.currentTimeMillis(), reuseWindow.inWholeMilliseconds) ||
                failedRecently(address))

    /** Drops the idle link kept open to [address] (see [endConnection]) — for a caller that has
     *  held one open across calls on purpose (see readDeviceInfo's `reuseWindow`) and is done with
     *  it. Only for a link nobody is using: it ends whatever connection exists for the address. */
    suspend fun releaseHeldLink(address: String) {
        bleSubprocessConnection.cancelConnection(address)
    }

    /** Ends a connection opened by a prior successful [connectTo] — [succeeded] distinguishes a
     *  clean return (held open for a possible next caller to reuse, exactly like this file's
     *  former in-process `heldConnection`) from any other exit, cancellation included (actually
     *  disconnected and evicted, exactly like this file's former `evictAfterFailedConnect`) — see
     *  [BleSubprocessConnection.disconnect]/[BleSubprocessConnection.cancelConnection]'s own docs. */
    private suspend fun endConnection(advertisement: AdvertisementDto, succeeded: Boolean) {
        try {
            if (succeeded) {
                noteAddressUsed(advertisement.address)
                bleSubprocessConnection.disconnect(advertisement.address)
            } else {
                bleSubprocessConnection.cancelConnection(advertisement.address)
            }
        } finally {
            connectGate.release()
        }
    }

    /** Connects to [advertisement] (via [connect], [connectTo] by default), runs [block] on that
     *  connection, then ends it with [endConnection] — `succeeded` only when [block] returned
     *  normally, so any exception, cancellation included, takes the evict path. This is the one
     *  place that pairing lives: every operation in this file used to hand-write the
     *  connect / `var succeeded = false` / `try … succeeded = true … finally endConnection`
     *  sequence, where forgetting the `succeeded = true` silently evicts a good connection.
     *  Inline so [block] can `return` from its caller. */
    private suspend inline fun <T> withConnection(
        advertisement: AdvertisementDto,
        block: suspend (ConnectResultDto) -> T,
    ): T = withConnection(advertisement, { connectTo(advertisement) }, block)

    /** As above, with a caller-supplied [connect] — for the one caller that tags a connect-phase
     *  timeout differently from an operation-phase one. */
    private suspend inline fun <T> withConnection(
        advertisement: AdvertisementDto,
        connect: suspend () -> ConnectResultDto,
        block: suspend (ConnectResultDto) -> T,
    ): T {
        val connected = connect()
        var succeeded = false
        try {
            val result = block(connected)
            succeeded = true
            return result
        } finally {
            endConnection(advertisement, succeeded)
        }
    }

    // Temporary/diagnostic — added while chasing a peer that never resolves out of
    // "Discovering…" (or never appears at all) despite both ends' own advertising/scanning
    // otherwise looking healthy. Logs every distinct BLE address seen at all (once each, not
    // per-callback — this scan is unfiltered at the OS level, see scanForDevices' own doc, so
    // logging every callback would mean logging every ambient BLE device in range on every
    // ~scan interval) so a peer that never even reaches the SERVICE_UUID filter below is
    // distinguishable from one that's seen but doesn't match it — those are different bugs
    // (nothing physically arriving vs. a filter/payload mismatch) that otherwise look identical
    // from MuleSyncEngine's side (a device that just never shows up).
    private val loggedRawAddresses = Collections.synchronizedSet(mutableSetOf<String>())

    // Outlives any single collector — scanForDevices (Mule's own device discovery) and
    // scanForAdvertisements (BeaconScanEngine/IdentifyFobScreen, see docs/beacon-detection-plan.md
    // §2's own "key architectural call") both need to consume the *same* underlying native scan
    // registration rather than each opening their own via a second Kable Scanner, since a second
    // independent android.bluetooth.le.BluetoothLeScanner.startScan() registration risks exactly
    // the cheap/old-chipset scan+advertise+GATT-server radio contention this file's own doc
    // already documents (see its class-level comment). shareIn's WhileSubscribed keeps the real
    // scan torn down whenever nothing downstream is collecting, same lifecycle scanner.advertisements
    // itself would have had with a single direct collector; replay=0 means a brand-new collector
    // only ever sees adverts from the moment it starts collecting, not ones from before.
    // Confirmed in the field as a real, app-crashing gap: Kable's own advertisements flow throws
    // UnmetRequirementException if the OS Bluetooth radio is off — not only on first subscription
    // (a fresh phone whose Bluetooth was never turned on), but also mid-stream, the moment the
    // radio goes off while this flow is already collecting — and that throw happens inside
    // shareIn's own upstream collector, which runs in *this* scope, not in whichever downstream
    // caller's scope/try-catch subscribed to sharedAdvertisements.
    //
    // retryWhen below is what actually recovers from this now — confirmed in the field as the
    // missing piece: every current caller (MuleSyncEngine/PeerSyncEngine/BeaconScanEngine) checks
    // BluetoothStateRepository.isEnabled() before ever subscribing, which prevents the *initial*
    // crash, but does nothing for the OS radio going off mid-scan, after those checks already
    // passed. Without retryWhen, that throw completes shareIn's upstream collecting coroutine
    // *permanently* — shareIn only relaunches it on a genuine 0-to-1 subscriber transition, which
    // never happens again for these process-lifetime engines (their own `if already active,
    // return` guards see their `.collect{}` call as still "running" forever, since a SharedFlow
    // whose only writer died doesn't complete or throw downstream, it just stops emitting,
    // silently, for good). The result isn't a crash — it's worse: every nearby beacon and peer
    // silently stops being seen, with nothing on screen to suggest why, until the app is
    // force-stopped and reopened. retryWhen keeps the upstream itself alive indefinitely instead,
    // so turning Bluetooth back on recovers scanning for every subscriber automatically, with no
    // engine-side change needed.
    private val scanExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e(TAG, "Uncaught exception in shared BLE scan — swallowed to avoid crashing the app", throwable)
    }
    private val scanScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + scanExceptionHandler)

    // The real Kable Scanners/flatMapLatest-between-them this used to collect directly now live
    // in BleHardwareService's own process — see that class's own doc. scanEvents(...) re-invoked
    // (a fresh requestId, the current desiredLowLatencyScanning) on every genuine 0-to-1
    // re-subscription below is what starts/stops the real native scan now, exactly matching the
    // lifecycle a direct Scanner().advertisements collector would have had; BleSubprocessConnection's
    // own retryWhen-equivalent inside BleHardwareService handles the routine
    // UnmetRequirementException case invisibly now (see its own doc) — the retryWhen here instead
    // covers this *connection* breaking (e.g. the subprocess dying mid-scan), re-subscribing to
    // scanEvents() fresh once BleSubprocessConnection has rebound.
    // Per-interval counts for the periodic scan-health log line — see [ScanHealthCounter].
    // scanUpstreamActive is true only while the shared scan is running (it has subscribers).
    private val scanUpstreamActive = java.util.concurrent.atomic.AtomicBoolean(false)
    private val scanHealth = ScanHealthCounter()

    // `flow {}` so every (re)subscription — the first, one after WhileSubscribed let the scan lapse,
    // one after the BLE process died — starts the scan in the mode wanted at that moment. Evaluating
    // desiredLowLatencyScanning once, here, froze it at false: every fresh scan session then reset the
    // BLE process to balanced while this side still believed it had asked for full duty (seen live:
    // paired count phones scanning at 25% duty).
    private val sharedAdvertisements: SharedFlow<AdvertisementDto> =
        flow { emitAll(bleSubprocessConnection.scanEvents(desiredLowLatencyScanning.value)) }
            .onEach { advertisement ->
                noteSighting(advertisement)
                scanHealth.record(
                    System.currentTimeMillis(), advertisement.address,
                    ParcelUuid(MuleGattProfile.SERVICE_UUID) in advertisement.uuids,
                )
                // Dedupe-for-logging only, but BLE private addresses rotate, so left alone this
                // grows for as long as the process lives; starting over just re-logs a few.
                if (loggedRawAddresses.size > ADDRESS_SET_MAX) loggedRawAddresses.clear()
                if (loggedRawAddresses.add(advertisement.address)) {
                    Log.d(
                        TAG,
                        "raw scan result (first sighting): address=${advertisement.address} " +
                            "name=${advertisement.name} rssi=${advertisement.rssi} uuids=${advertisement.uuids} " +
                            "hasServiceUuid=${ParcelUuid(MuleGattProfile.SERVICE_UUID) in advertisement.uuids}",
                    )
                }
            }
            .retryWhen { cause, _ ->
                if (cause is CancellationException) throw cause
                Log.w(TAG, "shared BLE scan connection failed — retrying", cause)
                delay(SCAN_RETRY_DELAY)
                true
            }
            .onStart { scanUpstreamActive.set(true) }
            .onCompletion { scanUpstreamActive.set(false) }
            .shareIn(scanScope, SharingStarted.WhileSubscribed(stopTimeoutMillis = 2_000L), replay = 0)

    init {
        // What the BLE process reports about the RAW scan — it drops everything that isn't ours before
        // forwarding (see ScanForwardFilter), so this process can no longer judge scan health, or spot
        // a stall, from the results that reach it. Collected for the life of this client, not only
        // while the scan has subscribers: the events simply stop when no scan is running.
        scanScope.launch {
            bleSubprocessConnection.scanHealthEvents.collect { event ->
                when (event) {
                    // See BluetoothStateRepository.lastScanResultAtMillis's own doc: proof the native
                    // scan is delivering anything at all, ours or not.
                    is ScanHealthEvent.Stats -> {
                        scanHealth.recordRaw(event.rawResults)
                        if (event.rawResults > 0) bluetoothStateRepository.recordScanActivity()
                    }
                    ScanHealthEvent.StallStarted -> bluetoothStateRepository.recordScanStallStarted()
                    is ScanHealthEvent.SilenceEnded -> {
                        bluetoothStateRepository.recordScanSilenceEnded(event.denseBefore)
                        // Every silence of a few seconds — see ScanStallTracker for the pattern this
                        // exists to pin down. denseBefore=true is the abrupt-cut signature.
                        bleConnectionLog.warn("scan-stall", "no scan results for ${event.silentMillis}ms; denseBefore=${event.denseBefore}")
                    }
                    ScanHealthEvent.SubprocessRestarted -> bluetoothStateRepository.recordScanSubprocessRestarted()
                }
            }
        }
        // The health line is on a timer, not driven by results: the failure it exists to expose is
        // results stopping, which a per-result log could never show.
        scanScope.launch {
            while (true) {
                delay(SCAN_HEALTH_LOG_INTERVAL)
                if (scanUpstreamActive.get()) {
                    bleConnectionLog.log("scan-health", scanHealth.summarizeAndReset(System.currentTimeMillis()))
                }
            }
        }
    }

    fun scanForDevices(): Flow<AdvertisementDto> =
        sharedAdvertisements.filter { advertisement -> ParcelUuid(MuleGattProfile.SERVICE_UUID) in advertisement.uuids }

    /** Narrower than [scanForDevices] — only advertisements carrying
     *  [MuleGattProfile.MULE_MODE_MARKER_SERVICE_UUID], i.e. only devices with Mule syncing
     *  itself turned on (see that UUID's own doc), not every Time/Bibs/Mule phone running this
     *  app. Scan-only, no GATT connect — cheap enough for a screen like Mode Picker to subscribe
     *  to just for "is a Mule nearby" feedback. */
    fun scanForMules(): Flow<AdvertisementDto> =
        sharedAdvertisements.filter { advertisement -> ParcelUuid(MuleGattProfile.MULE_MODE_MARKER_SERVICE_UUID) in advertisement.uuids }

    /** Unfiltered fan-out of the exact same underlying scan [scanForDevices] uses — for a
     *  downstream consumer that needs to see every nearby advertisement, not just this app's own
     *  Mule-service-UUID ones (e.g. a DX-CP27 race beacon's device-name advert — see
     *  [mobile.racemaster.data.beacon.BeaconScanDecoder]). See [sharedAdvertisements]'s own doc
     *  for why this shares one scan rather than opening a second. */
    fun scanForAdvertisements(): Flow<AdvertisementDto> = sharedAdvertisements

    /** Cheap, non-authoritative identity hint read straight off [advertisement]'s scan-response
     *  manufacturer data — no BLE connect involved (pure byte parsing of data already delivered
     *  by [scanForDevices]'s own scan callback). See [MuleSyncEngine]'s connect-gating logic for
     *  why this exists: deciding whether a real, expensive [readDeviceInfo] connect is even
     *  worth attempting. Null whenever nothing usable was advertised (missed scan window, a
     *  peer running an older build that predates this payload, or this scan simply not carrying
     *  a scan response at all) — every caller treats that exactly like "unknown," never as a
     *  signal on its own. */
    fun decodeAdvertisedIdentity(advertisement: AdvertisementDto): MuleGattProfile.AdvertisedIdentity? =
        MuleGattProfile.decodeAdvertisedIdentity(advertisement.manufacturerDataByCompanyId[MuleGattProfile.ADVERTISING_MANUFACTURER_ID])

    // The connect phase, the read phase, and (when present) each ack-write batch each get
    // their own independent timeout budget via connectOrEvict/READ_TIMEOUT/ACK_WRITE_TIMEOUT,
    // rather than one shared CONNECT_TIMEOUT covering all of them together — confirmed in the
    // field as a real, self-inflicted regression from an earlier version of this function that
    // *did* share one combined budget: adding the optional ack write on top of connect+read
    // pushed the combined total past CONNECT_TIMEOUT on a marginal link often enough that even
    // the plain read (which used to succeed here reliably on its own, in well under
    // CONNECT_TIMEOUT) started failing 100% of the time too, just from sharing a clock with a
    // step that hadn't even been added yet when that budget was originally sized. Each phase
    // failing (or not) on its own genuine merits, independently, is what a device with a
    // basically-fine connect but an occasionally-slow read (or vice versa) actually needs.
    //
    // [sinkConfirmedOrigins] (default empty — every existing caller's own behavior is
    // unchanged) lets a caller that's about to connect anyway for a routine DeviceInfo refresh
    // also deliver an already-owed confirmation in that exact same connection, instead of a
    // separate relayConfirmationOnly call reconnecting moments later. That separate-reconnect
    // shape was tried first and confirmed in the field as a *different* 100%-reproducible
    // failure against a real device: this same readDeviceInfo connect, immediately followed by
    // a fresh relayConfirmationOnly connect to the identical peripheral moments later, failed at
    // the connect step every single time (always right at CONNECT_TIMEOUT) even though this
    // read's own connect kept succeeding fast and reliably — some BLE stacks evidently can't
    // (or won't) accept a second incoming connection from the same central right after the
    // previous one from it just disconnected. Doing both under the one connection this pairs
    // into sidesteps that regardless of its exact cause. [pullerDeviceId] is required whenever
    // [sinkConfirmedOrigins] is non-empty (asserted, not silently ignored, so a caller
    // wiring this up wrong fails loudly rather than the confirmation silently never going out).
    // Retries the whole connect+read(+ack) sequence a couple of times, in-line, before this
    // call gives up — this is the read MuleSyncEngine's markUnreachable reacts to, and without
    // any retry a single transient failure (one dropped ATT response, one busy radio moment)
    // costs a full MuleSyncEngine.VERIFY_INTERVAL (60s) wait for the next attempt, and three
    // such single-shot misses in a row (~3 minutes) before the device is even flagged
    // unreachable. Mirrors the racemaster web app's own MulePullClient equivalent
    // (js/mule-ble.js's DEVICE_INFO_ATTEMPTS/GATT_RECONNECT_TIMEOUT_MS) — added there after
    // exactly this shape of field issue ("gatt.connect() ... reads timing out on attempt after
    // attempt") on that platform's own BLE central. READ_DEVICE_INFO_ATTEMPTS is deliberately
    // small and READ_DEVICE_INFO_RETRY_DELAY short: each attempt already carries its own
    // CONNECT_TIMEOUT+READ_TIMEOUT budget, and this whole call runs inside
    // MuleSyncEngine.pullAllVisibleDevices' connectSemaphore permit — a long retry loop here
    // would starve every other device queued behind that same tick's OVERALL_TICK_TIMEOUT.
    // Retries the connect too (not just the read) since connectOrEvict already leaves the
    // Peripheral cleanly Disconnected on failure — a fresh connect attempt is exactly as valid
    // a retry unit as a bare re-read would be, and covers a failure at either phase.
    suspend fun readDeviceInfo(
        advertisement: AdvertisementDto,
        pullerDeviceId: String? = null,
        pullerDeviceName: String = "",
        sinkConfirmedOrigins: List<AckedOrigin> = emptyList(),
        // Progress this device is holding (see ProgressRepository) that it wants to propagate on
        // to whichever peer this connection is with — piggybacked onto this same connection
        // exactly like sinkConfirmedOrigins above, and for the identical reason (see this
        // function's own doc on why a separate reconnect for that failed 100% of the time
        // against a real device). Only actually written if this read's own freshly-decoded
        // DeviceInfo.raceLabel matches [progressRaceLabel] and its own progressGeneratedAt
        // differs from [progressToDeliver]'s — see [shouldDeliverProgress] — so a peer that
        // already has the current copy, or is tracking a different race entirely, costs nothing
        // beyond the DeviceInfo read this connection was already making.
        progressToDeliver: ProgressPayload? = null,
        progressRaceLabel: String? = null,
        onConfirmationsRelayed: suspend (List<AckedOrigin>) -> Unit = {},
        // Fires (with a short, [describeConnectFailure]-style reason) whenever the best-effort
        // ack write below fails/times out — see that call site's own doc for why this can't just
        // be a Log.w the way every other best-effort fallback in this file already is: unlike
        // those, a still-broken confirmation relay is a real, ongoing field problem (TODO.md's
        // Sony-Mule report) that an operator needs some way to actually see.
        onAckFailure: suspend (String) -> Unit = {},
        // Same idea as [onAckFailure], for the progress-delivery write above.
        onProgressDeliveryFailure: suspend (String) -> Unit = {},
        // Re-consulted before every retry (not before the first attempt): returns the freshest
        // advertisement the caller now holds for this same peer, or null for "no change". A phone's
        // random BLE address rotates (typically when its last connection ends), after which the
        // address this call started with no longer exists — dialing it again just burns another
        // ~5s "Disconnect detected" per attempt, three times over, while the scan has already
        // delivered the live one. See [selectRetryAdvertisement].
        freshAdvertisement: suspend () -> AdvertisementDto? = { null },
        // Receives the advertisement this call actually connected to, once it has. That differs from
        // [advertisement] whenever a retry switched to a re-advertised address, and a caller that
        // goes on to dial the same peer again (pull, exchange) must dial THAT one: the held link is
        // on it, so a follow-up to the original address is a fresh connect to an address the peer
        // no longer uses — ~5s "Disconnect detected" each time.
        onDialed: (AdvertisementDto) -> Unit = {},
        // How long after its last use an address still counts as having a live link behind it (see
        // [isAddressSpent]). The default suits a caller that dials a peer occasionally. One that
        // exchanges with the same peer continuously (peer sync) passes a longer one so it keeps
        // reusing the link it holds, instead of dialing the peer's newer address — and so churning
        // that address — every time the link has sat idle for a few seconds.
        reuseWindow: Duration = SPENT_ADDRESS_REUSE_WINDOW,
    ): DeviceInfo {
        require(sinkConfirmedOrigins.isEmpty() || pullerDeviceId != null) {
            "pullerDeviceId is required when sinkConfirmedOrigins is non-empty"
        }
        val spent = { address: String -> isSpent(address, reuseWindow) }
        var lastError: Throwable? = null
        var target = advertisement
        for (attempt in 1..READ_DEVICE_INFO_ATTEMPTS) {
            // A retry, or a first attempt on an address already used up (see [isAddressSpent]),
            // prefers the freshest address the caller holds. And before the FIRST attempt only, if
            // all it has is a used-up address, the peer's re-advertisement is given a few seconds to
            // show up before dialing a dead one — a retry after a failed dial doesn't wait again
            // (that would turn a dead address's three ~5s attempts into three of ~9s).
            //
            // A first attempt on an address still inside the reuse window stays on it: the held
            // link is probably still up on that address (the peer re-advertises under a new one
            // after every connection, yet the link itself survives), and reusing it costs ~3ms
            // where switching to the newer address forces a fresh ~3.4s connect.
            val preferred = if (attempt > 1 || spent(target.address)) selectRetryAdvertisement(target, freshAdvertisement()) else target
            val next = awaitUnspentAdvertisement(
                current = preferred,
                fresh = freshAdvertisement,
                isSpent = spent,
                graceMillis = if (attempt == 1) SPENT_ADDRESS_GRACE.inWholeMilliseconds else 0L,
                pollMillis = SPENT_ADDRESS_POLL.inWholeMilliseconds,
            )
            if (next.address != target.address) {
                Log.w(TAG, "readDeviceInfo attempt $attempt/$READ_DEVICE_INFO_ATTEMPTS: peer re-advertised, switching address ${target.address} -> ${next.address}")
                bleConnectionLog.log(
                    "connect",
                    "switching to re-advertised address: ${target.address} -> ${next.address} " +
                        "(attempt $attempt, previous error=$lastError, old address ${describeSighting(target.address)}, " +
                        "ageSinceLastUse=${addressLastUsedAtMillis[target.address]?.let { System.currentTimeMillis() - it }}ms)",
                )
            }
            target = next
            val dialedSpent = spent(target.address)
            // Only an address spent by USE is evidence of a non-rotating peer if the dial works; one
            // that merely failed recently and then connected was a transient failure, not that.
            val dialedSpentByUse = dialedSpent && !failedRecently(target.address)
            if (dialedSpent) {
                bleConnectionLog.log("connect", "no newer address seen — dialing already-used address anyway: address=${target.address}")
            }
            val attemptStartedAtMillis = System.currentTimeMillis()
            try {
                return readDeviceInfoOnce(
                    target, pullerDeviceId, pullerDeviceName, sinkConfirmedOrigins,
                    progressToDeliver, progressRaceLabel, onConfirmationsRelayed, onAckFailure, onProgressDeliveryFailure,
                ).also {
                    val tookMillis = System.currentTimeMillis() - attemptStartedAtMillis
                    // Only the unusual ones: a healthy read on a held link is ~100ms every few seconds.
                    if (attempt > 1 || tookMillis >= SLOW_DEVICE_INFO_LOG_THRESHOLD.inWholeMilliseconds) {
                        bleConnectionLog.log("connect", "device info read ok: attempt=$attempt took=${tookMillis}ms address=${target.address}")
                    }
                    onDialed(target)
                    // It worked after all: this peer's address doesn't rotate, so don't make later
                    // calls wait for one that will never come.
                    if (dialedSpentByUse) {
                        // Bounded like the sibling address maps: a peer dropped from here only
                        // costs one wait the next time it's dialed, until it proves stable again.
                        if (addressesKnownStable.size > ADDRESS_SET_MAX) addressesKnownStable.clear()
                        addressesKnownStable.add(target.address)
                    }
                    addressFailedAtMillis.remove(target.address)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                lastError = e
                noteAddressFailed(target.address)
                // Which phase gave up (connecting / reading / acking …) and how long it ran — the
                // piece missing when a read on a held link stalled for ~10s and was then abandoned
                // for a newer address, dropping the link.
                bleConnectionLog.log(
                    "connect",
                    "device info read failed: attempt=$attempt/$READ_DEVICE_INFO_ATTEMPTS took=${System.currentTimeMillis() - attemptStartedAtMillis}ms " +
                        "address=${target.address} error=$e",
                )
                if (attempt < READ_DEVICE_INFO_ATTEMPTS) {
                    Log.w(TAG, "readDeviceInfo attempt $attempt/$READ_DEVICE_INFO_ATTEMPTS failed for address=${target.address} — retrying", e)
                    delay(READ_DEVICE_INFO_RETRY_DELAY)
                }
            }
        }
        throw lastError!!
    }

    /** Phase 3's standalone targeted-relay delivery: connects, writes [payload] to the peer's
     *  PROGRESS_CHARACTERISTIC_UUID, and disconnects — the counterpart to [readDeviceInfo]'s own
     *  piggybacked [progressToDeliver], for a case where the caller already knows exactly who
     *  this connection is with and doesn't need a fresh [DeviceInfo] read to decide anything
     *  first (see [mobile.racemaster.data.mule.MuleSyncEngine]'s own call sites: the peer is
     *  either proven to BE the payload's own target, or proven — via its own relay manifest — to
     *  be able to reach it). Shares the same connect/settle/evict machinery as every other
     *  connection this file makes (see [connectTo]/[endConnection]'s own docs) rather than a
     *  bespoke ad-hoc connect, which would risk reintroducing exactly the bugs those already
     *  exist to prevent. Throws on failure (unlike [readDeviceInfo]'s own progress-delivery leg,
     *  which is best-effort/swallowed inline) — the caller (MuleSyncEngine) is what decides
     *  whether a failed handoff is fatal to anything, via its own runCatching. */
    suspend fun deliverTargetedProgress(advertisement: AdvertisementDto, payload: ProgressPayload) {
        withConnection(advertisement) {
            withTimeout(PROGRESS_DELIVERY_TIMEOUT) { deliverProgressPayload(advertisement, payload) }
        }
    }

    /** Broadcasts [races] to [advertisement] over BLE — [MuleSyncEngine]'s own un-targeted
     *  counterpart to [deliverTargetedProgress] just above: every peer this phone connects to
     *  gets the same list (see [MuleGattProfile.ANNOUNCED_RACES_CHARACTERISTIC_UUID]'s own doc
     *  for why no chunking is needed here, unlike progress). Shares the same connect/settle/
     *  evict machinery as every other connection in this file, same as [deliverTargetedProgress].
     *  Throws on failure — the caller ([MuleSyncEngine]) decides whether a failed handoff
     *  matters, via its own runCatching. */
    suspend fun deliverAnnouncedRaces(advertisement: AdvertisementDto, races: List<AvailableRace>) {
        withConnection(advertisement) {
            withTimeout(ANNOUNCED_RACES_DELIVERY_TIMEOUT) { writeAnnouncedRaces(advertisement, races) }
        }
    }

    private suspend fun readDeviceInfoOnce(
        advertisement: AdvertisementDto,
        pullerDeviceId: String?,
        pullerDeviceName: String,
        sinkConfirmedOrigins: List<AckedOrigin>,
        progressToDeliver: ProgressPayload?,
        progressRaceLabel: String?,
        onConfirmationsRelayed: suspend (List<AckedOrigin>) -> Unit,
        onAckFailure: suspend (String) -> Unit,
        onProgressDeliveryFailure: suspend (String) -> Unit,
    ): DeviceInfo {
        // Tagged by phase (connect vs the actual read) rather than left as a bare
        // TimeoutCancellationException — see MulePhaseTimeoutException's own doc for why:
        // TODO.md's "Sony Mule reports every peer unreachable" investigation found the peripheral
        // side proves the read request itself arrived (bumps its own lastPolledAtMillis), yet the
        // central still calls this a plain "timeout" — which phase is actually stuck materially
        // changes the diagnosis, so the previously-undifferentiated label wasn't precise enough
        // to tell those apart from the device's own Nearby-devices row. MTU negotiation is no
        // longer its own separate phase here — it's folded into connectTo's own composite connect
        // (see that function's own doc), which already reports a connect-phase failure if it
        // fails internally.
        return withConnection(
            advertisement,
            connect = {
                try {
                    connectTo(advertisement)
                } catch (e: TimeoutCancellationException) {
                    throw MulePhaseTimeoutException("connecting", e)
                }
            },
        ) { connectResult ->
            val negotiatedMtu = connectResult.negotiatedMtu
            // Read first, same order as originally — see below for why this was briefly tried in
            // the other order and reverted. The critical operation (this read drives reachability
            // and every device's own data-sync state) gets the safest slot; the non-critical,
            // already-best-effort ack below absorbs whatever residual risk this connection's
            // *second* operation still carries.
            val deviceInfoUuid = ParcelUuid(MuleGattProfile.DEVICE_INFO_CHARACTERISTIC_UUID)
            val readResult = try {
                withTimeout(FIRST_OPERATION_TIMEOUT) { bleSubprocessConnection.readCharacteristic(advertisement.address, deviceInfoUuid) }
            } catch (e: TimeoutCancellationException) {
                throw MulePhaseTimeoutException("reading", e)
            }
            if (readResult.errorStatus != 0) {
                throw IllegalStateException("read failed: address=${advertisement.address} status=${readResult.errorStatus}")
            }
            val bytes = readResult.value
            val info = decodeDeviceInfo(bytes, negotiatedMtu, json)
            if (bytes.size > singleReadLimit(negotiatedMtu)) {
                Log.w(TAG, "DeviceInfo from address=${advertisement.address} was ${bytes.size} bytes, over the ${singleReadLimit(negotiatedMtu)} a single read carries (MTU $negotiatedMtu) — read in pieces; decoded OK this time")
            }
            if (sinkConfirmedOrigins.isNotEmpty()) {
                val ackUuid = ParcelUuid(MuleGattProfile.ACK_CHARACTERISTIC_UUID)
                // A settle gap between the read above and this write — TODO.md's Sony-Mule
                // investigation went through three rounds before landing here: (1) no delay at
                // all — write reliably timed out; (2) a general post-connect settle
                // (CONNECT_SETTLE_DELAY) plus a per-address reconnect cooldown, mirroring the
                // racemaster web app's own GATT_CONNECT_SETTLE_MS/RECONNECT_COOLDOWN_MS —
                // neither budged this write, and the cooldown in particular was a real
                // regression: this app reconnects to the *same* peer several times within one
                // MuleSyncEngine tick (a readDeviceInfo, a pullFrom, a refresh readDeviceInfo),
                // unlike the web app's human-paced single-connection use case, so a 10s-per
                // -reconnect cooldown compounded across devices until whole ticks blew past
                // OVERALL_TICK_TIMEOUT and otherwise-healthy devices started reporting
                // unreachable — reverted, along with the settle delay's own connect-timing
                // theory, once the next experiment pointed elsewhere; (3) reordering this write
                // ahead of the read instead of adding a delay — the write itself then reliably
                // *succeeded*, but the read (now second) started failing instead, with
                // GattRequestRejectedException ("device is busy — a previous request is still
                // in-progress", per Kable's own doc), not a timeout. That result is the reason
                // this delay exists at all: it confirms the real issue was never about elapsed
                // time since connect or since a prior disconnect, but about issuing a *second*
                // GATT operation on this connection too soon after the *first one's own
                // completion*, regardless of which operation goes first or which one is a read
                // vs a write. Kept at the same generous value as CONNECT_SETTLE_DELAY rather
                // than re-guessing a smaller one, on the same reasoning the web app's own
                // GATT_CONNECT_SETTLE_MS doc gives: the cost of settling longer than strictly
                // necessary is a barely-noticeable pause, versus landing back in the failure
                // this whole investigation is chasing.
                delay(INTER_OPERATION_SETTLE_DELAY)
                // Best-effort, unlike every other phase here: this ack is piggybacking an
                // already-owed sink confirmation onto a connection that's already delivered its
                // real payload (the DeviceInfo just decoded into [info]) — see this function's
                // caller-facing doc for why it's bundled in here at all. Since a device is never
                // dropped from PulledRecordDao.getUnrelayedSinkConfirmedLineNumbersForSource's
                // own owed set until its ack genuinely lands, failing to relay one here is always
                // safely retried on a later reconnect (exactly like pull()'s own ack failure is
                // already treated) — there's no correctness reason a stuck ack write should cost
                // this call the read it already has in hand. Stops trying further batches the
                // moment one fails, rather than attempting each independently: a write hanging on
                // this connection is why the *first* one failed, so there's no reason to expect a
                // second write on the same connection to fare any better. [onAckFailure] tells
                // the caller what happened (not just Log.w) — swallowing a failure here must not
                // also swallow the *fact* it happened, or a still-broken confirmation relay
                // becomes invisible instead of merely non-fatal (confirmed live: exactly this gap
                // is why the confirmation stopped reaching leaf devices with no visible sign once
                // the failure here was first made best-effort).
                for (batch in ackBatches(pullerDeviceId!!, pullerDeviceName, emptyList(), sinkConfirmedOrigins) { json.encodeToString(it) }) {
                    val writeResult = try {
                        withTimeout(ACK_WRITE_TIMEOUT) {
                            bleSubprocessConnection.writeCharacteristic(
                                advertisement.address, ackUuid,
                                json.encodeToString(batch).toByteArray(Charsets.UTF_8), BLE_WRITE_TYPE_WITH_RESPONSE,
                            )
                        }
                    } catch (e: CancellationException) {
                        // A genuine outer cancellation (this call itself torn down, e.g. the
                        // whole app shutting down) must still propagate — only our own
                        // ACK_WRITE_TIMEOUT firing is treated as best-effort.
                        if (e !is TimeoutCancellationException) throw e
                        val reason = describeConnectFailure(MulePhaseTimeoutException("acking", e))
                        Log.w(TAG, "ack write timed out for address=${advertisement.address} — confirmation stays owed, DeviceInfo read above still counts", e)
                        onAckFailure(reason)
                        break
                    } catch (e: Throwable) {
                        val reason = describeConnectFailure(e)
                        Log.w(TAG, "ack write failed for address=${advertisement.address} — confirmation stays owed, DeviceInfo read above still counts", e)
                        onAckFailure(reason)
                        break
                    }
                    if (!writeResult.success) {
                        val reason = describeConnectFailure(IllegalStateException("ack write failed: status=${writeResult.errorStatus}"))
                        Log.w(TAG, "ack write failed for address=${advertisement.address} — confirmation stays owed, DeviceInfo read above still counts")
                        onAckFailure(reason)
                        break
                    }
                    if (batch.sinkConfirmedOrigins.isNotEmpty()) {
                        onConfirmationsRelayed(batch.sinkConfirmedOrigins)
                    }
                }
            }
            // Piggybacked the same way the ack write above is — see readDeviceInfo's own doc on
            // progressToDeliver/progressRaceLabel. Own settle delay regardless of whether the ack
            // block above ran: INTER_OPERATION_SETTLE_DELAY's own doc is explicit that the issue
            // it fixes is a second GATT operation following the first too soon, "regardless of
            // which operation goes first" — this is always at least the second GATT operation on
            // this connection (the DeviceInfo read was the first), whether or not an ack write
            // happened in between.
            // Only what changed since the peer's own reported checkpoint (see
            // [ProgressPayload.deltaSince]) — a peer already holding most of a big race is sent a
            // few entries, not the whole file. Nothing newer than its checkpoint means nothing to
            // send at all (also covers a peer that's somehow AHEAD of this copy, which a full
            // re-send would only have dragged backwards).
            val progressDelta = progressToDeliver?.deltaSince(info.progressGeneratedAt)
            if (progressToDeliver != null && progressDelta != null && progressRaceLabel != null &&
                shouldDeliverProgress(info.raceLabel, info.progressGeneratedAt, progressRaceLabel, progressToDeliver.generatedAt) &&
                (progressDelta.entries.isNotEmpty() || info.progressGeneratedAt.isNullOrBlank())
            ) {
                delay(INTER_OPERATION_SETTLE_DELAY)
                try {
                    withTimeout(PROGRESS_DELIVERY_TIMEOUT) { deliverProgressPayload(advertisement, progressDelta) }
                    Log.d(TAG, "progress delivered to address=${advertisement.address} generatedAt=${progressDelta.generatedAt} entries=${progressDelta.entries.size}")
                } catch (e: CancellationException) {
                    // Same posture as the ack write just above — only our own timeout is
                    // best-effort; a genuine outer cancellation must still propagate.
                    if (e !is TimeoutCancellationException) throw e
                    val reason = describeConnectFailure(MulePhaseTimeoutException("delivering progress", e))
                    Log.w(TAG, "progress delivery timed out for address=${advertisement.address} — DeviceInfo read above still counts", e)
                    onProgressDeliveryFailure(reason)
                } catch (e: Throwable) {
                    val reason = describeConnectFailure(e)
                    Log.w(TAG, "progress delivery failed for address=${advertisement.address} — DeviceInfo read above still counts", e)
                    onProgressDeliveryFailure(reason)
                }
            }
            info
        }
    }

    /** Connects, requests every line after [sinceLineNumber] (delta-sync — 0 requests the
     *  device's entire history), reassembles the chunked/notified record stream, hands the
     *  records to [onReceived] to persist, and — only once that returns successfully — acks
     *  back the received lines' own `lineNumber`s, grouped under this pull's own origin (tagged
     *  with [pullerDeviceId]/[pullerDeviceName]) so
     *  the peripheral can attribute and mark them relayed. Acking is deliberately gated on
     *  [onReceived] completing without throwing: if it throws (a failed local insert, a
     *  mid-write disconnect,
     *  cancellation, ...), the peripheral never hears about these records and will still offer
     *  them again on the next pull — the safe failure mode is a harmless redundant re-pull
     *  (records are deduped by `lineNumber` — scoped to this one origin — on the way in), not the
     *  source silently marking data synced that the mule never actually captured.
     *
     *  [sinkConfirmedOrigins] piggybacks a *separate* set of origin-grouped line numbers this
     *  caller already knows are confirmed at a genuine sink but hasn't yet told this specific
     *  source about — see AckPayload's own doc, and
     *  PulledRecordDao.getUnrelayedSinkConfirmedLineNumbersForSource
     *  for why this is scoped to *un*relayed ones only (a bounded delta of what's genuinely new,
     *  not this source's entire ever-growing confirmed history — required for a large race, e.g.
     *  300 runners, where the full set would otherwise be re-sent every tick forever). Included
     *  in the ack whenever non-empty, regardless of whether this particular pull itself returned
     *  anything new: a mule fully caught up on a device's data may still owe it a freshly-learned
     *  sink confirmation, so the ack must still fire in that case even though `records` ends up
     *  empty. [onConfirmationsRelayed] fires once per batch, only after that batch's ack write
     *  has actually succeeded — same "only mark it done once truly sent" principle as
     *  [onReceived]/`records` above, so a write that fails partway through a large backlog leaves
     *  whatever didn't get out eligible to be retried next tick rather than silently marked
     *  told-but-not-actually-sent. This is now trustworthy end-to-end because
     *  PeripheralSyncService defers its own GATT write-response until it's genuinely finished
     *  applying the ack (see that class's own doc) — a successful write here means the
     *  peripheral durably processed it, not just that the bytes arrived. This device's own
     *  `isSink` is always false here (an ordinary racemaster-mobile phone acting as Mule is
     *  never itself a sink — see AckPayload's own default), left to AckPayload's default rather
     *  than a parameter this call site would always pass the same value for. */
    suspend fun pull(
        advertisement: AdvertisementDto,
        pullerDeviceId: String,
        pullerDeviceName: String,
        sinceLineNumber: Long,
        // Null (the default) requests the peripheral's own race, exactly as before these two
        // params existed. Set together, requests a specific RelayManifestEntry it's relaying on
        // behalf of another device instead — see PullRequest's own doc.
        originDeviceId: String? = null,
        originRaceLabel: String? = null,
        sinkConfirmedOrigins: List<AckedOrigin> = emptyList(),
        // Caps this one request's own response — see PullRequest.maxRecords's own doc. Null (the
        // default) is every existing caller's own unbounded behavior, unchanged.
        maxRecords: Int? = null,
        // See PullRequest.countStatusOnly's own doc. False (the default) is every existing
        // caller's own behavior, unchanged — only PeerSyncEngine's Count Mode pull sets this.
        countStatusOnly: Boolean = false,
        onReceived: suspend (List<SyncRecord>) -> Unit,
        onConfirmationsRelayed: suspend (List<AckedOrigin>) -> Unit = {},
    ) {
        withConnection(advertisement) {
            val ackUuid = ParcelUuid(MuleGattProfile.ACK_CHARACTERISTIC_UUID)

            val requestKey = computeRequestKey(pullerDeviceId, originDeviceId, originRaceLabel, sinceLineNumber, maxRecords, countStatusOnly)
            val pullRequest = json.encodeToString(
                PullRequest(sinceLineNumber, originDeviceId, originRaceLabel, requestKey = requestKey, maxRecords = maxRecords, countStatusOnly = countStatusOnly),
            )
            val payload = collectChunkedResponse(advertisement, pullRequest)
            val records = if (payload.isBlank()) emptyList() else json.decodeFromString<List<SyncRecord>>(payload)

            if (records.isNotEmpty()) {
                onReceived(records)
            }
            // Split across as many separate, independently-complete ack writes as needed —
            // see ackBatches' own doc for why a single unchunked write can't safely carry
            // this, especially sinkConfirmedOrigins, which could otherwise cover a large
            // race's entire backlog at once (see AckPayload's own doc). Unlike
            // readDeviceInfo's own ack write, this one is deliberately NOT best-effort/
            // swallowed on failure — this function's own doc already explains why a thrown
            // failure here is safe (the peripheral just re-offers these records next pull),
            // so there's no correctness reason to hide it from the caller the way
            // readDeviceInfo's ack (which was masking an already-successful read) needed to
            // be. Still phase-tagged for the same diagnostic value as everything else here.
            val ackedOrigins = if (records.isEmpty()) emptyList() else listOf(AckedOrigin(originDeviceId, originRaceLabel, records.map { it.lineNumber }))
            val ackBatchesToSend = ackBatches(pullerDeviceId, pullerDeviceName, ackedOrigins, sinkConfirmedOrigins) { json.encodeToString(it) }
            // Same settle gap as readDeviceInfoOnce's own INTER_OPERATION_SETTLE_DELAY, and
            // for the same reason — confirmed live (TODO.md's Sony-Mule investigation) as the
            // same underlying issue, not something specific to a read preceding a write: this
            // ack write follows collectChunkedResponse's own control write + notification
            // wait with no gap at all, and it started timing out ("Auto-pull failed: timed
            // out acking") the same way readDeviceInfoOnce's ack once did, once that one was
            // fixed and traffic moved on to exercising this one. Guarded on there actually
            // being a batch to send — ackBatches returns empty when both ackedOrigins and
            // sinkConfirmedOrigins are empty, in which case this loop does nothing and
            // the delay would be pure waste.
            if (ackBatchesToSend.isNotEmpty()) delay(INTER_OPERATION_SETTLE_DELAY)
            for (batch in ackBatchesToSend) {
                // WithResponse means this suspends until the peripheral's GATT response
                // arrives — PeripheralSyncService now always sends one (see its own doc), but
                // this timeout is defense-in-depth against any peer (a different app version,
                // or anything else speaking this protocol) that doesn't, so a stuck peer can't
                // hang this whole pull forever.
                val writeResult = try {
                    withTimeout(ACK_WRITE_TIMEOUT) {
                        bleSubprocessConnection.writeCharacteristic(
                            advertisement.address, ackUuid, json.encodeToString(batch).toByteArray(Charsets.UTF_8), BLE_WRITE_TYPE_WITH_RESPONSE,
                        )
                    }
                } catch (e: TimeoutCancellationException) {
                    throw MulePhaseTimeoutException("acking", e)
                }
                if (!writeResult.success) {
                    throw IllegalStateException("ack write failed: address=${advertisement.address} status=${writeResult.errorStatus}")
                }
                if (batch.sinkConfirmedOrigins.isNotEmpty()) {
                    onConfirmationsRelayed(batch.sinkConfirmedOrigins)
                }
            }
        }
    }

    /** Fetches a peripheral's own current relay manifest — everything else it's holding
     *  relayable data for on behalf of other, genuinely different origin devices (see
     *  RelayManifestEntry's own doc for why this is its own separate, chunked pull rather than
     *  something [readDeviceInfo] returns directly: the manifest can grow arbitrarily large
     *  with however many devices are being relayed, and DEVICE_INFO is a single-read
     *  characteristic bounded by the ATT protocol's own 512-byte attribute value cap). Callers
     *  should only bother with this extra round trip when [DeviceInfo.relayCount] from a prior
     *  [readDeviceInfo] read was greater than 0 — see [MuleSyncEngine.pullAllVisibleDevices]. */
    suspend fun pullRelayManifest(advertisement: AdvertisementDto): List<RelayManifestEntry> {
        return withConnection(advertisement) {
            val pullRequest = json.encodeToString(PullRequest(sinceLineNumber = 0, requestRelayManifest = true))
            val payload = collectChunkedResponse(advertisement, pullRequest)
            val result: List<RelayManifestEntry> = if (payload.isBlank()) emptyList() else json.decodeFromString(payload)
            result
        }
    }

    /** The Mule Mode peer-sync feature's own bidirectional exchange — see
     *  [mobile.racemaster.data.peersync.PeerSyncEngine] for the central/peripheral role
     *  negotiation this belongs to (this is always run by whichever side that negotiation picked
     *  as central/dialer), and [PeerHello]/[PeerSince] for why it needs no [PullRequest] or
     *  groupKey of its own. Meant to be called right after [readDeviceInfo] against the same
     *  [advertisement] — reuses that same connection via [heldConnection] rather than
     *  reconnecting, exactly like [pull] already does for its own ack write.
     *
     *  Writes [PeerHello], reads [PeerSince], pulls the peripheral's own new records via
     *  [MuleGattProfile.PEER_PULL_DATA_CHARACTERISTIC_UUID] (ack-less notify chunks, gap-checked
     *  against [MuleGattProfile.missingPeerChunkSeqs] and resent via one
     *  [MuleGattProfile.PEER_RESEND_CHARACTERISTIC_UUID] round if needed), then pushes this
     *  device's own new records — [myRecordsSince] called with whichever of [PeerSince]'s two
     *  cursors [countStatusOnly] names, mirroring [PullRequest.countStatusOnly]'s own split — the
     *  same way over [MuleGattProfile.PEER_PUSH_DATA_CHARACTERISTIC_UUID], polling
     *  [MuleGattProfile.PEER_PUSH_STATUS_CHARACTERISTIC_UUID] once afterward for the same gap
     *  check in that direction (see that characteristic's own doc for why it's a poll rather than
     *  a peripheral-initiated resend request). [onPeerRecordsReceived] is only called with what
     *  the peripheral pulled back, for the caller to merge — this function has no merge logic of
     *  its own, the same separation [pull]'s own [onReceived] already keeps for Mule relay.
     *
     *  [expectPeerPullData] must be false whenever the caller's own cursor check (comparing its
     *  already-merged line number for this peer against that peer's own [DeviceInfo.lastLineNumber]/
     *  [DeviceInfo.lastCountStatusLineNumber], already read via [readDeviceInfo] before this is
     *  called — the exact same comparison today's `pullFromPeerIfNeeded` already makes) shows
     *  nothing new to pull: with no reliable end-of-stream signal on [MuleGattProfile
     *  .PEER_PULL_DATA_CHARACTERISTIC_UUID] (see that characteristic's own doc), subscribing and
     *  waiting for a stream that was never going to arrive would otherwise cost a full settle-wait
     *  on literally every steady-state tick, the overwhelmingly common case. [myLastLineNumber]/
     *  [myLastCountStatusLineNumber] are this device's own already-merged cursor against this
     *  peer's deviceId — forwarded as-is into [PeerHello], see that class's own doc for why the
     *  peripheral needs it. */
    suspend fun exchangePeerData(
        advertisement: AdvertisementDto,
        myDeviceId: String,
        myDeviceName: String,
        countStatusOnly: Boolean,
        expectPeerPullData: Boolean,
        myLastLineNumber: Long,
        myLastCountStatusLineNumber: Long,
        // This device's own cursor for every OTHER origin it's ever relayed/merged — see
        // PeerHello.sinceByOrigin's own doc. Forwarded as-is into PeerHello, same as
        // myLastLineNumber/myLastCountStatusLineNumber above.
        sinceByOrigin: Map<String, Long> = emptyMap(),
        sinceCountStatusByOrigin: Map<String, Long> = emptyMap(),
        // Forwarded into PeerHello.syncedSinceMillis — see its own doc.
        mySyncedSinceMillis: Long = 0,
        // Receives the peripheral's own reply (PeerSince) alongside the plain cursor, so a caller
        // can relay records it holds for a third origin the peripheral reported it doesn't have
        // yet — see PeerSince.sinceByOrigin's own doc.
        myRecordsSince: suspend (sinceLineNumber: Long, since: PeerSince) -> List<SyncRecord>,
        onPeerRecordsReceived: suspend (List<SyncRecord>) -> Unit,
    ) {
        withConnection(advertisement) {
            val helloUuid = ParcelUuid(MuleGattProfile.PEER_HELLO_CHARACTERISTIC_UUID)
            val sinceUuid = ParcelUuid(MuleGattProfile.PEER_SINCE_CHARACTERISTIC_UUID)
            val pullDataUuid = ParcelUuid(MuleGattProfile.PEER_PULL_DATA_CHARACTERISTIC_UUID)
            val pushDataUuid = ParcelUuid(MuleGattProfile.PEER_PUSH_DATA_CHARACTERISTIC_UUID)
            val resendUuid = ParcelUuid(MuleGattProfile.PEER_RESEND_CHARACTERISTIC_UUID)
            val pushStatusUuid = ParcelUuid(MuleGattProfile.PEER_PUSH_STATUS_CHARACTERISTIC_UUID)

            // Pull direction setup: start observing BEFORE writing PEER_HELLO below, mirroring
            // collectChunkedResponse's own subscribe-before-request ordering — the peripheral
            // may start notifying PEER_PULL_DATA chunks the instant it sees PEER_HELLO, so
            // subscribing any later risks missing the first one(s). Skipped entirely when
            // expectPeerPullData is false — see this function's own doc. Returned unawaited —
            // see BleSubprocessConnection.observeUntilQuiet's own doc for why.
            val pullObserveDeferred = if (expectPeerPullData) {
                bleSubprocessConnection.observeUntilQuiet(
                    advertisement.address, pullDataUuid,
                    PEER_STREAM_QUIET_PERIOD.inWholeMilliseconds, (PULL_TIMEOUT + OBSERVE_TIMEOUT_SLACK).inWholeMilliseconds,
                )
            } else {
                null
            }
            // Same reasoning as collectChunkedResponse's own identical delay — gives the
            // notification subscription (CCCD write) time to land before PEER_HELLO below.
            if (pullObserveDeferred != null) delay(300.milliseconds)

            val helloIssuedAtMillis = System.currentTimeMillis()
            val sinceConnectMillis = addressLastUsedAtMillis[advertisement.address]?.let { helloIssuedAtMillis - it }
            bleConnectionLog.log(
                "peer-sync",
                "hello write issuing: address=${advertisement.address} msSinceConnect=$sinceConnectMillis subscribed=${pullObserveDeferred != null}",
            )
            val helloWrite = try {
                withTimeout(FIRST_OPERATION_TIMEOUT) {
                    bleSubprocessConnection.writeCharacteristic(
                        advertisement.address,
                        helloUuid,
                        json.encodeToString(
                            PeerHello(
                                myDeviceId, myDeviceName, myLastLineNumber, myLastCountStatusLineNumber, sinceByOrigin, sinceCountStatusByOrigin,
                                syncedSinceMillis = mySyncedSinceMillis,
                            ),
                        ).toByteArray(Charsets.UTF_8),
                        BLE_WRITE_TYPE_WITH_RESPONSE,
                    )
                }
            } catch (e: TimeoutCancellationException) {
                bleConnectionLog.log("peer-sync", "hello write timed out after ${System.currentTimeMillis() - helloIssuedAtMillis}ms: address=${advertisement.address}")
                throw MulePhaseTimeoutException("sending peer hello", e)
            }
            bleConnectionLog.log("peer-sync", "hello write returned after ${System.currentTimeMillis() - helloIssuedAtMillis}ms: address=${advertisement.address} success=${helloWrite.success}")
            if (!helloWrite.success) throw IllegalStateException("peer hello write failed: address=${advertisement.address} status=${helloWrite.errorStatus}")

            val since = try {
                withTimeout(FIRST_OPERATION_TIMEOUT) {
                    val readResult = bleSubprocessConnection.readCharacteristic(advertisement.address, sinceUuid)
                    if (readResult.errorStatus != 0) throw IllegalStateException("peer since read failed: address=${advertisement.address} status=${readResult.errorStatus}")
                    json.decodeFromString<PeerSince>(readResult.value.toString(Charsets.UTF_8))
                }
            } catch (e: TimeoutCancellationException) {
                throw MulePhaseTimeoutException("reading peer since", e)
            } catch (e: SerializationException) {
                PeerSince(0, 0)
            }

            // Pull direction: pullObserveDeferred was already collecting (subscribed before
            // PEER_HELLO above) while PEER_HELLO/PEER_SINCE's own round trips above were in
            // flight — await it now, then one resend round for any gap. Skipped entirely when
            // expectPeerPullData is false (pullObserveDeferred is null in that case) — see this
            // function's own doc. Chunk decoding (unlike pre-migration) happens here, after the
            // fact, on whatever raw chunks BleHardwareService collected — see
            // BleSubprocessConnection.observeUntilQuiet's own doc for why that's traded off
            // against the old early-return-on-complete optimization.
            if (pullObserveDeferred != null) {
                val firstPass = try {
                    withTimeout(PULL_TIMEOUT) { pullObserveDeferred.await() }
                } catch (e: TimeoutCancellationException) {
                    throw MulePhaseTimeoutException("collecting peer pull data", e)
                }
                var chunksBySeq = firstPass.chunks.mapNotNull { MuleGattProfile.decodePeerChunk(it) }.associate { it.seq to it.payload }
                val totalChunks = firstPass.chunks.firstNotNullOfOrNull { MuleGattProfile.decodePeerChunk(it)?.totalChunks }
                if (totalChunks != null) {
                    val missing = MuleGattProfile.missingPeerChunkSeqs(totalChunks, chunksBySeq.keys)
                    if (missing.isNotEmpty()) {
                        bleConnectionLog.warn("peer-resend", "requesting pull resend: address=${advertisement.address} missingSeqs=$missing")
                        val resendObserveDeferred = bleSubprocessConnection.observeUntilQuiet(
                            advertisement.address, pullDataUuid,
                            PEER_STREAM_QUIET_PERIOD.inWholeMilliseconds, (PULL_TIMEOUT + OBSERVE_TIMEOUT_SLACK).inWholeMilliseconds,
                        )
                        try {
                            val resendWrite = withTimeout(ACK_WRITE_TIMEOUT) {
                                bleSubprocessConnection.writeCharacteristic(
                                    advertisement.address, resendUuid,
                                    json.encodeToString(ResendRequest(missing)).toByteArray(Charsets.UTF_8), BLE_WRITE_TYPE_WITH_RESPONSE,
                                )
                            }
                            if (!resendWrite.success) throw IllegalStateException("peer resend write failed: address=${advertisement.address} status=${resendWrite.errorStatus}")
                            val resendPass = withTimeout(PULL_TIMEOUT) { resendObserveDeferred.await() }
                            chunksBySeq = chunksBySeq + resendPass.chunks.mapNotNull { MuleGattProfile.decodePeerChunk(it) }.associate { it.seq to it.payload }
                        } catch (e: TimeoutCancellationException) {
                            throw MulePhaseTimeoutException("resending peer pull data", e)
                        }
                    }
                }
                val peerRecords = if (totalChunks == null || chunksBySeq.isEmpty()) {
                    emptyList()
                } else {
                    val assembled = (0 until totalChunks).fold(ByteArray(0)) { acc, seq -> acc + (chunksBySeq[seq] ?: ByteArray(0)) }
                    val payload = assembled.toString(Charsets.UTF_8)
                    if (payload.isBlank()) emptyList() else json.decodeFromString<List<SyncRecord>>(payload)
                }
                if (peerRecords.isNotEmpty()) onPeerRecordsReceived(peerRecords)
            }

            // Push direction: this device's own new records, same chunk framing, but ordinary
            // WithResponse writes throughout — see PEER_PUSH_DATA_CHARACTERISTIC_UUID's own doc
            // for why no WithoutResponse split here, unlike the notify side above. One
            // writeChunksPaced call per batch (initial + at most one resend), not one IPC call
            // per chunk — see IBleHardwareCommands' own doc.
            val sinceForPush = if (countStatusOnly) since.sinceCountStatusLineNumber else since.sinceLineNumber
            val myRecords = myRecordsSince(sinceForPush, since)
            if (myRecords.isNotEmpty()) {
                val bytes = json.encodeToString(myRecords).toByteArray(Charsets.UTF_8)
                val chunkPayloadSize = MuleGattProfile.MAX_SAFE_CHUNK_SIZE_BYTES - MuleGattProfile.PEER_CHUNK_HEADER_BYTES
                val pushTotalChunks = ((bytes.size + chunkPayloadSize - 1) / chunkPayloadSize).coerceAtLeast(1)
                fun frameChunk(seq: Int): ByteArray {
                    val start = seq * chunkPayloadSize
                    val end = minOf(start + chunkPayloadSize, bytes.size)
                    return MuleGattProfile.encodePeerChunk(seq, pushTotalChunks, bytes.copyOfRange(start, end))
                }
                val pushResult = try {
                    withTimeout(PUSH_DELIVERY_TIMEOUT) {
                        bleSubprocessConnection.writeChunksPaced(
                            advertisement.address, pushDataUuid, (0 until pushTotalChunks).map(::frameChunk), BLE_WRITE_TYPE_WITH_RESPONSE,
                        )
                    }
                } catch (e: TimeoutCancellationException) {
                    throw MulePhaseTimeoutException("pushing peer data", e)
                }
                if (pushResult.failureReason != null) {
                    throw IllegalStateException("pushing peer data failed: address=${advertisement.address} reason=${pushResult.failureReason}")
                }
                // Same settle reasoning as INTER_OPERATION_SETTLE_DELAY's own doc — this read
                // follows a run of writes on the same connection with no gap otherwise.
                delay(INTER_OPERATION_SETTLE_DELAY)
                val status = try {
                    withTimeout(READ_TIMEOUT) {
                        val readResult = bleSubprocessConnection.readCharacteristic(advertisement.address, pushStatusUuid)
                        if (readResult.errorStatus != 0) throw IllegalStateException("peer push status read failed: status=${readResult.errorStatus}")
                        json.decodeFromString<PeerPushStatus>(readResult.value.toString(Charsets.UTF_8))
                    }
                } catch (e: Exception) {
                    // A timeout or a failed read means "can't tell what's missing" and falls back to
                    // assuming nothing is; a plain cancellation (the caller abandoning this pull)
                    // must not be turned into that answer.
                    if (e is CancellationException && e !is TimeoutCancellationException) throw e
                    bleConnectionLog.log("peer-resend", "push status read failed — assuming none missing: address=${advertisement.address} $e")
                    PeerPushStatus()
                }
                if (status.missingSeqs.isNotEmpty()) {
                    bleConnectionLog.warn("peer-resend", "resending push: address=${advertisement.address} missingSeqs=${status.missingSeqs}")
                    val resendChunks = status.missingSeqs.filter { it in 0 until pushTotalChunks }.map(::frameChunk)
                    if (resendChunks.isNotEmpty()) {
                        val resendResult = try {
                            withTimeout(PUSH_DELIVERY_TIMEOUT) {
                                bleSubprocessConnection.writeChunksPaced(advertisement.address, pushDataUuid, resendChunks, BLE_WRITE_TYPE_WITH_RESPONSE)
                            }
                        } catch (e: TimeoutCancellationException) {
                            throw MulePhaseTimeoutException("resending peer push data", e)
                        }
                        if (resendResult.failureReason != null) {
                            throw IllegalStateException("resending peer push data failed: address=${advertisement.address} reason=${resendResult.failureReason}")
                        }
                    }
                }
            }
        }
    }

    // Writes [payload] to the peer's PROGRESS_CHARACTERISTIC_UUID as a sequence of small chunks
    // terminated by a single END_OF_STREAM_MARKER byte, paced through BleHardwareService's own
    // writeChunksPaced in one IPC call — the write-direction twin of collectChunkedResponse's
    // own read-direction framing below, and identical in wire shape to the racemaster web app's
    // own deliverProgress() (js/mule-ble.js). Each chunk stays within MAX_SAFE_CHUNK_SIZE_BYTES
    // (509, Android's own GATT_MAX_ATTR_LEN ceiling — see that constant's own doc in
    // MuleGattProfile) regardless of this connection's negotiated MTU: PeripheralSyncService.
    // onExecuteWrite already transparently reassembles any single write here that ends up
    // exceeding the negotiated per-PDU size into a prepared-write sequence (the same OS mechanism
    // ackBatches' own doc describes in detail), so this chunk size only needs to respect the one
    // true hard ceiling, not guess at MTU.
    private suspend fun deliverProgressPayload(advertisement: AdvertisementDto, payload: ProgressPayload) {
        val progressUuid = ParcelUuid(MuleGattProfile.PROGRESS_CHARACTERISTIC_UUID)
        val bytes = json.encodeToString(payload).toByteArray(Charsets.UTF_8)
        val chunks = mutableListOf<ByteArray>()
        var offset = 0
        while (offset < bytes.size) {
            val end = minOf(offset + MuleGattProfile.MAX_SAFE_CHUNK_SIZE_BYTES, bytes.size)
            chunks.add(bytes.copyOfRange(offset, end))
            offset = end
        }
        chunks.add(byteArrayOf(MuleGattProfile.END_OF_STREAM_MARKER))
        val result = bleSubprocessConnection.writeChunksPaced(advertisement.address, progressUuid, chunks, BLE_WRITE_TYPE_WITH_RESPONSE)
        if (result.failureReason != null) {
            throw IllegalStateException("progress delivery failed: address=${advertisement.address} reason=${result.failureReason}")
        }
    }

    // Writes [races] to the peer's ANNOUNCED_RACES_CHARACTERISTIC_UUID as one single write — no
    // chunking/terminator needed, unlike deliverProgressPayload just above (see that
    // characteristic's own doc in MuleGattProfile for why: a handful of short race strings never
    // comes close to MAX_SAFE_CHUNK_SIZE_BYTES).
    private suspend fun writeAnnouncedRaces(advertisement: AdvertisementDto, races: List<AvailableRace>) {
        val announcedRacesUuid = ParcelUuid(MuleGattProfile.ANNOUNCED_RACES_CHARACTERISTIC_UUID)
        val bytes = json.encodeToString(races).toByteArray(Charsets.UTF_8)
        val result = bleSubprocessConnection.writeCharacteristic(advertisement.address, announcedRacesUuid, bytes, BLE_WRITE_TYPE_WITH_RESPONSE)
        if (!result.success) {
            throw IllegalStateException("announced-races write failed: address=${advertisement.address} status=${result.errorStatus}")
        }
    }

    // Shared by pull()/pullRelayManifest(): starts observing the DATA characteristic (unawaited —
    // see BleSubprocessConnection.observeUntilMarker's own doc for why), writes [requestJson] to
    // CONTROL, then awaits the notified chunks reassembled into one payload string once the
    // END_OF_STREAM_MARKER lands — everything both requests have in common regardless of what
    // shape (SyncRecord[] vs RelayManifestEntry[]) the resulting JSON decodes as, which stays the
    // caller's own concern. Deliberately does not connect/disconnect — pull() still needs the
    // connection open afterward to write its own ack, so that stays bracketing this call at each
    // call site. MTU negotiation is no longer a separate step here — see connectTo's own doc.
    private suspend fun collectChunkedResponse(advertisement: AdvertisementDto, requestJson: String): String {
        val dataUuid = ParcelUuid(MuleGattProfile.DATA_CHARACTERISTIC_UUID)
        val controlUuid = ParcelUuid(MuleGattProfile.CONTROL_CHARACTERISTIC_UUID)
        val observeDeferred = bleSubprocessConnection.observeUntilMarker(
            advertisement.address, dataUuid, MuleGattProfile.END_OF_STREAM_MARKER.toInt(), (PULL_TIMEOUT + OBSERVE_TIMEOUT_SLACK).inWholeMilliseconds,
        )
        // Gives the notification subscription (CCCD write, started above) time to land on the
        // peripheral before the request write below — otherwise the first chunks could be sent
        // before we're subscribed and silently dropped.
        delay(300.milliseconds)
        // on this characteristic server-side — BLE_WRITE_TYPE_WITH_RESPONSE matches what Kable's
        // own default (WriteType.WithoutResponse) would NOT have: "writeWithoutResponse property
        // not found" against a with-response-only characteristic.
        // Same reasoning as the ack write's own ACK_WRITE_TIMEOUT — a WithResponse write
        // suspends until the peripheral responds, and PULL_TIMEOUT below only bounds the
        // *data collection* phase that follows, not this write itself. Phase-tagged (see
        // MulePhaseTimeoutException's own doc) — this is the same WriteType.WithResponse shape
        // as readDeviceInfo's own ack write, which TODO.md's Sony-Mule investigation found
        // hangs reliably on at least one real device; tagging this one the same way is what
        // will tell us whether this *particular* write is the same failure, now that a device
        // can show "has new data" (mergeDeviceInfo already succeeded) yet never actually catch
        // up (this write, further downstream, silently failing every attempt).
        val writeResult = try {
            withTimeout(ACK_WRITE_TIMEOUT) {
                bleSubprocessConnection.writeCharacteristic(advertisement.address, controlUuid, requestJson.toByteArray(Charsets.UTF_8), BLE_WRITE_TYPE_WITH_RESPONSE)
            }
        } catch (e: TimeoutCancellationException) {
            throw MulePhaseTimeoutException("requesting", e)
        }
        if (!writeResult.success) {
            throw IllegalStateException("control write failed: address=${advertisement.address} status=${writeResult.errorStatus}")
        }
        val observeResult = try {
            withTimeout(PULL_TIMEOUT) { observeDeferred.await() }
        } catch (e: TimeoutCancellationException) {
            throw MulePhaseTimeoutException("collecting the pulled data", e)
        }

        return observeResult.chunks.fold(ByteArray(0)) { acc, chunk -> acc + chunk }.toString(Charsets.UTF_8)
    }

    companion object {
        private const val TAG = "MulePullClient"

        // Deliberately independent of MuleGattProfile.RECOMMENDED_POLL_INTERVAL_MS — see that
        // constant's own doc for why. These bound how long a single real BLE connect/pull
        // handshake is allowed to take, a hardware-bound concern unrelated to how often the
        // sync loop chooses to re-poll; fixed at their original values regardless of how
        // aggressively the poll interval is tuned for latency.
        private val CONNECT_TIMEOUT = BleTuning.NATIVE_CONNECT_TIMEOUT

        // Added on top of CONNECT_TIMEOUT for connectTo's outer bound only. BleHardwareService's
        // connect bounds just the native connect at CONNECT_TIMEOUT, then adds its own settle delay
        // (2s) and MTU negotiation, plus any wait for the single connect permit — so with the same
        // 10s here the outer bound routinely raced a slow-but-successful connect (a field log shows
        // a connect succeeding after 9285ms) and gave up on it. Giving the subprocess's own clean
        // timeout room to fire first makes it the ordinary failure report; this one stays a
        // backstop. A timeout here also now abandons the subprocess-side request (see
        // BleSubprocessConnection.connect), so it can't leak the connect gates either way.
        private val CONNECT_OUTER_SLACK = 6_000.milliseconds

        // How long after a connection to an address the idle link BleHardwareService keeps open can
        // still be trusted to be up (a held link is reused by the next call within a tick, in ~3ms).
        // Past it, the address counts as used up — see [isAddressSpent].
        private val SPENT_ADDRESS_REUSE_WINDOW = 10_000.milliseconds

        /** [SPENT_ADDRESS_REUSE_WINDOW] for callers that need to name it (see readDeviceInfo's `reuseWindow`). */
        internal val DEFAULT_REUSE_WINDOW: Duration = SPENT_ADDRESS_REUSE_WINDOW

        // How long to wait for a peer's new address before dialing a used-up one anyway. The scan
        // normally delivers the re-advertised address within ~0.2–1.7s of the connection (measured).
        private val SPENT_ADDRESS_GRACE = 4_000.milliseconds
        private val SPENT_ADDRESS_POLL = 250.milliseconds

        // How long a failed dial keeps its address treated as abandoned — see addressFailedAtMillis.
        private val FAILED_ADDRESS_WINDOW = 30_000.milliseconds

        private val SCAN_HEALTH_LOG_INTERVAL = 30_000.milliseconds
        private val CONNECT_QUEUE_LOG_THRESHOLD = 250.milliseconds
        private const val ADDRESS_HISTORY_MAX = 256
        private const val ADDRESS_SET_MAX = 1024
        private const val ADDRESS_HISTORY_TTL_MILLIS = 10 * 60_000L
        private val PULL_TIMEOUT = 15_000.milliseconds

        // Bounds readDeviceInfo's own MTU negotiation + characteristic read, once connected —
        // deliberately its own independent budget, not shared with CONNECT_TIMEOUT above; see
        // that function's own doc for the regression this separation fixes.
        private val READ_TIMEOUT = 10_000.milliseconds

        // Bounds the first GATT operations on a freshly connected link — the device-info read, the
        // peer hello write, the peer-since read: each a few bytes that complete in ~1s when the link
        // is healthy. Seen live: on one phone the stack stalled (scanning included) for the whole
        // 10s these used to be given, then the exchange failed anyway; ending a stalled link in 4s
        // instead gives the stall less time to blind the scan and the retry sooner.
        private val FIRST_OPERATION_TIMEOUT = 4_000.milliseconds

        // Bounds a single WithResponse write's wait for the peripheral's GATT response —
        // see the two call sites' own docs for why this can't just fall under PULL_TIMEOUT.
        private val ACK_WRITE_TIMEOUT = 10_000.milliseconds

        // Bounds deliverProgressPayload's own whole multi-chunk write loop — a race's full
        // progress.json can take many more individual writes than a single ack batch ever would
        // (see MAX_SAFE_CHUNK_SIZE_BYTES), so this covers the entire delivery rather than being
        // shared with ACK_WRITE_TIMEOUT's own single-write budget.
        private val PROGRESS_DELIVERY_TIMEOUT = 15_000.milliseconds

        // Bounds deliverAnnouncedRaces' own single write — a connect-plus-one-write, not a
        // multi-chunk loop, so this stays well under PROGRESS_DELIVERY_TIMEOUT's own budget.
        private val ANNOUNCED_RACES_DELIVERY_TIMEOUT = 10_000.milliseconds

        // Bounds exchangePeerData's own push-direction writeChunksPaced call (initial batch or
        // one resend batch) — same shape as PROGRESS_DELIVERY_TIMEOUT's own reasoning: a whole
        // multi-chunk transfer, not a single write.
        private val PUSH_DELIVERY_TIMEOUT = 15_000.milliseconds

        // Padding added on top of this file's own outer withTimeout (PULL_TIMEOUT) whenever it
        // also has to be passed as BleSubprocessConnection.observeUntilMarker/observeUntilQuiet's
        // own timeoutMillis — keeps this file's own withTimeout the one that actually fires in
        // the ordinary "nothing ever arrives" case (producing a real TimeoutCancellationException
        // this file can catch and wrap as MulePhaseTimeoutException), with BleHardwareService's
        // own bound only as a defensive backstop slightly behind it.
        private val OBSERVE_TIMEOUT_SLACK = 2_000.milliseconds

        // See readDeviceInfo's own doc for why this retry exists and why both of these are kept
        // small — 3 total attempts (matching the web app's own DEVICE_INFO_ATTEMPTS) with a
        // short pause between them, not this app's much longer inter-device intervals.
        private const val READ_DEVICE_INFO_ATTEMPTS = 3
        private val READ_DEVICE_INFO_RETRY_DELAY = 1_500.milliseconds

        /** A device-info read that took at least this long is logged even when it succeeded. */
        private val SLOW_DEVICE_INFO_LOG_THRESHOLD = 1_500.milliseconds

        // sharedAdvertisements' own retryWhen backoff — see that flow's own doc for why this
        // exists at all. Long enough that a genuinely-off radio doesn't spin-retry pointlessly
        // fast (no caller needs faster recovery than this — every gate loop that triggers a fresh
        // subscription already polls isEnabled()/bluetoothOff on its own multi-second cadence),
        // short enough that turning Bluetooth back on recovers scanning within a couple of ticks
        // rather than feeling stuck.
        private val SCAN_RETRY_DELAY = 3_000.milliseconds

        // See readDeviceInfoOnce's own doc at its call site — the fix that actually worked, after
        // a per-address reconnect cooldown mirroring the web app's own RECONNECT_COOLDOWN_MS was
        // tried and reverted here (see the same doc) as a real regression: this app's own
        // multiple-reconnects-to-the-same-peer-per-tick pattern doesn't tolerate a human-paced
        // web-app cooldown value. Also used by pull()'s own ack write, right after
        // collectChunkedResponse's own control write + notification wait — confirmed live as the
        // exact same underlying issue (a write immediately following prior GATT activity on the
        // connection, not something specific to a read preceding a write), once readDeviceInfo's
        // own case was fixed and real traffic exercised this second, previously-unprotected spot.
        private val INTER_OPERATION_SETTLE_DELAY = 2_000.milliseconds

        // exchangePeerData's own pull-direction settle heuristic: PEER_PULL_DATA_CHARACTERISTIC_UUID
        // chunks arrive as plain fire-and-forget notifications (no indication, no per-chunk ack —
        // see that characteristic's own doc), so unlike collectChunkedResponse's own
        // END_OF_STREAM_MARKER wait, there's no single event that reliably means "every chunk that's
        // coming has arrived." Polling for no further growth in what's been received for this long,
        // once totalChunks is already known from an earlier chunk, is the same kind of
        // no-progress-means-done heuristic PeripheralSyncService.checkStalledChunkStreams already
        // uses server-side, just client-side and far shorter (that one exists to time out a genuinely
        // stuck stream after many seconds; this one just needs to be comfortably longer than the gap
        // between two chunks sent back-to-back over a healthy connection).
        private val PEER_STREAM_QUIET_PERIOD = 400.milliseconds
    }
}

/**
 * Wraps a [TimeoutCancellationException] caught immediately at its own call site inside
 * [MulePullClient]'s connect/pull functions, tagged with which [phase] was still pending when
 * the timeout fired — see each call site's own doc for its exact phase names ("connecting",
 * "negotiating MTU", "reading", "requesting", "collecting the pulled data", "acking", ...).
 * Shared across [MulePullClient.readDeviceInfoOnce], [MulePullClient.pull], and
 * [MulePullClient.pullRelayManifest]/[MulePullClient.collectChunkedResponse] rather than each
 * inventing its own tagging scheme, since they're all diagnosing the exact same underlying
 * question — which specific GATT operation against a real device isn't completing. Deliberately
 * never thrown for [MulePullClient.readDeviceInfoOnce]'s own trailing ack-write phase — see that
 * phase's own doc for why a stuck ack is caught and swallowed there instead of failing the whole
 * call the way every other phase does. `internal`, not `private`, so [describeConnectFailure] in
 * MuleSyncEngine.kt (same package) can pattern-match on it to give a more specific label than
 * the bare "timeout" it falls back to for anything else that throws a plain, untagged
 * [TimeoutCancellationException].
 */
/** A [DeviceInfo] read that had to arrive in pieces (it was longer than one read response on this
 *  link — see [singleReadLimit]) and came back undecodable: the pieces were reassembled wrongly.
 *  Raised instead of the bare decode error, so the cause is named rather than showing up as
 *  garbage JSON. */
internal class OversizedReadException(val size: Int, val singleReadLimit: Int, cause: Throwable) :
    Exception("DeviceInfo is $size bytes but this connection carries only $singleReadLimit per read; it arrived in pieces and couldn't be decoded", cause)

internal fun decodeDeviceInfo(bytes: ByteArray, negotiatedMtu: Int?, json: Json): DeviceInfo {
    val limit = singleReadLimit(negotiatedMtu)
    return try {
        json.decodeFromString<DeviceInfo>(String(bytes, Charsets.UTF_8))
    } catch (e: SerializationException) {
        if (bytes.size >= limit) throw OversizedReadException(bytes.size, limit, e) else throw e
    } catch (e: IllegalArgumentException) {
        if (bytes.size >= limit) throw OversizedReadException(bytes.size, limit, e) else throw e
    }
}

internal class MulePhaseTimeoutException(val phase: String, cause: TimeoutCancellationException) : Exception("timed out $phase", cause)

/**
 * Whether progress held for [deliveryRaceLabel] (generated at [deliveryGeneratedAt]) is actually
 * worth delivering to a peer whose own freshly-read DeviceInfo reported [peerRaceLabel]/
 * [peerProgressGeneratedAt] — the bandwidth-saving gate behind
 * [MulePullClient.readDeviceInfo]'s own progressToDeliver/progressRaceLabel params. False when
 * the peer is tracking a different race entirely (delivering here would be actively wrong, not
 * just wasteful), or when it already reports holding this exact generatedAt (delivering again
 * would just resend unchanged data over the air for nothing). Pulled out as a top-level pure
 * function, matching [computeRequestKey]/[ackBatches]'s own precedent, so this decision is
 * directly testable without a live BLE connection.
 */
internal fun shouldDeliverProgress(peerRaceLabel: String, peerProgressGeneratedAt: String?, deliveryRaceLabel: String, deliveryGeneratedAt: String): Boolean =
    peerRaceLabel == deliveryRaceLabel && peerProgressGeneratedAt != deliveryGeneratedAt

/**
 * Deterministically identifies one "give me your data since X" ask so a responder that's
 * already answered it once — e.g. this same puller retrying after a dropped connection, or
 * this same auto-sync tick asking again before its own cursor has advanced — can recognize and
 * replay its cached answer (see PeripheralSyncService's request-response cache) instead of
 * redoing the work. Deliberately NOT a fresh random value per call: a random key could never
 * collide with itself, so could never actually get deduped. Scoped to [pullerDeviceId] so two
 * genuinely different requesters asking the same target for the same data always get their own
 * independent key — each still needs its own real stream + ack cycle regardless of how often
 * the underlying data happens to repeat; this is responder-side work-avoidance for repeats of
 * the *same* ask, not cross-requester data dedup (that's already fully handled elsewhere by
 * `lineNumber` + the per-origin `MuleRepository.lastPulledLineNumber` delta cursor).
 *
 * [maxRecords] is folded in too — two requests that differ only in page size are not the same
 * ask (a responder that cached an earlier, differently-capped answer for this exact key must
 * never replay it for a request now asking for a different page size). [countStatusOnly]
 * likewise — a count-status-filtered answer and a general, unfiltered one are never
 * interchangeable even for the same sinceLineNumber/maxRecords.
 */
internal fun computeRequestKey(
    pullerDeviceId: String,
    originDeviceId: String?,
    originRaceLabel: String?,
    sinceLineNumber: Long,
    maxRecords: Int? = null,
    countStatusOnly: Boolean = false,
): String =
    "$pullerDeviceId:${originDeviceId ?: "self"}:${originRaceLabel.orEmpty()}:$sinceLineNumber:${maxRecords ?: "-"}:$countStatusOnly"

/**
 * Splits [ackedOrigins] and [sinkConfirmedOrigins] across as many separate [AckPayload]s as
 * needed to keep every one of them under [maxEncodedBytes] once JSON-encoded. An
 * ack has no chunking of its own the way the (notify-based) DATA stream does, so an unbounded
 * line-number list has nowhere else to go. Each origin group's own lineNumbers can be split
 * across more than one batch if needed (flattened to individual (origin, lineNumber) entries and
 * regrouped per batch) — a single origin owing more confirmations than fit in one write is
 * exactly the large-backlog case this exists for. [sinkConfirmedOrigins] is kept bounded to a
 * genuine delta (see `PulledRecordDao.getUnrelayedSinkConfirmedLineNumbersForSource`'s own doc),
 * but a source that's been offline a while, or a mule freshly reconnecting after a large backlog
 * piled up (e.g. a 300-runner race), can still owe it more confirmations at once than fit in a
 * single write. Each resulting batch is a fully valid,
 * self-contained [AckPayload] — `PeripheralSyncService.markSynced` already applies every ack as
 * an independent, idempotent update, so sending N small acks instead of one changes nothing
 * about correctness, only how many separate GATT writes it costs. Batch sizing is done by
 * actually encoding each candidate (via [encode]) rather than guessing a safe fixed
 * entries-per-batch count, since device names have no enforced length limit (see
 * NameDeviceScreen) and are part of every batch's fixed overhead.
 *
 * [maxEncodedBytes] defaults to [MuleGattProfile.MAX_SAFE_CHUNK_SIZE_BYTES] (509) — Android
 * hard-caps a single GATT characteristic write at 512 bytes (`GATT_MAX_ATTR_LEN`; confirmed in
 * the field: a write past that throws `IllegalArgumentException`), so this is the one true
 * correctness ceiling for how big a single [AckPayload] batch is *allowed* to be. It says
 * nothing about how many over-the-air ATT packets a write of that size costs, though — that's
 * governed by whatever MTU the connection actually negotiated (REQUESTED_MTU is a request,
 * "Android doesn't guarantee it matches"), and a write whose encoded size exceeds (negotiated MTU
 * − 3) doesn't fail — it silently becomes a multi-PDU "prepared write" transaction instead
 * (`BluetoothGattServerCallback.onExecuteWrite`). TODO.md's Sony-Mule investigation traced a
 * real, 100%-reproducible "timed out acking" failure to exactly that path: an oversized ack (242
 * bytes — comfortably under this 509-byte ceiling, but over what a 247-MTU connection's single
 * PDU can carry) arrived at `PeripheralSyncService.onCharacteristicWriteRequest` as a partial
 * chunk it had no reassembly logic for, decoded as garbage, and the write's own GATT response
 * then simply never came — the central's `write()` call sat until its own ACK_WRITE_TIMEOUT
 * (10s). The real fix was implementing proper prepared-write/onExecuteWrite reassembly on the
 * peripheral side (see that class's own `PendingWrite`/`onExecuteWrite` doc), not shrinking this
 * ceiling — a batch below the fixed per-payload JSON overhead (deviceId, deviceName, field names)
 * isn't achievable anyway, so artificially lowering this just fragments a large confirmation
 * backlog into needlessly many separate writes without preventing the multi-PDU path at all.
 */
internal fun ackBatches(
    deviceId: String,
    deviceName: String,
    ackedOrigins: List<AckedOrigin>,
    sinkConfirmedOrigins: List<AckedOrigin>,
    maxEncodedBytes: Int = MuleGattProfile.MAX_SAFE_CHUNK_SIZE_BYTES,
    encode: (AckPayload) -> String,
): List<AckPayload> {
    // (originDeviceId, originRaceLabel, lineNumber) — flat so batching can split across origins
    // exactly the same way it used to split across a flat uuid list, regrouped back into
    // AckedOrigin groups (preserving each origin's own first-seen order) once a batch's own
    // membership is settled.
    fun regroup(flat: List<Triple<String?, String?, Long>>): List<AckedOrigin> {
        val grouped = LinkedHashMap<Pair<String?, String?>, MutableList<Long>>()
        for ((originDeviceId, originRaceLabel, lineNumber) in flat) {
            grouped.getOrPut(originDeviceId to originRaceLabel) { mutableListOf() }.add(lineNumber)
        }
        return grouped.map { (key, lineNumbers) -> AckedOrigin(key.first, key.second, lineNumbers) }
    }
    fun chunksOf(origins: List<AckedOrigin>, toPayload: (List<AckedOrigin>) -> AckPayload): List<AckPayload> {
        val flat = origins.flatMap { o -> o.lineNumbers.map { Triple(o.originDeviceId, o.originRaceLabel, it) } }
        if (flat.isEmpty()) return emptyList()
        val batches = mutableListOf<AckPayload>()
        var current: List<Triple<String?, String?, Long>> = emptyList()
        for (entry in flat) {
            val candidate = current + entry
            if (current.isNotEmpty() && encode(toPayload(regroup(candidate))).toByteArray(Charsets.UTF_8).size > maxEncodedBytes) {
                batches += toPayload(regroup(current))
                current = listOf(entry)
            } else {
                current = candidate
            }
        }
        batches += toPayload(regroup(current))
        return batches
    }
    return chunksOf(ackedOrigins) { AckPayload(deviceId = deviceId, ackedOrigins = it, deviceName = deviceName) } +
        chunksOf(sinkConfirmedOrigins) {
            AckPayload(deviceId = deviceId, ackedOrigins = emptyList(), deviceName = deviceName, sinkConfirmedOrigins = it)
        }
}

/** The advertisement a [MulePullClient.readDeviceInfo] retry should dial: [fresh] when the caller
 *  has one, else the one just tried. Pure so the choice is testable without a BLE stack. */
internal fun selectRetryAdvertisement(current: AdvertisementDto, fresh: AdvertisementDto?): AdvertisementDto = fresh ?: current

/** True when [address] was last connected to or finished with at [lastUsedAtMillis] and that was
 *  longer than [reuseWindowMillis] ago — long enough that the link BleHardwareService keeps open for
 *  reuse (see its `disconnect`) can no longer be assumed up, and with it the address no longer
 *  assumed valid. Within the window the address is still the one a live link is on (a tick's
 *  consecutive reads/pulls reuse it in ~3ms), so it isn't spent. Never used = not spent. */
internal fun isAddressSpent(lastUsedAtMillis: Long?, nowMillis: Long, reuseWindowMillis: Long): Boolean =
    lastUsedAtMillis != null && nowMillis - lastUsedAtMillis > reuseWindowMillis

/** Returns [current] unless it [isSpent], in which case waits up to [graceMillis] (polling [fresh]
 *  every [pollMillis]) for the peer to be seen under a different, unspent address, and returns that.
 *  If none arrives, returns the last candidate anyway — a peer that doesn't rotate, or a scan that
 *  has gone quiet, must still get dialed. [nowMillis]/[sleep] are injectable so the timing is
 *  testable without real time. */
internal suspend fun awaitUnspentAdvertisement(
    current: AdvertisementDto,
    fresh: suspend () -> AdvertisementDto?,
    isSpent: (String) -> Boolean,
    graceMillis: Long,
    pollMillis: Long,
    nowMillis: () -> Long = System::currentTimeMillis,
    sleep: suspend (Long) -> Unit = { delay(it) },
): AdvertisementDto {
    var candidate = current
    if (!isSpent(candidate.address)) return candidate
    val deadline = nowMillis() + graceMillis
    while (isSpent(candidate.address) && nowMillis() < deadline) {
        sleep(pollMillis)
        candidate = fresh() ?: candidate
    }
    return candidate
}
