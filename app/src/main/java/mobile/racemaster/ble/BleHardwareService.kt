package mobile.racemaster.ble

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.AdvertisingSet
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.ScanSettings
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.ParcelUuid
import android.os.Process
import android.util.Log
import androidx.core.app.NotificationCompat
import com.juul.kable.Advertisement
import com.juul.kable.AndroidPeripheral
import com.juul.kable.KableInitializer
import com.juul.kable.ObsoleteKableApi
import com.juul.kable.Peripheral
import com.juul.kable.Filter
import com.juul.kable.Scanner
import com.juul.kable.ScannerBuilder
import com.juul.kable.State
import com.juul.kable.WriteType
import com.juul.kable.characteristicOf
import com.juul.tuulbox.coroutines.TuulboxCoroutinesInitializer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import mobile.racemaster.mule.AdvertisingRefreshCoalescer
import mobile.racemaster.mule.MuleGattProfile
import mobile.racemaster.util.hasBluetoothAdvertisePermission
import mobile.racemaster.util.hasBluetoothConnectPermission
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid

/** Hosts every raw Bluetooth hardware call (scan, GATT central connect/read/write, GATT server,
 *  advertiser) behind [IBleHardwareCommands], running in its own OS process (`android:process`
 *  in AndroidManifest.xml — that's what actually gives it a separate PID, not anything in this
 *  class itself). Deliberately has **no** reference to `AppContainer`, Room, or DataStore: the
 *  main process passes already-computed bytes in (advertised identity, pre-framed chunk lists)
 *  and gets raw events back (scan results, GATT requests, connection state) via
 *  [IBleHardwareCallback] — it is never told what any of it *means*. That split is enforced here
 *  by what this class's own object graph has access to, not by convention.
 *
 *  Why killing just this process clears a wedge that a graceful stop can't: the suspected failure
 *  mode (confirmed in the field on the connected Xcover4 devices) is a thread blocked inside a
 *  Binder transaction into `com.android.bluetooth` that never returns — cooperative coroutine
 *  cancellation can't unblock a thread parked in a live transaction, but [Process.killProcess]
 *  sends this whole process a kernel-level kill regardless of what any thread is doing, exactly
 *  like [mobile.racemaster.util.restartApp] already proves for the main process today. A `oneway`
 *  AIDL call (see [IBleHardwareCommands.selfDestruct]) is serviced by a fresh Binder thread-pool
 *  thread, never the one that might be stuck — so this works even while this same process is
 *  otherwise wedged.
 *
 *  Bound only, never started independently — there is no case where this process should exist
 *  with nothing wanting to talk to it. Increment 3 (peripheral GATT server + advertiser) still
 *  promotes itself to a *foreground* service though, with its own notification/channel distinct
 *  from `PeripheralSyncService`'s `mule_sync`/`NOTIFICATION_ID=1` — foreground promotion is a
 *  per-process concept, and this process now does the same kind of sustained connectedDevice
 *  work (an always-on GATT server + advertiser) that earned the main process's own service that
 *  promotion. */
@OptIn(ExperimentalUuidApi::class, ExperimentalCoroutinesApi::class)
class BleHardwareService : Service() {

    /** Hands Android the same "what is ours" rule [ScanForwardFilter.isOurs] applies afterwards, as native
     *  [ScanFilter][android.bluetooth.le.ScanFilter]s. Without any, Android 8.1+ stops delivering scan results the moment the
     *  screen turns off (confirmed on humble-ibis, 2026-12-18: 284 results per 30 s, then none within 10 s of the power
     *  button, resuming on wake) — beacons and peers go unseen while an operator's phone is "off". A filtered scan keeps
     *  running; see [ScanForwardFilter]. */
    @OptIn(ObsoleteKableApi::class)
    private fun ScannerBuilder.matchOurAdverts() {
        filters {
            ScanForwardFilter.NATIVE_SERVICE_UUIDS.forEach { uuid -> match { services = listOf(uuid.toKotlinUuid()) } }
            ScanForwardFilter.NATIVE_SERVICE_DATA_UUIDS.forEach { uuid ->
                // Present-with-any-data, spelled as one data byte under a zero mask (what Google's own scans use). A null
                // data is handed to Android as-is on Android 16, whose stack then drops the whole filter and matches
                // everything (seen on witty-warbler's `dumpsys bluetooth_manager`: an empty filter with all the results).
                match { serviceData = listOf(Filter.ServiceData(uuid.toKotlinUuid(), byteArrayOf(0), byteArrayOf(0))) }
            }
        }
    }

    private var callback: IBleHardwareCallback? = null

    // Moved verbatim from MulePullClient (see its own doc, before this plan, for the field
    // evidence behind SCAN_MODE_BALANCED/two-pre-built-Scanners/the retryWhen below) — this
    // process is now the only place a real Kable Scanner is ever constructed.
    @OptIn(ObsoleteKableApi::class)
    private fun buildScanner(scanMode: Int, filtered: Boolean) = Scanner {
        scanSettings = ScanSettings.Builder().setScanMode(scanMode).build()
        if (filtered) matchOurAdverts()
    }

    private val balancedScanner = buildScanner(ScanSettings.SCAN_MODE_BALANCED, filtered = true)
    private val lowLatencyScanner = buildScanner(ScanSettings.SCAN_MODE_LOW_LATENCY, filtered = true)
    private val balancedScannerUnfiltered = buildScanner(ScanSettings.SCAN_MODE_BALANCED, filtered = false)
    private val lowLatencyScannerUnfiltered = buildScanner(ScanSettings.SCAN_MODE_LOW_LATENCY, filtered = false)

    // Which pair the next session uses — see ScanFilterChoice.
    private var scanFiltered = ScanFilterChoice.initial(android.os.Build.VERSION.SDK_INT)

    // Live-switched by setLowLatencyScanning, read by whichever flatMapLatest scanStart below
    // is currently collecting — a command, not a per-session parameter, since a mode change
    // shouldn't have to wait for BleSubprocessConnection.scanEvents() to be re-invoked (see that
    // function's own doc) to take effect.
    private val desiredLowLatencyScanning = MutableStateFlow(false)

    private val scanExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e(TAG, "Uncaught exception running the shared BLE scan", throwable)
    }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + scanExceptionHandler)

    // Non-null only while a main-process caller has an active scanStart; see scanStart/scanStop.
    // There's exactly one logical scan client (the one main process bound to this service), so
    // this doesn't need its own shareIn/subscriber-counting the way MulePullClient's
    // sharedAdvertisements — now wrapping this via IPC — still does for ITS several internal
    // subscribers (MuleSyncEngine, PeerSyncEngine, BeaconScanEngine, ...).
    private var scanJob: Job? = null
    private val scanSession = ScanSessionTracker()
    private val scanRestartPolicy = ScanRestartPolicy(
        maxAgeMillis = BleHardwareTuning.SCAN_MAX_AGE.inWholeMilliseconds,
        maxSilenceMillis = BleHardwareTuning.SCAN_SILENCE_RESTART.inWholeMilliseconds,
    )

    // The native scan for one session. Restarts the underlying scan when the scanner's flow ends
    // without an error (nothing retried that before — it left the scan silently dead while the main
    // process believed it was running) and when it has delivered no advertisement of any kind for
    // BleHardwareTuning.SCAN_SILENCE_RESTART. Both restarts only recreate the native scan; no state outside it is
    // touched, so a restart with nothing around merely finds nothing again. Logged with Log.w — this
    // process has no BleConnectionLog; the main process's scan-health line shows the effect.
    private suspend fun runScanSession() = supervisorScope {
        while (isActive) {
            val lastResultAtMillis = java.util.concurrent.atomic.AtomicLong(android.os.SystemClock.elapsedRealtime())
            // This session's view of the RAW stream — see ScanStallTracker and ScanForwardFilter for why
            // both live here, ahead of the process boundary, rather than in the main process.
            val stallTracker = ScanStallTracker()
            val rawResults = java.util.concurrent.atomic.AtomicInteger()
            val forwardedResults = java.util.concurrent.atomic.AtomicInteger()
            val reporter = launch {
                var untilStats = BleHardwareTuning.SCAN_STATS_INTERVAL.inWholeMilliseconds
                while (true) {
                    delay(BleHardwareTuning.SCAN_STALL_POLL_INTERVAL)
                    if (stallTracker.stallStarted(System.currentTimeMillis())) callback?.onScanStallStarted()
                    untilStats -= BleHardwareTuning.SCAN_STALL_POLL_INTERVAL.inWholeMilliseconds
                    if (untilStats <= 0) {
                        untilStats = BleHardwareTuning.SCAN_STATS_INTERVAL.inWholeMilliseconds
                        callback?.onScanStats(rawResults.getAndSet(0), forwardedResults.getAndSet(0))
                    }
                }
            }
            val filteredThisSession = scanFiltered
            val collector = launch {
                desiredLowLatencyScanning
                    .flatMapLatest { ll ->
                        val scanner = when {
                            filteredThisSession -> if (ll) lowLatencyScanner else balancedScanner
                            else -> if (ll) lowLatencyScannerUnfiltered else balancedScannerUnfiltered
                        }
                        scanner.advertisements
                    }
                    .retryWhen { cause, _ ->
                        if (cause is CancellationException) throw cause
                        Log.w(TAG, "shared BLE scan failed — retrying", cause)
                        delay(BleTuning.SCAN_RETRY_DELAY)
                        true
                    }
                    .collect { advertisement ->
                        lastResultAtMillis.set(android.os.SystemClock.elapsedRealtime())
                        rawResults.incrementAndGet()
                        stallTracker.resultReceived(System.currentTimeMillis())?.let { stall ->
                            callback?.onScanSilenceEnded(stall.silentMillis, stall.denseBefore)
                        }
                        // Everything not ours stops here: it never crosses the process boundary.
                        if (ScanForwardFilter.isOurs(advertisement.name, advertisement.uuids.map { it.toJavaUuid() })) {
                            forwardedResults.incrementAndGet()
                            callback?.onScanResult(advertisement.toDto())
                        }
                    }
            }
            var restartReason: ScanRestartReason? = null
            val startedAtMillis = android.os.SystemClock.elapsedRealtime()
            while (collector.isActive) {
                delay(BleHardwareTuning.SCAN_SILENCE_CHECK_INTERVAL)
                restartReason = scanRestartPolicy.reasonToRestart(
                    startedAtMillis, lastResultAtMillis.get(), android.os.SystemClock.elapsedRealtime(),
                )
                if (restartReason != null) {
                    collector.cancel()
                    break
                }
            }
            collector.join()
            reporter.cancel()
            if (!isActive) break
            val filteredNext = ScanFilterChoice.next(filteredThisSession, restartReason)
            scanFiltered = filteredNext
            if (filteredNext != filteredThisSession) {
                Log.w(TAG, "shared BLE scan was silent — retrying ${if (filteredNext) "with" else "without"} native filters")
            }
            when (restartReason) {
                // A planned replacement, not a failure: straight back on the air, no retry delay.
                ScanRestartReason.TOO_OLD -> {
                    Log.i(TAG, "shared BLE scan is ${BleHardwareTuning.SCAN_MAX_AGE} old — replacing it before Android downgrades it")
                    continue
                }
                ScanRestartReason.SILENT -> Log.w(TAG, "shared BLE scan delivered nothing for ${BleHardwareTuning.SCAN_SILENCE_RESTART} — restarting it")
                null -> Log.w(TAG, "shared BLE scan flow ended — restarting it")
            }
            delay(BleTuning.SCAN_RETRY_DELAY)
        }
    }

    // Everything below, through negotiatedMtus, is moved verbatim from MulePullClient (see its
    // pre-migration doc for the field evidence behind each of these) — this process is now the
    // only place a real Kable Peripheral is ever constructed for the central/connect role.
    //
    // Concurrent maps, @Volatile heldConnection: these are reached both from binder threads (the
    // oneway AIDL entry points, e.g. disconnect) and from coroutines on serviceScope, so a plain
    // map's getOrPut/remove could interleave and corrupt it.
    private val peripherals = java.util.concurrent.ConcurrentHashMap<String, Peripheral>()
    private val peripheralMutexes = java.util.concurrent.ConcurrentHashMap<String, Mutex>()
    private val sharedConnectSemaphore = Semaphore(BleHardwareTuning.MAX_CONCURRENT_CENTRAL_CONNECTS)

    private data class HeldConnection(val address: String, val peripheral: Peripheral, val heldAtMillis: Long = System.currentTimeMillis())
    @Volatile
    private var heldConnection: HeldConnection? = null

    // Set once per address on a fresh connect's own MTU negotiation (see connect's own doc),
    // reused as-is by the held-connection-reuse fast path rather than re-negotiated — MTU is a
    // property of the physical link, which that path never tears down.
    private val negotiatedMtus = java.util.concurrent.ConcurrentHashMap<String, Int>()

    private fun peripheralFor(address: String): Peripheral = peripherals.computeIfAbsent(address) { Peripheral(address) }

    private fun mutexFor(address: String): Mutex = peripheralMutexes.computeIfAbsent(address) { Mutex() }

    // Every connect() request's claim on the connect gates, by its requestId — see ConnectLease's
    // doc. An entry leaves when its connect fails, is abandoned, or the main process ends it with
    // disconnect/cancelConnection.
    private val connectLeases = ConcurrentHashMap<Long, ConnectLease>()

    /** The lease currently holding [address]'s connection (the one `connect` succeeded for and
     *  the main process hasn't ended yet), if any. */
    private fun leaseHolding(address: String): ConnectLease? =
        connectLeases.values.firstOrNull { it.address == address && it.holdsAnything() }

    private fun endLease(lease: ConnectLease) {
        connectLeases.values.remove(lease)
        lease.release()
    }

    /** Undoes a connect() whose caller gave up. Idempotent (see abandonConnect). The native
     *  connection is only torn down if this lease actually held the address's lock — otherwise
     *  whatever connection exists for the address belongs to a different request. */
    private suspend fun teardownAbandonedConnect(requestId: Long, lease: ConnectLease) {
        if (lease.ownsAddress()) {
            val addr = lease.address
            peripherals.remove(addr)?.let { runCatching { it.disconnect() } }
            negotiatedMtus.remove(addr)
            if (heldConnection?.address == addr) heldConnection = null
        }
        lease.release()
        connectLeases.remove(requestId)
    }

    // Every characteristic this process touches (central role) lives under
    // MuleGattProfile.SERVICE_UUID — true of every real call site this plan moved (central
    // connect/read/write/observe), so the AIDL surface only ever needs to carry the
    // characteristic's own UUID, not the service's too.
    private fun characteristicFor(characteristicUuid: ParcelUuid) =
        characteristicOf(MuleGattProfile.SERVICE_UUID.toKotlinUuid(), characteristicUuid.uuid.toKotlinUuid())

    private fun Int.toKableWriteType(): WriteType =
        if (this == BLE_WRITE_TYPE_WITHOUT_RESPONSE) WriteType.WithoutResponse else WriteType.WithResponse

    private fun Advertisement.toDto(): AdvertisementDto {
        val manufacturerData = manufacturerData(MuleGattProfile.ADVERTISING_MANUFACTURER_ID)
        return AdvertisementDto(
            address = identifier,
            name = name,
            rssi = rssi,
            isConnectable = isConnectable,
            uuids = uuids.map { ParcelUuid(it.toJavaUuid()) },
            manufacturerDataByCompanyId = if (manufacturerData != null) {
                mapOf(MuleGattProfile.ADVERTISING_MANUFACTURER_ID to manufacturerData)
            } else {
                emptyMap()
            },
        )
    }

    // --- Peripheral: GATT server + advertiser lifecycle ---------------------------------------
    // Moved from PeripheralSyncService wholesale, including the single-actor-coroutine serializer
    // (peripheralChannel/startPeripheralActorLoop below, was PeripheralSyncService's own
    // txChannel/TxCommand/startTxActorLoop) — see that class's own former doc for the two
    // confirmed field bugs (ADVERTISE_FAILED_ALREADY_STARTED from a racing restart; 22 advertiser
    // restarts in 15s from undebounced peer-nearby flapping) this single-consumer design exists
    // to make impossible by construction. Once gattServer/advertiser/advertisingSet/isAdvertising
    // live here, the only thing that still needed to move was the mechanism serializing access to
    // them — the *policy* driving WHEN to touch them (identity-byte computation, suppression
    // rules) stays in PeripheralSyncService, which now just fires a command here instead of
    // mutating these fields itself.
    //
    // buildPrimaryAdvertiseData()/buildScanResponseData() themselves stay in PeripheralSyncService
    // (they read main-process-only business state: deviceName, servingState, currentMode, ...) —
    // this process is handed already-built AdvertiseData objects and never asked to recompute
    // them; see [PeripheralCommand.EnsureUp]/[PeripheralCommand.UpdateIdentity].
    private var gattServer: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null

    @Volatile
    private var advertisingSet: AdvertisingSet? = null

    @Volatile
    private var advertisingSetUnsupported = false

    @Volatile
    private var pendingAdvertisingStart: CompletableDeferred<Int>? = null
    private var pendingServiceAdded: CompletableDeferred<Int>? = null

    @Volatile
    private var isAdvertising = false

    // Read fresh by startAdvertisingAttempt on every (re)start — set only from
    // PeripheralCommand.EnsureUp, which is the only command that can actually start a *fresh*
    // advertising session (see startAdvertisingSetAttempt/startLegacyAdvertisingAttempt).
    private var lowLatencyAdvertising = false

    // The most recently requested advertised identity — written by both EnsureUp (a fresh start)
    // and UpdateIdentity (a live refresh, via the coalescer below), read by
    // startLegacyAdvertisingAttempt/startAdvertisingSetAttempt/doRefreshAdvertisedIdentity.
    // @Volatile: written from this actor's own coroutine, read from the same coroutine only in
    // practice, but kept Volatile to match every other cross-call field here defensively.
    @Volatile
    private var latestPrimary: AdvertiseData? = null

    @Volatile
    private var latestScanResponse: AdvertiseData? = null

    // Correlates whichever UpdateIdentity/EnsureUp call's bytes actually ended up being applied
    // by a coalesced flush back to a requestId the main process can log against — see
    // startPeripheralActorLoop's own doc for why a flush can't correlate to any one single
    // request when several got coalesced into it.
    private var lastIdentityRequestId: Long = 0L

    // GATT-server-side connected-centrals table — the peripheral role's own counterpart to
    // peripherals/heldConnection above (the central role's). Populated/cleared by
    // gattServerCallback.onConnectionStateChange, read by sendGattResponse/sendNotifyChunksPaced
    // to resolve an address (all the main process ever sends) back to the BluetoothDevice native
    // APIs actually need.
    private val connectedDevices = ConcurrentHashMap<String, BluetoothDevice>()

    // When each inbound GATT link last did anything, so the stale-state sweep can tell a link that is merely
    // quiet from one the stack kept after its far end was gone — see StaleLinkSweep's doc for the field evidence.
    // cancelAskedAt records links already asked to drop, so a survivor can be told from one not yet tried.
    private val inboundActivityAt = ConcurrentHashMap<String, Long>()
    private val staleLinkCancelAskedAt = ConcurrentHashMap<String, Long>()
    @Volatile
    private var lastGattServerRebuildAtMillis = 0L

    private fun touchInbound(address: String) {
        inboundActivityAt[address] = System.currentTimeMillis()
    }

    // One chunk of a central's "prepared write" (long write) — see PeripheralSyncService's former
    // PendingWrite doc for why a write can arrive this way at all (ACK writes over ~244 bytes,
    // confirmed in the field). Pure ATT-layer mechanics with no business meaning — answered here
    // with zero IPC, exactly like onDescriptorWriteRequest below — so this stays local to
    // wherever gattServer itself lives, same reasoning as every other raw-mechanics field here.
    private data class PendingWrite(val characteristicUuid: UUID, val offset: Int, val value: ByteArray)
    private val pendingPreparedWrites = java.util.concurrent.ConcurrentHashMap<String, MutableList<PendingWrite>>()

    // Increment 5: real ACK writes (the only thing observed using a prepared/long write at all —
    // see PendingWrite's own doc, "~244 bytes") stay nowhere near this, but nothing before this
    // enforced any limit on how much a client could queue before calling executeWrite — and
    // onExecuteWrite's reassembled result crosses the IPC boundary as one byte[] parameter (see
    // its own doc), so an unbounded queue is this process's own version of the same
    // Binder-transaction-size risk BleSubprocessConnection.batchedForBinderSafety exists to avoid
    // on the outbound side. Tracked here (not just capped post-reassembly, main-process-side)
    // because this side is the one that can actually stop the oversized relay from happening at
    // all. An address in this set had its queue dropped for exceeding the cap; onExecuteWrite
    // fails that transaction outright rather than reassembling a truncated, corrupt result.
    private val preparedWriteOverflowed: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    // Bridges BluetoothGattServerCallback.onNotificationSent (a callback, not a suspend
    // completion) into something sendNotifyChunksPaced's own paced suspend loop can await one
    // chunk at a time — keyed by address since the platform callback only ever gives
    // (device, status), no characteristic/request correlator. See sendNotifyChunksPaced's own
    // doc for why this collapses PeripheralSyncService's former sendChunked/sendPeerPullData
    // pacing AND startChunkWatchdogLoop's stall detection into one mechanism.
    private val pendingNotificationSent = ConcurrentHashMap<String, CompletableDeferred<Int>>()

    private fun serverCharacteristicFor(characteristicUuid: ParcelUuid): BluetoothGattCharacteristic? =
        gattServer?.getService(MuleGattProfile.SERVICE_UUID)?.getCharacteristic(characteristicUuid.uuid)

    private sealed interface PeripheralCommand {
        data class EnsureUp(
            val requestId: Long,
            val freshActivation: Boolean,
            val lowLatency: Boolean,
            val primary: AdvertiseData,
            val scanResponse: AdvertiseData?,
        ) : PeripheralCommand
        data class TearDown(val requestId: Long) : PeripheralCommand
        data class UpdateIdentity(val requestId: Long, val primary: AdvertiseData, val scanResponse: AdvertiseData?) : PeripheralCommand
        data class SetSuppressed(val suppressed: Boolean) : PeripheralCommand
        /** Closes the GATT server (dropping every link it holds) and stops advertising; the main process's next
         *  EnsureUp finds "no GATT server" and rebuilds both. Sent by the stale-state sweep, never by the main process. */
        data object RebuildGattServer : PeripheralCommand
    }

    // UNLIMITED — same reasoning as PeripheralSyncService's former txChannel: every command is
    // tiny and rare (at most a handful per second during the worst field-observed flapping), so
    // every producer (the Binder thread servicing each oneway AIDL call) can use a
    // non-suspending trySend.
    private val peripheralChannel = Channel<PeripheralCommand>(Channel.UNLIMITED)

    // See PeripheralSyncService's former startTxActorLoop doc for the full field-evidence
    // history this coalescing mechanism answers to — unchanged here beyond which process runs
    // it. AdvertisingRefreshCoalescer itself has no Android/coroutine dependency (see its own
    // doc), so it's safe for this process to import and reuse directly rather than needing its
    // own copy.
    private fun startPeripheralActorLoop() {
        serviceScope.launch {
            val coalescer = AdvertisingRefreshCoalescer(BleHardwareTuning.IDENTITY_REFRESH_DEBOUNCE.inWholeMilliseconds)
            while (isActive) {
                // advertisingSet is non-null only while a live set can take an in-place update (no address change), which
                // is the one kind of refresh a suppressed (paired) phone may still do: see nextCheckDelayMillis.
                val waitMs = coalescer.nextCheckDelayMillis(System.currentTimeMillis(), inPlaceUpdateAvailable = isAdvertising && advertisingSet != null)
                val command = if (waitMs == null) {
                    peripheralChannel.receive()
                } else {
                    withTimeoutOrNull(waitMs.milliseconds) { peripheralChannel.receive() }
                }
                if (command == null) {
                    doRefreshAdvertisedIdentity()
                    coalescer.onRefreshed()
                    continue
                }
                when (command) {
                    is PeripheralCommand.UpdateIdentity -> {
                        latestPrimary = command.primary
                        latestScanResponse = command.scanResponse
                        lastIdentityRequestId = command.requestId
                        coalescer.onDirty(System.currentTimeMillis())
                    }
                    is PeripheralCommand.SetSuppressed -> coalescer.onSuppressionChanged(command.suppressed, System.currentTimeMillis())
                    is PeripheralCommand.EnsureUp -> handleEnsureUp(command)
                    is PeripheralCommand.RebuildGattServer -> {
                        callback?.onAdvertisingDiagnostic("real stop: stale-link sweep closing the GATT server (links survived a cancel)")
                        tearDownGattServerAndAdvertisingInternal()
                        // Closing the server ends its links without a disconnect callback for each, so say so.
                        for (address in connectedDevices.keys.toList()) {
                            forgetInboundLink(address)
                            callback?.onConnectionStateChanged(address, false, 0)
                        }
                        inboundActivityAt.clear()
                        staleLinkCancelAskedAt.clear()
                    }
                    is PeripheralCommand.TearDown -> {
                        tearDownGattServerAndAdvertisingInternal()
                        callback?.onAdvertisingSuccess(command.requestId)
                    }
                }
            }
        }
    }

    // Was PeripheralSyncService.handleEnsureUp — identical branch structure, now reading
    // gattServer/isAdvertising directly since nothing else in this process can be mutating them
    // concurrently (same "only this actor ever touches these" guarantee the move was for).
    private suspend fun handleEnsureUp(command: PeripheralCommand.EnsureUp) {
        lowLatencyAdvertising = command.lowLatency
        latestPrimary = command.primary
        latestScanResponse = command.scanResponse
        // PeripheralSyncService re-sends EnsureUp every RADIO_STATE_POLL_INTERVAL, and nearly every
        // one finds everything already up and does nothing. lastIdentityRequestId must only move when
        // this one actually starts something: otherwise it overwrites the id of a pending identity
        // update, the in-place refresh that follows reports THIS id, and the main process logs an
        // in-place update as "[advertise] started" (field-measured: 475 "started" vs 264 "in place"
        // on one leaf over a night, 93% of the "started" within 2.5 s of an identity build).
        val reason = ensureUpStartReason(command.freshActivation, gattServer != null, isAdvertising) ?: return
        lastIdentityRequestId = command.requestId
        callback?.onAdvertisingDiagnostic("real start: $reason")
        if (command.freshActivation) {
            tearDownGattServerAndAdvertisingInternal()
        }
        if (gattServer == null) {
            startGattServerAndAdvertising(command.requestId)
        } else if (!isAdvertising) {
            retryAdvertisingOnly(command.requestId)
        }
    }

    private fun tearDownGattServerAndAdvertisingInternal() {
        stopAdvertisingIfPossible()
        closeGattServerIfPossible()
        gattServer = null
    }

    // On API 26+ (the advertisingSet path), this updates the broadcast payload in place via
    // AdvertisingSet.setAdvertisingData/setScanResponseData — see PeripheralSyncService's former
    // doRefreshAdvertisedIdentity doc for the full field evidence on why that in-place update is
    // the entire point (no BLE address rotation, unlike stop+restart). lastIdentityRequestId is
    // reported back via onAdvertisingSuccess purely so PeripheralSyncService's own
    // bleConnectionLog trace has something to correlate against; there is no native completion
    // callback for setAdvertisingData/setScanResponseData itself to wait on.
    @SuppressLint("MissingPermission")
    private suspend fun doRefreshAdvertisedIdentity() {
        if (!isAdvertising) return
        if (!hasAdvertisePermission()) return
        val primary = latestPrimary ?: return
        val advertisingSetLocal = advertisingSet
        if (advertisingSetLocal != null) {
            advertisingSetLocal.setAdvertisingData(primary)
            latestScanResponse?.let { advertisingSetLocal.setScanResponseData(it) }
            callback?.onAdvertisingSuccess(lastIdentityRequestId)
            return
        }
        val advertiserLocal = advertiser ?: return
        // No live set to update in place, so this one stops and restarts the advertiser — the only
        // refresh that changes the on-air address. Reported so a restart is never anonymous.
        callback?.onAdvertisingDiagnostic("real restart: identity refresh found no advertising set (stop + start)")
        advertiserLocal.stopAdvertising(advertiseCallback)
        delay(BleHardwareTuning.ADVERTISING_RESTART_SETTLE_DELAY)
        startAdvertisingAttempt(advertiserLocal, lastIdentityRequestId)
    }

    @SuppressLint("MissingPermission")
    private suspend fun startGattServerAndAdvertising(requestId: Long) {
        if (!hasConnectPermission() || !hasAdvertisePermission()) return
        val bluetoothManager = getSystemService(BluetoothManager::class.java) ?: return
        val adapter = bluetoothManager.adapter ?: return
        if (!adapter.isEnabled) return

        // See PeripheralSyncService's former startGattServerAndAdvertising doc (XCover7/
        // witty-warbler field evidence) for why a null return here gets its own explicit report
        // rather than silently retrying forever.
        val server = bluetoothManager.openGattServer(this, gattServerCallback)
        if (server == null) {
            Log.w(TAG, "openGattServer() returned null — BLE GATT-server registration slots may be exhausted")
            callback?.onAdvertisingFailure(requestId, BleSubprocessConnection.OPEN_GATT_SERVER_FAILED_REASON)
            return
        }
        gattServer = server

        val deviceInfoCharacteristic = BluetoothGattCharacteristic(
            MuleGattProfile.DEVICE_INFO_CHARACTERISTIC_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ,
        )
        val controlCharacteristic = BluetoothGattCharacteristic(
            MuleGattProfile.CONTROL_CHARACTERISTIC_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_WRITE,
        )
        val dataCharacteristic = BluetoothGattCharacteristic(
            MuleGattProfile.DATA_CHARACTERISTIC_UUID,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ,
        ).apply {
            addDescriptor(
                BluetoothGattDescriptor(
                    CLIENT_CHARACTERISTIC_CONFIG_UUID,
                    BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
                ),
            )
        }
        val ackCharacteristic = BluetoothGattCharacteristic(
            MuleGattProfile.ACK_CHARACTERISTIC_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_WRITE,
        )
        val progressCharacteristic = BluetoothGattCharacteristic(
            MuleGattProfile.PROGRESS_CHARACTERISTIC_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_WRITE,
        )
        val announcedRacesCharacteristic = BluetoothGattCharacteristic(
            MuleGattProfile.ANNOUNCED_RACES_CHARACTERISTIC_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_WRITE,
        )
        val peerHelloCharacteristic = BluetoothGattCharacteristic(
            MuleGattProfile.PEER_HELLO_CHARACTERISTIC_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_WRITE,
        )
        val peerSinceCharacteristic = BluetoothGattCharacteristic(
            MuleGattProfile.PEER_SINCE_CHARACTERISTIC_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ,
        )
        val peerPullDataCharacteristic = BluetoothGattCharacteristic(
            MuleGattProfile.PEER_PULL_DATA_CHARACTERISTIC_UUID,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ,
        ).apply {
            addDescriptor(
                BluetoothGattDescriptor(
                    CLIENT_CHARACTERISTIC_CONFIG_UUID,
                    BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
                ),
            )
        }
        val peerPushDataCharacteristic = BluetoothGattCharacteristic(
            MuleGattProfile.PEER_PUSH_DATA_CHARACTERISTIC_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_WRITE,
        )
        val peerResendCharacteristic = BluetoothGattCharacteristic(
            MuleGattProfile.PEER_RESEND_CHARACTERISTIC_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_WRITE,
        )
        val peerPushStatusCharacteristic = BluetoothGattCharacteristic(
            MuleGattProfile.PEER_PUSH_STATUS_CHARACTERISTIC_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ,
        )

        val service = BluetoothGattService(MuleGattProfile.SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
            addCharacteristic(deviceInfoCharacteristic)
            addCharacteristic(controlCharacteristic)
            addCharacteristic(dataCharacteristic)
            addCharacteristic(ackCharacteristic)
            addCharacteristic(progressCharacteristic)
            addCharacteristic(announcedRacesCharacteristic)
            addCharacteristic(peerHelloCharacteristic)
            addCharacteristic(peerSinceCharacteristic)
            addCharacteristic(peerPullDataCharacteristic)
            addCharacteristic(peerPushDataCharacteristic)
            addCharacteristic(peerResendCharacteristic)
            addCharacteristic(peerPushStatusCharacteristic)
        }
        // addService() is fire-and-forget — see PeripheralSyncService's former doc for the
        // confirmed field race (a connect landing before onServiceAdded fires sees "service not
        // found") this bounded wait closes.
        val serviceAdded = CompletableDeferred<Int>()
        pendingServiceAdded = serviceAdded
        server.addService(service)
        val status = withTimeoutOrNull(BleHardwareTuning.SERVICE_ADD_TIMEOUT) { serviceAdded.await() }
        pendingServiceAdded = null
        when {
            status == null -> {
                Log.w(TAG, "addService() never confirmed via onServiceAdded within ${BleHardwareTuning.SERVICE_ADD_TIMEOUT} — advertising anyway")
                callback?.onServiceAddFailedOrTimedOut(requestId, SERVICE_ADD_TIMED_OUT_STATUS)
            }
            status != BluetoothGatt.GATT_SUCCESS -> {
                Log.w(TAG, "addService() failed with status=$status")
                callback?.onServiceAddFailedOrTimedOut(requestId, status)
            }
        }

        startAdvertising(adapter, requestId)
    }

    @SuppressLint("MissingPermission")
    private suspend fun startAdvertising(adapter: BluetoothAdapter, requestId: Long) {
        if (!hasAdvertisePermission()) return
        val advertiserLocal = adapter.bluetoothLeAdvertiser ?: return
        advertiser = advertiserLocal
        startAdvertisingAttempt(advertiserLocal, requestId)
    }

    // See PeripheralSyncService's former startAdvertisingAttempt doc (TODO.md's "advertiser
    // liveness" entry) for the full field evidence behind awaiting a bounded response here
    // rather than trusting a callback to always eventually arrive.
    @SuppressLint("MissingPermission")
    private suspend fun startAdvertisingAttempt(advertiserLocal: BluetoothLeAdvertiser, requestId: Long) {
        val started = CompletableDeferred<Int>()
        pendingAdvertisingStart = started
        if (!advertisingSetUnsupported) {
            startAdvertisingSetAttempt(advertiserLocal)
        } else {
            startLegacyAdvertisingAttempt(advertiserLocal)
        }
        val status = withTimeoutOrNull(BleHardwareTuning.ADVERTISING_START_LIVENESS_TIMEOUT) { started.await() }
        pendingAdvertisingStart = null
        if (status == null) {
            isAdvertising = false
            callback?.onAdvertisingFailure(requestId, "start never confirmed within ${BleHardwareTuning.ADVERTISING_START_LIVENESS_TIMEOUT}")
        } else if (status != AdvertisingSetCallback.ADVERTISE_SUCCESS) {
            callback?.onAdvertisingFailure(requestId, failureReasonFor(status))
        } else {
            callback?.onAdvertisingSuccess(requestId)
        }
    }

    // DATA_TOO_LARGE gets its own stable sentinel string (rather than "status=3") because
    // PeripheralSyncService's own collector pattern-matches on it specifically to decide whether
    // to retry with a smaller payload — see BleSubprocessConnection.ADVERTISE_FAILED_DATA_TOO_LARGE_REASON's
    // own doc for why that decision can't be made here: only the main process knows how to build
    // a smaller AdvertiseData (it owns buildScanResponseData's degrading-attempt logic).
    private fun failureReasonFor(status: Int): String =
        if (status == AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE) {
            BleSubprocessConnection.ADVERTISE_FAILED_DATA_TOO_LARGE_REASON
        } else {
            "status=$status"
        }

    // API 24/25 fallback — see startAdvertisingSetAttempt's own doc for the API 26+ path every
    // real device this app currently ships to actually takes.
    @SuppressLint("MissingPermission")
    private fun startLegacyAdvertisingAttempt(advertiserLocal: BluetoothLeAdvertiser) {
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(if (lowLatencyAdvertising) AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY else AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(true)
            .build()
        advertiserLocal.startAdvertising(settings, latestPrimary ?: emptyAdvertiseData(), latestScanResponse, advertiseCallback)
    }

    // API 26+ — the path every real device this app currently ships to actually takes. See
    // PeripheralSyncService's former startAdvertisingSetAttempt doc for why legacyMode(true) and
    // why this is the entire point of this path (doRefreshAdvertisedIdentity's in-place update).
    @SuppressLint("MissingPermission")
    private fun startAdvertisingSetAttempt(advertiserLocal: BluetoothLeAdvertiser) {
        val parameters = AdvertisingSetParameters.Builder()
            .setLegacyMode(true)
            .setConnectable(true)
            .setScannable(true)
            .setInterval(if (lowLatencyAdvertising) AdvertisingSetParameters.INTERVAL_LOW else AdvertisingSetParameters.INTERVAL_MEDIUM)
            .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_MEDIUM)
            .build()
        advertiserLocal.startAdvertisingSet(
            parameters, latestPrimary ?: emptyAdvertiseData(), latestScanResponse, null, null, advertisingSetCallback,
        )
    }

    // Bootstrap default for the vanishingly unlikely case EnsureUp's own freshly-passed primary
    // somehow never got set (handleEnsureUp always sets latestPrimary itself before reaching
    // here, so this is defensive, not an expected path) — a bare service UUID, matching
    // PeripheralSyncService's own buildPrimaryAdvertiseData degenerate (muleSyncEnabled=false)
    // case, so the worst case here is never worse than what already shipped.
    private fun emptyAdvertiseData(): AdvertiseData = AdvertiseData.Builder().setIncludeDeviceName(false).build()

    @SuppressLint("MissingPermission")
    private suspend fun retryAdvertisingOnly(requestId: Long) {
        if (!hasAdvertisePermission()) return
        val bluetoothManager = getSystemService(BluetoothManager::class.java) ?: return
        val adapter = bluetoothManager.adapter ?: return
        if (!adapter.isEnabled) return
        startAdvertising(adapter, requestId)
    }

    // API 24/25 fallback callback — see startLegacyAdvertisingAttempt's own doc. On a real
    // device (API 26+) advertisingSetCallback below is what actually fires. DATA_TOO_LARGE no
    // longer retries itself here (unlike PeripheralSyncService's former advertiseCallback) — this
    // process has no way to build a smaller payload, so it just reports the failure upward via
    // startAdvertisingAttempt's own onAdvertisingFailure and lets the main process decide.
    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            pendingAdvertisingStart?.complete(ADVERTISE_SUCCESS_STATUS)
            isAdvertising = true
        }

        override fun onStartFailure(errorCode: Int) {
            pendingAdvertisingStart?.complete(errorCode)
            isAdvertising = false
        }
    }

    // API 26+ companion to advertiseCallback above.
    private val advertisingSetCallback = object : AdvertisingSetCallback() {
        override fun onAdvertisingSetStarted(advertisingSetStarted: AdvertisingSet?, txPower: Int, status: Int) {
            callback?.onAdvertisingDiagnostic("set started: status=$status")
            pendingAdvertisingStart?.complete(status)
            if (status == ADVERTISE_SUCCESS) {
                advertisingSet = advertisingSetStarted
                isAdvertising = true
                return
            }
            advertisingSet = null
            if (status == AdvertiseCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED) {
                Log.w(TAG, "This device's BLE controller doesn't actually support advertising sets — falling back to legacy advertising from now on")
                advertisingSetUnsupported = true
            }
            isAdvertising = false
        }

        override fun onAdvertisingSetStopped(advertisingSetStopped: AdvertisingSet?) {
            callback?.onAdvertisingDiagnostic("set stopped by the stack or by us (isAdvertising=$isAdvertising)")
            advertisingSet = null
        }

        // Not yet known whether the stack disables a connectable set when a central connects and
        // re-enables it afterwards (the moment the controller may roll a new private address). Logged so
        // a rotation can be lined up against a connection from this side instead of inferred from the
        // scanner's.
        override fun onAdvertisingEnabled(set: AdvertisingSet?, enable: Boolean, status: Int) {
            callback?.onAdvertisingDiagnostic("set ${if (enable) "enabled" else "disabled"}: status=$status")
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopAdvertisingIfPossible() {
        if (hasAdvertisePermission()) {
            if (advertisingSet != null) {
                advertiser?.stopAdvertisingSet(advertisingSetCallback)
            } else {
                advertiser?.stopAdvertising(advertiseCallback)
            }
        }
        isAdvertising = false
        advertisingSet = null
    }

    @SuppressLint("MissingPermission")
    private fun closeGattServerIfPossible() {
        if (hasConnectPermission()) {
            gattServer?.close()
        }
    }

    // --- Peripheral: GATT server callback ------------------------------------------------------
    // Pure raw-mechanics here: read/write requests are relayed to the main process verbatim
    // (onGattReadRequest/onGattWriteRequest) with zero business interpretation — every
    // handleWrite/onCharacteristicReadRequest branch that used to live in PeripheralSyncService's
    // own BluetoothGattServerCallback stays there, now reacting to these relayed events instead
    // of a direct platform override. onDescriptorWriteRequest and the prepared-write queueing
    // below are the two exceptions — pure ATT-layer mechanics with no business meaning at all,
    // answered locally with zero IPC.
    private val gattServerCallback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService?) {
            pendingServiceAdded?.complete(status)
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic,
        ) {
            touchInbound(device.address)
            callback?.onGattReadRequest(device.address, requestId, ParcelUuid(characteristic.uuid), offset)
        }

        @SuppressLint("MissingPermission")
        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray,
        ) {
            touchInbound(device.address)
            if (preparedWrite) {
                val queued = pendingPreparedWrites.computeIfAbsent(device.address) { mutableListOf() }
                val queuedBytes = queued.sumOf { it.value.size } + value.size
                if (queuedBytes > BleHardwareTuning.MAX_PREPARED_WRITE_QUEUE_BYTES) {
                    pendingPreparedWrites.remove(device.address)
                    preparedWriteOverflowed += device.address
                    Log.w(TAG, "prepared-write queue from ${device.address} exceeded ${BleHardwareTuning.MAX_PREPARED_WRITE_QUEUE_BYTES} bytes — dropping")
                    if (responseNeeded) {
                        runCatching { gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH, offset, value) }
                    }
                    return
                }
                queued.add(PendingWrite(characteristic.uuid, offset, value))
                if (responseNeeded) {
                    runCatching { gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value) }
                }
                return
            }
            callback?.onGattWriteRequest(device.address, requestId, ParcelUuid(characteristic.uuid), responseNeeded, offset, value)
        }

        // Reassembles a completed "prepared write" (long write) once the central tells us to
        // commit it — see PendingWrite's own doc. Relayed onward exactly like an ordinary
        // (non-prepared) write, with responseNeeded always true — see PeripheralSyncService's
        // former onExecuteWrite doc for why (the ATT spec always expects a response to an
        // execute-write request, with no per-characteristic parameter the way an ordinary write
        // has).
        @SuppressLint("MissingPermission")
        override fun onExecuteWrite(device: BluetoothDevice, requestId: Int, execute: Boolean) {
            touchInbound(device.address)
            val queued = pendingPreparedWrites.remove(device.address).orEmpty()
            if (preparedWriteOverflowed.remove(device.address)) {
                // The queue was already dropped mid-stream for exceeding BleHardwareTuning.MAX_PREPARED_WRITE_QUEUE_BYTES
                // — reassembling whatever's left in `queued` (nothing, or a fresh partial queue
                // started since) would silently relay a truncated, corrupt payload. Fail the
                // whole transaction outright instead; never relayed, so business logic never
                // sees it at all.
                runCatching { gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null) }
                return
            }
            if (!execute || queued.isEmpty()) {
                runCatching { gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null) }
                return
            }
            val byCharacteristic = queued.groupBy { it.characteristicUuid }
            for ((characteristicUuid, chunks) in byCharacteristic) {
                val reassembled = chunks.sortedBy { it.offset }.fold(ByteArray(0)) { acc, chunk -> acc + chunk.value }
                callback?.onGattWriteRequest(device.address, requestId, ParcelUuid(characteristicUuid), true, 0, reassembled)
            }
        }

        @SuppressLint("MissingPermission")
        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray,
        ) {
            // Central enabling/disabling notifications — no business meaning, acknowledged
            // locally so the central's own stack is happy; see this class's own doc.
            touchInbound(device.address)
            if (responseNeeded) {
                runCatching { gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null) }
            }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            touchInbound(device.address)
            pendingNotificationSent.remove(device.address)?.complete(status)
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connectedDevices[device.address] = device
                touchInbound(device.address)
            }
            if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                connectedDevices.remove(device.address)
                inboundActivityAt.remove(device.address)
                staleLinkCancelAskedAt.remove(device.address)
                pendingPreparedWrites.remove(device.address)
                preparedWriteOverflowed.remove(device.address)
                pendingNotificationSent.remove(device.address)?.completeExceptionally(CancellationException("disconnected"))
            }
            callback?.onConnectionStateChanged(device.address, newState == BluetoothProfile.STATE_CONNECTED, status)
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            touchInbound(device.address)
            callback?.onMtuChanged(device.address, mtu)
        }
    }

    private val binder = object : IBleHardwareCommands.Stub() {
        override fun registerCallback(cb: IBleHardwareCallback?) {
            callback = cb
        }

        override fun ping(requestId: Long) {
            callback?.onPong(requestId)
        }

        // Deliberately no graceful teardown first — the whole premise is that the radio may be
        // wedged below anything a normal teardown could reach anyway, same reasoning as
        // util/AppRestart.kt's existing whole-process restart. See this class's own doc for why
        // this still runs even if some other thread in this process is permanently stuck.
        override fun selfDestruct(requestId: Long) {
            Process.killProcess(Process.myPid())
        }

        // --- Central scanning — real, see BleHardwareService's own scanner/toDto fields above.

        // A start for the session already running keeps the running scan (if it is still alive); a
        // start for a different session replaces it, so a main-process-requested restart really does
        // restart the native scan. See ScanSessionTracker for why scanStop below must be tied to the
        // session too.
        override fun scanStart(requestId: Long, lowLatency: Boolean) {
            desiredLowLatencyScanning.value = lowLatency
            val isNewSession = scanSession.begin(requestId)
            if (!isNewSession && scanJob?.isActive == true) return
            scanJob?.cancel()
            scanJob = serviceScope.launch { runScanSession() }
        }

        override fun scanStop(requestId: Long) {
            if (!scanSession.end(requestId)) return
            scanJob?.cancel()
            scanJob = null
        }

        override fun setLowLatencyScanning(lowLatency: Boolean) {
            desiredLowLatencyScanning.value = lowLatency
        }

        // Composite connect — mirrors MulePullClient's former connectOrEvict exactly (see its
        // pre-migration doc): held-connection reuse fast path, otherwise evict-if-not-Disconnected
        // defensively, fresh connect, settle delay, MTU negotiation. Also acquires
        // sharedConnectSemaphore/mutexFor(address) — through a [ConnectLease], see its doc — and on
        // success deliberately leaves them held: there is no single Kotlin block spanning "connect
        // through whatever read/write/observe calls the main process makes next through its own
        // disconnect/cancelConnection call" the way MulePullClient's old withPermit{withLock{...}}
        // block was, since those are now separate IPC round trips. disconnect/cancelConnection
        // below end the lease on the normal path; abandonConnect ends it if the main process gave
        // up on this request first. See BleSubprocessConnection.connect's own doc.
        override fun connect(requestId: Long, address: String?) {
            val addr = address ?: return
            val lease = ConnectLease(addr, sharedConnectSemaphore, mutexFor(addr))
            connectLeases[requestId] = lease
            lease.job = serviceScope.launch {
                try {
                    lease.acquire()
                    // Abandoned while queued (or between the two gates): stop before touching the radio.
                    ensureActive()
                    val held = heldConnection
                    if (held != null && held.address == addr && held.peripheral.state.value is State.Connected) {
                        heldConnection = null
                        callback?.onConnectResult(requestId, ConnectResultDto(true, negotiatedMtus[addr], null, null))
                        return@launch
                    }
                    if (held != null) {
                        heldConnection = null
                        withContext(NonCancellable) { runCatching { held.peripheral.disconnect() } }
                    }
                    val peripheral = peripheralFor(addr)
                    val stateBeforeConnect = peripheral.state.value
                    if (stateBeforeConnect !is State.Disconnected) {
                        Log.w(TAG, "peripheral not Disconnected before connect (was $stateBeforeConnect) — disconnecting first: address=$addr")
                        runCatching { peripheral.disconnect() }
                    }
                    try {
                        withTimeout(CONNECT_TIMEOUT) { peripheral.connect() }
                    } catch (e: Throwable) {
                        // An abandon (plain cancellation) is the outer handler's to clean up; only
                        // this connect's own timeout or a real failure is reported as one here.
                        if (e is CancellationException && e !is TimeoutCancellationException) throw e
                        peripherals.remove(addr)
                        if (heldConnection?.address == addr) heldConnection = null
                        withContext(NonCancellable) { runCatching { peripheral.disconnect() } }
                        lease.release()
                        connectLeases.remove(requestId)
                        callback?.onConnectResult(requestId, ConnectResultDto(false, null, null, e.message ?: e.toString()))
                        return@launch
                    }
                    delay(BleHardwareTuning.CONNECT_SETTLE_DELAY)
                    val negotiatedMtu = runCatching { (peripheral as? AndroidPeripheral)?.requestMtu(BleTuning.REQUESTED_MTU) }.getOrNull()
                    if (negotiatedMtu != null) negotiatedMtus[addr] = negotiatedMtu
                    callback?.onConnectResult(requestId, ConnectResultDto(true, negotiatedMtu ?: negotiatedMtus[addr], null, null))
                } catch (e: CancellationException) {
                    withContext(NonCancellable) { teardownAbandonedConnect(requestId, lease) }
                    throw e
                }
            }
        }

        // The main process stopped waiting for connect(connectRequestId) — see the AIDL doc. Two
        // cases: the coroutine is still running (cancel it; its own handler above tears down), or
        // it already finished having delivered a result nobody took (tear down here). A cancel
        // that lands after the coroutine's last suspension point doesn't throw into its handler —
        // it lets the body finish with both gates still held — hence the completion hook, which is
        // a no-op in every case where the handler already ran (teardown is idempotent).
        override fun abandonConnect(connectRequestId: Long) {
            val lease = connectLeases[connectRequestId] ?: return
            val job = lease.job
            if (job != null && job.isActive) {
                job.cancel()
                job.invokeOnCompletion {
                    serviceScope.launch { withContext(NonCancellable) { teardownAbandonedConnect(connectRequestId, lease) } }
                }
            } else {
                serviceScope.launch { withContext(NonCancellable) { teardownAbandonedConnect(connectRequestId, lease) } }
            }
        }

        // The "it went fine" half of ending a connection — see BleSubprocessConnection.disconnect's
        // own doc. No actual native disconnect: holds the link open for a possible next caller,
        // exactly like MulePullClient's former endConnection(succeeded = true)/heldConnection.
        override fun disconnect(requestId: Long, address: String?) {
            val addr = address ?: return
            val lease = leaseHolding(addr)
            if (lease == null) {
                // Already ended (e.g. abandoned) — nothing of this request's to release, and
                // releasing anyway is exactly the over-release ConnectLease exists to prevent.
                callback?.onDisconnectResult(requestId, true)
                return
            }
            val peripheral = peripherals[addr]
            if (peripheral != null) heldConnection = HeldConnection(addr, peripheral)
            endLease(lease)
            callback?.onDisconnectResult(requestId, true)
        }

        // The "something went wrong" half — mirrors MulePullClient's former
        // endConnection(succeeded = false)/evictAfterFailedConnect: actually disconnects and
        // evicts the cached Peripheral so a later connect() gets a genuinely fresh instance
        // rather than inheriting one Kable may now consider permanently cancelled.
        override fun cancelConnection(requestId: Long, address: String?) {
            val addr = address ?: return
            serviceScope.launch {
                val lease = leaseHolding(addr)
                val peripheral = peripherals.remove(addr)
                negotiatedMtus.remove(addr)
                if (heldConnection?.address == addr) heldConnection = null
                if (peripheral != null) withContext(NonCancellable) { runCatching { peripheral.disconnect() } }
                if (lease != null) endLease(lease)
                callback?.onDisconnectResult(requestId, true)
            }
        }

        override fun readCharacteristic(requestId: Long, address: String?, characteristicUuid: ParcelUuid?) {
            val addr = address ?: return
            val uuid = characteristicUuid ?: return
            serviceScope.launch {
                val peripheral = peripherals[addr]
                if (peripheral == null) {
                    callback?.onReadResult(requestId, ByteArray(0), ERROR_NOT_CONNECTED)
                    return@launch
                }
                try {
                    val bytes = withTimeout(BleHardwareTuning.READ_TIMEOUT) { peripheral.read(characteristicFor(uuid)) }
                    callback?.onReadResult(requestId, bytes, 0)
                } catch (e: Throwable) {
                    // A plain cancellation (the service scope going away, or the caller abandoning
                    // the request) must propagate; only this operation's own timeout or a real
                    // failure is reported back as one.
                    if (e is CancellationException && e !is TimeoutCancellationException) throw e
                    Log.w(TAG, "read $uuid from $addr failed: $e")
                    callback?.onReadResult(requestId, ByteArray(0), ERROR_OPERATION_FAILED)
                }
            }
        }

        override fun writeCharacteristic(
            requestId: Long,
            address: String?,
            characteristicUuid: ParcelUuid?,
            value: ByteArray?,
            writeType: Int,
        ) {
            val addr = address ?: return
            val uuid = characteristicUuid ?: return
            val bytes = value ?: ByteArray(0)
            serviceScope.launch {
                val peripheral = peripherals[addr]
                if (peripheral == null) {
                    callback?.onWriteResult(requestId, false, ERROR_NOT_CONNECTED)
                    return@launch
                }
                try {
                    withTimeout(BleHardwareTuning.WRITE_TIMEOUT) { peripheral.write(characteristicFor(uuid), bytes, writeType.toKableWriteType()) }
                    callback?.onWriteResult(requestId, true, 0)
                } catch (e: Throwable) {
                    // A plain cancellation (the service scope going away, or the caller abandoning
                    // the request) must propagate; only this operation's own timeout or a real
                    // failure is reported back as one.
                    if (e is CancellationException && e !is TimeoutCancellationException) throw e
                    Log.w(TAG, "write $uuid to $addr failed: $e")
                    callback?.onWriteResult(requestId, false, ERROR_OPERATION_FAILED)
                }
            }
        }

        // Paces [chunks] through [peripheral] one write at a time, each awaited before the next
        // goes out — see IBleHardwareCommands' own doc for why this is one IPC call per transfer
        // rather than one per chunk. Reports how many chunks actually went out so a caller like
        // deliverProgressPayload's multi-chunk write can tell a mid-stream failure from a clean one.
        override fun writeChunksPaced(
            requestId: Long,
            address: String?,
            characteristicUuid: ParcelUuid?,
            chunks: ChunkListDto?,
            writeType: Int,
        ) {
            val addr = address ?: return
            val uuid = characteristicUuid ?: return
            val chunkList = chunks?.chunks ?: emptyList()
            serviceScope.launch {
                val peripheral = peripherals[addr]
                if (peripheral == null) {
                    callback?.onWriteChunksPacedResult(requestId, 0, "not connected")
                    return@launch
                }
                val characteristic = characteristicFor(uuid)
                var sent = 0
                try {
                    for (chunk in chunkList) {
                        withTimeout(BleHardwareTuning.WRITE_TIMEOUT) { peripheral.write(characteristic, chunk, writeType.toKableWriteType()) }
                        sent++
                    }
                    callback?.onWriteChunksPacedResult(requestId, sent, null)
                } catch (e: Throwable) {
                    // A plain cancellation (the service scope going away, or the caller abandoning
                    // the request) must propagate; only this operation's own timeout or a real
                    // failure is reported back as one.
                    if (e is CancellationException && e !is TimeoutCancellationException) throw e
                    Log.w(TAG, "chunked write to $addr failed after $sent chunk(s): $e")
                    callback?.onWriteChunksPacedResult(requestId, sent, e.message ?: e.toString())
                }
            }
        }

        // Subscribes to characteristicUuid and collects until a single-byte endMarkerByte arrives
        // (or timeoutMillis passes) — the composite replacement for collectChunkedResponse's own
        // observe().takeWhile{}.collect() loop. Fired by BleSubprocessConnection.observeUntilMarker
        // before the caller's own request write goes out — see that function's own doc.
        override fun observeUntilMarker(
            requestId: Long,
            address: String?,
            characteristicUuid: ParcelUuid?,
            endMarkerByte: Int,
            timeoutMillis: Long,
        ) {
            val addr = address ?: return
            val uuid = characteristicUuid ?: return
            serviceScope.launch {
                val peripheral = peripherals[addr]
                if (peripheral == null) {
                    callback?.onObserveResult(requestId, ChunkListDto(emptyList()), true)
                    return@launch
                }
                val characteristic = characteristicFor(uuid)
                val chunks = mutableListOf<ByteArray>()
                val markerByte = endMarkerByte.toByte()
                var timedOut = false
                try {
                    withTimeout(timeoutMillis.milliseconds) {
                        peripheral.observe(characteristic).takeWhile { chunk ->
                            val isEndMarker = chunk.size == 1 && chunk[0] == markerByte
                            if (!isEndMarker) chunks.add(chunk)
                            !isEndMarker
                        }.collect()
                    }
                } catch (e: TimeoutCancellationException) {
                    timedOut = true
                } catch (e: Throwable) {
                    // A plain cancellation (the service scope going away, or the caller abandoning
                    // the request) must propagate; only this operation's own timeout or a real
                    // failure is reported back as one.
                    if (e is CancellationException && e !is TimeoutCancellationException) throw e
                    Log.w(TAG, "observe $uuid on $addr failed: $e")
                    timedOut = true
                }
                callback?.onObserveResult(requestId, ChunkListDto(chunks), timedOut)
            }
        }

        // No reliable end-of-stream marker on this characteristic (see IBleHardwareCommands' own
        // doc) — returns once quietPeriodMillis passes with no new chunk arriving, but only once
        // at least one chunk has arrived at all: mirrors the in-process awaitPeerStreamSettled this
        // replaces, which never applied its own no-growth short-circuit before seeing a first
        // chunk's header — without that guard here, a quietPeriodMillis shorter than the caller's
        // own pre-write settle delay (it starts this collection, then waits, then writes its
        // request) would let this return "nothing's coming" before that request has even gone
        // out. Before a first chunk, only the overall timeoutMillis bound applies.
        override fun observeUntilQuiet(
            requestId: Long,
            address: String?,
            characteristicUuid: ParcelUuid?,
            quietPeriodMillis: Long,
            timeoutMillis: Long,
        ) {
            val addr = address ?: return
            val uuid = characteristicUuid ?: return
            serviceScope.launch {
                val peripheral = peripherals[addr]
                if (peripheral == null) {
                    callback?.onObserveResult(requestId, ChunkListDto(emptyList()), true)
                    return@launch
                }
                val characteristic = characteristicFor(uuid)
                val chunks = mutableListOf<ByteArray>()
                var receivedAny = false
                var lastArrivalAtMillis = System.currentTimeMillis()
                val collectJob = launch {
                    peripheral.observe(characteristic).collect { chunk ->
                        chunks.add(chunk)
                        receivedAny = true
                        lastArrivalAtMillis = System.currentTimeMillis()
                    }
                }
                var timedOut = false
                try {
                    withTimeout(timeoutMillis.milliseconds) {
                        while (!(receivedAny && System.currentTimeMillis() - lastArrivalAtMillis >= quietPeriodMillis)) {
                            delay(BleHardwareTuning.QUIET_POLL_INTERVAL)
                        }
                    }
                } catch (e: TimeoutCancellationException) {
                    timedOut = true
                } finally {
                    collectJob.cancel()
                }
                callback?.onObserveResult(requestId, ChunkListDto(chunks), timedOut)
            }
        }

        override fun ensureGattServerAndAdvertisingUp(
            requestId: Long,
            freshActivation: Boolean,
            lowLatency: Boolean,
            primary: AdvertiseData?,
            scanResponse: AdvertiseData?,
        ) {
            val primaryData = primary ?: emptyAdvertiseData()
            peripheralChannel.trySend(PeripheralCommand.EnsureUp(requestId, freshActivation, lowLatency, primaryData, scanResponse))
        }

        override fun tearDownGattServerAndAdvertising(requestId: Long) {
            peripheralChannel.trySend(PeripheralCommand.TearDown(requestId))
        }

        override fun updateAdvertisedIdentity(requestId: Long, primary: AdvertiseData?, scanResponse: AdvertiseData?) {
            val primaryData = primary ?: return
            peripheralChannel.trySend(PeripheralCommand.UpdateIdentity(requestId, primaryData, scanResponse))
        }

        override fun setAdvertisingSuppressed(requestId: Long, suppressed: Boolean) {
            peripheralChannel.trySend(PeripheralCommand.SetSuppressed(suppressed))
        }

        @SuppressLint("MissingPermission")
        override fun sendGattResponse(
            requestId: Long,
            address: String?,
            attRequestId: Int,
            status: Int,
            offset: Int,
            value: ByteArray?,
        ) {
            val addr = address ?: return
            val device = connectedDevices[addr] ?: return
            runCatching { gattServer?.sendResponse(device, attRequestId, status, offset, value) }
        }

        // Paces [chunks] through a GATT-server notify characteristic one at a time, each awaited
        // (via pendingNotificationSent, bridging BluetoothGattServerCallback.onNotificationSent)
        // before the next goes out — the composite replacement for PeripheralSyncService's former
        // sendChunked/sendNextChunk and sendPeerPullData/sendNextPeerChunk pairs, mirroring
        // writeChunksPaced's shape on the central side. Also subsumes startChunkWatchdogLoop's
        // former job: a per-chunk BleHardwareTuning.CHUNK_SEND_TIMEOUT bound, applied inline rather than via a
        // separate polling loop, catches a stalled stream exactly as fast and force-disconnects
        // it the same way (gattServer.cancelConnection) so the central sees a clean disconnect to
        // retry against instead of an indefinite stall — see PeripheralSyncService's former
        // startChunkWatchdogLoop/checkStalledChunkStreams doc for the original field evidence
        // (a Mule-to-browser sync that only cleared via a manual Bluetooth toggle).
        @SuppressLint("MissingPermission")
        override fun sendNotifyChunksPaced(
            requestId: Long,
            address: String?,
            characteristicUuid: ParcelUuid?,
            chunks: ChunkListDto?,
        ) {
            val addr = address ?: return
            val uuid = characteristicUuid ?: return
            val chunkList = chunks?.chunks ?: emptyList()
            serviceScope.launch {
                val device = connectedDevices[addr]
                val server = gattServer
                val characteristic = uuid.let { serverCharacteristicFor(it) }
                if (device == null || server == null || characteristic == null) {
                    callback?.onNotifyChunksPacedResult(requestId, 0, true)
                    return@launch
                }
                var sent = 0
                var stalled = false
                for (chunk in chunkList) {
                    val deferred = CompletableDeferred<Int>()
                    pendingNotificationSent[addr] = deferred
                    val notifyOk = runCatching {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            server.notifyCharacteristicChanged(device, characteristic, false, chunk)
                        } else {
                            @Suppress("DEPRECATION")
                            characteristic.value = chunk
                            @Suppress("DEPRECATION")
                            server.notifyCharacteristicChanged(device, characteristic, false)
                        }
                    }.isSuccess
                    if (!notifyOk) {
                        stalled = true
                        break
                    }
                    val status = withTimeoutOrNull(BleHardwareTuning.CHUNK_SEND_TIMEOUT) { deferred.await() }
                    pendingNotificationSent.remove(addr)
                    if (status == null) {
                        stalled = true
                        break
                    }
                    sent++
                }
                if (stalled) {
                    Log.w(TAG, "notify chunk stream to $addr stalled after $sent/${chunkList.size} chunks — forcing disconnect so it can retry")
                    runCatching { gattServer?.cancelConnection(device) }
                }
                callback?.onNotifyChunksPacedResult(requestId, sent, stalled)
            }
        }
    }

    /**
     * Clears connection state nothing else would, so it cannot build up over days of running in any mode (every mode's
     * Bluetooth goes through this process). Found 2026-12-12: both leaf phones held GATT-server links 2 to 14 hours old to
     * addresses that had rotated away long before, this process had never been told they ended, and pulls through the same
     * phones failed with `Write failed: Unknown`. Four kinds of leftover, each handled by one sweep every
     * [BleHardwareTuning.STALE_LINK_SWEEP_INTERVAL]:
     *  1. Inbound links the stack still lists but that have been silent for [BleHardwareTuning.STALE_INBOUND_LINK_IDLE]:
     *     asked to drop. If one survives the ask, the whole GATT server is closed and rebuilt (at most once per
     *     [BleHardwareTuning.GATT_SERVER_REBUILD_MIN_INTERVAL]).
     *  2. Links this process believes are up that the stack no longer lists: forgotten, and the main process told.
     *  3. A connection kept for reuse (the main process's release only *holds* it) unused for
     *     [BleHardwareTuning.HELD_CONNECTION_MAX_AGE]: closed. Disconnected cached peripherals are dropped with it.
     *  4. A connect request still holding the connect gates after [BleHardwareTuning.CONNECT_LEASE_MAX_HOLD], i.e. one the
     *     main process forgot to end: torn down, which hands the gates back.
     * Every action is reported through the advertising-diagnostic relay, which the main process writes to the BLE connection log
     * (so it is behind the Bluetooth logging toggle, logged as `[sweep]`); nothing here writes to logcat directly.
     */
    private fun startStaleStateSweeper() {
        serviceScope.launch {
            while (isActive) {
                delay(BleHardwareTuning.STALE_LINK_SWEEP_INTERVAL)
                try {
                    sweepInboundLinks()
                    sweepCentralState()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    callback?.onAdvertisingDiagnostic("sweep: failed: ${e.javaClass.simpleName}: ${e.message}")
                }
            }
        }
    }

    private fun sweepNote(message: String) {
        callback?.onAdvertisingDiagnostic("sweep: $message")
    }

    @SuppressLint("MissingPermission")
    private fun sweepInboundLinks() {
        val server = gattServer ?: return
        if (!hasConnectPermission()) return
        val manager = getSystemService(BluetoothManager::class.java) ?: return
        val now = System.currentTimeMillis()
        val stackDevices = manager.getConnectedDevices(BluetoothProfile.GATT_SERVER).associateBy { it.address }
        for (address in stackDevices.keys) inboundActivityAt.putIfAbsent(address, now)
        staleLinkCancelAskedAt.keys.retainAll(stackDevices.keys)
        val plan = planStaleLinkSweep(
            nowMillis = now,
            stackLinks = stackDevices.keys,
            knownLinks = connectedDevices.keys.toSet(),
            lastActivityAtMillis = inboundActivityAt.toMap(),
            cancelAskedAtMillis = staleLinkCancelAskedAt.toMap(),
            idleLimitMillis = BleHardwareTuning.STALE_INBOUND_LINK_IDLE.inWholeMilliseconds,
            cancelGraceMillis = BleHardwareTuning.STALE_LINK_CANCEL_GRACE.inWholeMilliseconds,
            outboundLinks = outboundConnectedAddresses(),
        )
        for (address in plan.lost) {
            forgetInboundLink(address)
            sweepNote("forgot $address: this process had it connected but the stack no longer does")
            callback?.onConnectionStateChanged(address, false, 0)
        }
        for (address in plan.cancel) {
            val idleSeconds = (now - (inboundActivityAt[address] ?: now)) / 1000
            staleLinkCancelAskedAt[address] = now
            sweepNote("dropping inbound link $address: no traffic for ${idleSeconds}s, stack still lists it (links listed=${stackDevices.size})")
            runCatching { server.cancelConnection(stackDevices.getValue(address)) }
        }
        if (plan.rebuild && now - lastGattServerRebuildAtMillis >= BleHardwareTuning.GATT_SERVER_REBUILD_MIN_INTERVAL.inWholeMilliseconds) {
            lastGattServerRebuildAtMillis = now
            sweepNote("inbound link(s) ${staleLinkCancelAskedAt.keys.sorted()} survived a cancel — rebuilding the GATT server")
            peripheralChannel.trySend(PeripheralCommand.RebuildGattServer)
        }
    }

    /** Addresses this process currently holds as an outbound (central) connection, held link included. */
    private fun outboundConnectedAddresses(): Set<String> =
        peripherals.entries.filter { it.value.state.value is State.Connected }.map { it.key }.toSet() +
            listOfNotNull(heldConnection?.address)

    private fun forgetInboundLink(address: String) {
        connectedDevices.remove(address)
        inboundActivityAt.remove(address)
        staleLinkCancelAskedAt.remove(address)
        pendingPreparedWrites.remove(address)
        preparedWriteOverflowed.remove(address)
        pendingNotificationSent.remove(address)?.completeExceptionally(CancellationException("link gone"))
    }

    private suspend fun sweepCentralState() {
        val now = System.currentTimeMillis()

        val held = heldConnection
        if (held != null && isHeldConnectionStale(now, held.heldAtMillis, BleHardwareTuning.HELD_CONNECTION_MAX_AGE.inWholeMilliseconds)) {
            // tryLock: a connect request for this address holds its lock from before it looks at heldConnection until the
            // main process ends it, so winning the lock means nobody is about to reuse or replace the held link.
            val mutex = mutexFor(held.address)
            if (mutex.tryLock()) {
                try {
                    if (heldConnection === held) {
                        heldConnection = null
                        peripherals.remove(held.address)
                        negotiatedMtus.remove(held.address)
                        withContext(NonCancellable) { runCatching { held.peripheral.disconnect() } }
                        sweepNote("closed held connection to ${held.address}: unused for ${(now - held.heldAtMillis) / 1000}s")
                    }
                } finally {
                    mutex.unlock()
                }
            }
        }

        // Cached peripherals that are already disconnected and nobody holds: nothing left to reuse, and the map would
        // otherwise gain one per rotated address forever.
        val keep = heldConnection?.address
        for ((address, peripheral) in peripherals.entries.toList()) {
            if (address == keep || peripheral.state.value !is State.Disconnected) continue
            val mutex = mutexFor(address)
            if (!mutex.tryLock()) continue
            try {
                if (peripherals.remove(address, peripheral)) negotiatedMtus.remove(address)
            } finally {
                mutex.unlock()
            }
        }

        for ((requestId, lease) in connectLeases.entries.toList()) {
            if (!lease.holdsAnything() || now - lease.createdAtMillis < BleHardwareTuning.CONNECT_LEASE_MAX_HOLD.inWholeMilliseconds) continue
            sweepNote("ending connect request $requestId to ${lease.address}: still holding the connect gates after ${(now - lease.createdAtMillis) / 1000}s")
            lease.job?.cancel()
            withContext(NonCancellable) { teardownAbandonedConnect(requestId, lease) }
        }
    }

    override fun onCreate() {
        super.onCreate()
        // Kable and tuulbox take their Context from androidx.startup Initializers, which only run in the app's
        // default process, so in this ":ble" process they must be called by hand or the first scan throws
        // UninitializedPropertyAccessException. See docs/ble-field-lessons.md,
        // "Library initialisers do not run in the :ble process".
        KableInitializer().create(applicationContext)
        // tuulbox (a Kable dependency) has its own initializer with the same default-process-only gap.
        TuulboxCoroutinesInitializer().create(applicationContext)
        startForegroundWithNotification()
        startPeripheralActorLoop()
        startStaleStateSweeper()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        scanJob?.cancel()
        tearDownGattServerAndAdvertisingInternal()
        callback = null
        super.onDestroy()
    }

    // Own foreground notification/channel, distinct from PeripheralSyncService's "mule_sync"/
    // NOTIFICATION_ID=1 — foreground promotion is a per-process concept, and this process now
    // runs the same kind of sustained connectedDevice work (a GATT server + advertiser, not just
    // scanning) that earned the main process's own service that promotion. Deliberately minimal
    // (IMPORTANCE_MIN, no content intent) — this is purely to satisfy Android 14+'s foreground
    // service requirements for connectedDevice work, not something the operator is meant to
    // interact with directly (MuleModeScreen/PeripheralSyncService's own notification remains
    // the one that surfaces anything actionable).
    private fun startForegroundWithNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager?.getNotificationChannel(CHANNEL_ID) == null) {
            manager?.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Bluetooth hardware process", NotificationManager.IMPORTANCE_MIN),
            )
        }
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("RaceMaster Bluetooth")
            .setContentText("Running the Bluetooth radio")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    // Shared with PeripheralSyncService via util/RuntimePermissions.kt, which has no dependency on
    // AppContainer, Room or DataStore (this process must never pick those up — see this class's
    // own doc); permissions are per-UID, so either process checks the same grant.
    private fun hasConnectPermission(): Boolean = hasBluetoothConnectPermission()

    private fun hasAdvertisePermission(): Boolean = hasBluetoothAdvertisePermission()

    companion object {
        private const val TAG = "BleHardwareService"
        private const val CHANNEL_ID = "ble_hardware"
        private const val NOTIFICATION_ID = 2

        // Same values/reasoning as MulePullClient's own pre-migration CONNECT_TIMEOUT/
        // BleHardwareTuning.CONNECT_SETTLE_DELAY/BleHardwareTuning.READ_TIMEOUT/ACK_WRITE_TIMEOUT/BleHardwareTuning.MAX_CONCURRENT_CENTRAL_CONNECTS —
        // see connect's/readCharacteristic's/writeCharacteristic's own call sites for why these
        // live here now instead. BleHardwareTuning.WRITE_TIMEOUT covers both single writeCharacteristic calls and
        // each individual write inside a writeChunksPaced loop, exactly like ACK_WRITE_TIMEOUT
        // used to bound both the ack write and (via collectChunkedResponse's identical pattern)
        // the control write.
        // CONNECT_TIMEOUT is shared with the main process's MulePullClient — see BleTuning.
        private val CONNECT_TIMEOUT = BleTuning.NATIVE_CONNECT_TIMEOUT

        // Local-only error codes (never sent over AIDL as a real GATT status) distinguishing "no
        // peripheral cached for this address" — the caller skipped or lost its own connect — from
        // "connected, but the operation itself failed" for BleConnectionLog-style diagnostics in
        // the main process without it needing to know anything about the underlying exception.
        private const val ERROR_NOT_CONNECTED = -1
        private const val ERROR_OPERATION_FAILED = -2

        private const val ADVERTISE_SUCCESS_STATUS = 0

        // Local-only sentinel (never a real GATT status) reported via onServiceAddFailedOrTimedOut
        // when addService() never confirmed within BleHardwareTuning.SERVICE_ADD_TIMEOUT at all — distinct from any
        // real BluetoothGatt status code so PeripheralSyncService's own collector can log the two
        // cases distinctly, matching the former plain Log.w text for each.
        private const val SERVICE_ADD_TIMED_OUT_STATUS = -1

        val CLIENT_CHARACTERISTIC_CONFIG_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}

/** Why an EnsureUp command must really start (or restart) something, or null when it is the
 *  routine 3-second poll finding everything already up — which must change nothing, including the
 *  request id the next in-place identity refresh reports against. */
internal fun ensureUpStartReason(freshActivation: Boolean, gattServerUp: Boolean, advertising: Boolean): String? = when {
    freshActivation -> "fresh activation, tearing down and rebuilding"
    !gattServerUp -> "no GATT server"
    !advertising -> "not advertising"
    else -> null
}
