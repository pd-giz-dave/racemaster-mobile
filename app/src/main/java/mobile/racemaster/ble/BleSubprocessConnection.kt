package mobile.racemaster.ble

import android.bluetooth.le.AdvertiseData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelUuid
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Owns the main process's one binding to [BleHardwareService] — the [IBleHardwareCommands]
 *  connection every other BLE-facing class in the main process (`MulePullClient`, eventually
 *  `PeripheralSyncService`) goes through, rather than touching Kable/`android.bluetooth` itself.
 *
 *  Every [IBleHardwareCommands] method is `oneway`/fire-and-forget — see that interface's own
 *  doc for why. This class is what turns that into ordinary cancellable suspend functions for
 *  callers: each request-correlated call below generates a fresh `requestId`, stashes a
 *  [CompletableDeferred] for it in the matching `pendingX` map, fires the command, and
 *  awaits/returns that deferred — resolved later by [callback] when the matching
 *  [IBleHardwareCallback] event arrives. [observeUntilMarker]/[observeUntilQuiet] are the one
 *  exception: they return their [Deferred] *unawaited*, since the whole reason those composite
 *  ops exist (see [IBleHardwareCommands]'s own doc) is to subscribe before a caller's own
 *  separate request write goes out — awaiting here immediately would block that write from ever
 *  being issued. See [MulePullClient]'s `collectChunkedResponse`/`exchangePeerData` for that
 *  subscribe-then-write-then-await ordering in practice.
 *
 *  [onBindingDied]/[onServiceDisconnected] both treat "the subprocess is gone" the same way
 *  (fail every pending request, then rebind) rather than relying on Android's implicit
 *  "the system will restart it and call onServiceConnected again" bound-service behavior — that
 *  path is harder to observe/log and its exact restart/foreground-promotion behavior isn't
 *  something to take on faith across OEMs, so this stays explicit. */
class BleSubprocessConnection(private val context: Context) {

    private val requestIdGenerator = AtomicLong(0)
    private val bindMutex = Mutex()

    @Volatile
    private var commands: IBleHardwareCommands? = null
    @Volatile
    private var pendingPong: CompletableDeferred<Unit>? = null

    // Fed by the callback below, consumed by scanEvents() — a scan is logically single-session
    // from this process's side (see scanEvents' own doc), so every in-flight collector can share
    // one SharedFlow rather than each needing its own dedicated registration.
    private val scanResults = MutableSharedFlow<AdvertisementDto>(extraBufferCapacity = 64)
    private val scanFailures = MutableSharedFlow<Pair<Long, String>>(extraBufferCapacity = 16)

    /** What the BLE process reports about the raw scan, which this process no longer sees. A
     *  [ScanHealthEvent.SubprocessRestarted] follows the process dying. */
    val scanHealthEvents = MutableSharedFlow<ScanHealthEvent>(extraBufferCapacity = 64)

    // One entry per in-flight request-correlated call below, keyed by that call's own requestId
    // — ConcurrentHashMap since BleHardwareService's own callback Binder thread (resolving these)
    // and whichever coroutine issued the call (inserting/removing its own entry) are never
    // guaranteed to run on the same thread.
    private val pendingConnects = ConcurrentHashMap<Long, CompletableDeferred<ConnectResultDto>>()
    private val pendingDisconnects = ConcurrentHashMap<Long, CompletableDeferred<Boolean>>()
    private val pendingReads = ConcurrentHashMap<Long, CompletableDeferred<ReadResult>>()
    private val pendingWrites = ConcurrentHashMap<Long, CompletableDeferred<WriteResult>>()
    private val pendingWriteChunks = ConcurrentHashMap<Long, CompletableDeferred<WriteChunksResult>>()
    private val pendingObserves = ConcurrentHashMap<Long, CompletableDeferred<ObserveResult>>()
    private val pendingNotifyChunks = ConcurrentHashMap<Long, CompletableDeferred<NotifyChunksResult>>()

    // Fed by handleSubprocessDeath() — lets scanEvents() (and any future long-lived IPC-backed
    // Flow) react to "the subprocess is gone" the same way a pending request-response call
    // already does, without each needing its own death-detection wiring.
    private val subprocessDeaths = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    // Peripheral: GATT server + advertiser — continuous raw events relayed from BleHardwareService,
    // fed by the callback below, consumed by PeripheralSyncService's own collectors (see
    // IBleHardwareCallback's own doc for why these carry no requestId: they're not replies to any
    // one command). SharedFlow, not a plain callback, for the same "several independent
    // collectors could in principle exist" reasoning as scanResults above, even though today each
    // only ever has one collector.
    private val gattWriteRequests = MutableSharedFlow<GattWriteRequestEvent>(extraBufferCapacity = 64)
    private val gattReadRequests = MutableSharedFlow<GattReadRequestEvent>(extraBufferCapacity = 64)
    private val connectionStateChanges = MutableSharedFlow<ConnectionStateChangeEvent>(extraBufferCapacity = 16)
    private val mtuChanges = MutableSharedFlow<MtuChangeEvent>(extraBufferCapacity = 16)

    // Peripheral: advertising lifecycle outcomes — see AdvertisingEvent's own doc. Request-
    // correlated (each carries the requestId of whichever ensureGattServerAndAdvertisingUp/
    // updateAdvertisedIdentity call triggered it, or the most recent coalesced one — see
    // BleHardwareService's own startPeripheralActorLoop doc), but reported as a stream rather
    // than an awaited call result: several of these commands are fire-and-forget by nature
    // (a coalesced identity refresh has no one caller left waiting by the time it actually
    // flushes), so PeripheralSyncService's own collector, not a pendingX map here, is what
    // reacts to each one.
    val advertisingEvents = MutableSharedFlow<AdvertisingEvent>(extraBufferCapacity = 16)

    private val callback = object : IBleHardwareCallback.Stub() {
        override fun onScanResult(advertisement: AdvertisementDto?) {
            advertisement?.let { scanResults.tryEmit(it) }
        }
        override fun onScanFailed(requestId: Long, reason: String?) {
            scanFailures.tryEmit(requestId to (reason ?: "unknown"))
        }
        override fun onScanStallStarted() {
            scanHealthEvents.tryEmit(ScanHealthEvent.StallStarted)
        }
        override fun onScanSilenceEnded(silentMillis: Long, denseBefore: Boolean) {
            scanHealthEvents.tryEmit(ScanHealthEvent.SilenceEnded(silentMillis, denseBefore))
        }
        override fun onScanStats(rawResults: Int, forwardedResults: Int) {
            scanHealthEvents.tryEmit(ScanHealthEvent.Stats(rawResults, forwardedResults))
        }
        override fun onConnectResult(requestId: Long, result: ConnectResultDto?) {
            pendingConnects.remove(requestId)?.complete(
                result ?: ConnectResultDto(success = false, negotiatedMtu = null, errorStatus = null, errorDescription = "null result"),
            )
        }
        override fun onDisconnectResult(requestId: Long, success: Boolean) {
            pendingDisconnects.remove(requestId)?.complete(success)
        }
        override fun onReadResult(requestId: Long, value: ByteArray?, errorStatus: Int) {
            pendingReads.remove(requestId)?.complete(ReadResult(value ?: ByteArray(0), errorStatus))
        }
        override fun onWriteResult(requestId: Long, success: Boolean, errorStatus: Int) {
            pendingWrites.remove(requestId)?.complete(WriteResult(success, errorStatus))
        }
        override fun onWriteChunksPacedResult(requestId: Long, chunksSent: Int, failureReason: String?) {
            pendingWriteChunks.remove(requestId)?.complete(WriteChunksResult(chunksSent, failureReason))
        }
        override fun onObserveResult(requestId: Long, chunks: ChunkListDto?, timedOut: Boolean) {
            pendingObserves.remove(requestId)?.complete(ObserveResult(chunks?.chunks ?: emptyList(), timedOut))
        }
        override fun onConnectionStateChanged(address: String?, connected: Boolean, status: Int) {
            address?.let { connectionStateChanges.tryEmit(ConnectionStateChangeEvent(it, connected, status)) }
        }
        override fun onMtuChanged(address: String?, mtu: Int) {
            address?.let { mtuChanges.tryEmit(MtuChangeEvent(it, mtu)) }
        }
        override fun onGattWriteRequest(
            address: String?,
            attRequestId: Int,
            characteristicUuid: ParcelUuid?,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            if (address != null && characteristicUuid != null) {
                gattWriteRequests.tryEmit(
                    GattWriteRequestEvent(address, attRequestId, characteristicUuid, responseNeeded, offset, value ?: ByteArray(0)),
                )
            }
        }
        override fun onGattReadRequest(address: String?, attRequestId: Int, characteristicUuid: ParcelUuid?, offset: Int) {
            if (address != null && characteristicUuid != null) {
                gattReadRequests.tryEmit(GattReadRequestEvent(address, attRequestId, characteristicUuid, offset))
            }
        }
        override fun onNotifyChunksPacedResult(requestId: Long, chunksSent: Int, stalled: Boolean) {
            pendingNotifyChunks.remove(requestId)?.complete(NotifyChunksResult(chunksSent, stalled))
        }
        override fun onAdvertisingSuccess(requestId: Long) {
            // See identityUpdateRequestIds. Everything up to and including requestId is consumed:
            // several updates can coalesce into the one outcome reported against the latest id.
            val wasIdentityUpdate = identityUpdateRequestIds.contains(requestId)
            identityUpdateRequestIds.removeIf { it <= requestId }
            advertisingEvents.tryEmit(AdvertisingEvent.Success(requestId, identityUpdate = wasIdentityUpdate))
        }
        override fun onAdvertisingFailure(requestId: Long, reason: String?) {
            advertisingEvents.tryEmit(AdvertisingEvent.Failure(requestId, reason ?: "unknown"))
        }
        override fun onServiceAddFailedOrTimedOut(requestId: Long, status: Int) {
            advertisingEvents.tryEmit(AdvertisingEvent.ServiceAddProblem(requestId, status))
        }

        override fun onPong(requestId: Long) {
            pendingPong?.complete(Unit)
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            Log.i(TAG, "subprocess connected")
            val connected = IBleHardwareCommands.Stub.asInterface(binder)
            connected.registerCallback(callback)
            commands = connected
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.w(TAG, "subprocess disconnected — treating as dead, rebinding")
            handleSubprocessDeath()
        }

        override fun onBindingDied(name: ComponentName?) {
            Log.w(TAG, "subprocess binding died — rebinding")
            handleSubprocessDeath()
        }
    }

    private fun handleSubprocessDeath() {
        commands = null
        pendingPong?.let { if (it.isActive) it.completeExceptionally(SubprocessDeadException()) }
        pendingPong = null
        failAllPending()
        subprocessDeaths.tryEmit(Unit)
        scanHealthEvents.tryEmit(ScanHealthEvent.SubprocessRestarted)
        context.unbindService(serviceConnection)
        bind()
    }

    // Every pending request-correlated call above loses its only possible answer the moment the
    // subprocess dies — nothing still bound to its old Binder will ever call back now. Without
    // this, every one of these would otherwise hang until whichever caller-side withTimeout (if
    // any) eventually fires, rather than failing immediately with a clear cause.
    private fun failAllPending() {
        val deadException = SubprocessDeadException()
        pendingConnects.values.forEach { it.completeExceptionally(deadException) }
        pendingConnects.clear()
        pendingDisconnects.values.forEach { it.completeExceptionally(deadException) }
        pendingDisconnects.clear()
        pendingReads.values.forEach { it.completeExceptionally(deadException) }
        pendingReads.clear()
        pendingWrites.values.forEach { it.completeExceptionally(deadException) }
        pendingWrites.clear()
        pendingWriteChunks.values.forEach { it.completeExceptionally(deadException) }
        pendingWriteChunks.clear()
        pendingObserves.values.forEach { it.completeExceptionally(deadException) }
        pendingObserves.clear()
        pendingNotifyChunks.values.forEach { it.completeExceptionally(deadException) }
        pendingNotifyChunks.clear()
    }

    fun bind() {
        val intent = Intent(context, BleHardwareService::class.java)
        context.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    /** One scan session's worth of results, from a fresh `scanStart` (with [lowLatency] as its
     *  initial mode — a *live* mode change while already collecting goes through
     *  [setLowLatencyScanning] instead, not a restart of this flow) through to collector
     *  cancellation (which calls `scanStop`). Terminates with an exception — never completes
     *  silently — on a reported [IBleHardwareCallback.onScanFailed] for this call's own
     *  requestId, or on [subprocessDeaths]: [MulePullClient]'s own `sharedAdvertisements` wraps
     *  this in a `shareIn`/`retryWhen` exactly as it did when it collected Kable's `Scanner`
     *  directly, so either failure just re-invokes this function fresh (new requestId, current
     *  mode) rather than needing its own retry logic here. Routine native-level scan failures
     *  (e.g. the OS radio toggling off mid-scan) are retried silently *inside*
     *  [BleHardwareService] and never reach [onScanFailed] at all — matching exactly how
     *  Kable's own `UnmetRequirementException` used to be swallowed by the in-process
     *  `retryWhen` before this scan moved into its own process; this flow only ever sees a
     *  failure for something that process's own self-healing has given up on. */
    fun scanEvents(lowLatency: Boolean): Flow<AdvertisementDto> = callbackFlow {
        val requestId = requestIdGenerator.incrementAndGet()
        val commandsSnapshot = commands
        if (commandsSnapshot == null) {
            close(SubprocessDeadException())
        } else {
            commandsSnapshot.scanStart(requestId, lowLatency)
            val failureJob = launch {
                scanFailures.collect { (id, reason) -> if (id == requestId) close(ScanFailedException(reason)) }
            }
            val deathJob = launch { subprocessDeaths.collect { close(SubprocessDeadException()) } }
            val resultJob = launch { scanResults.collect { send(it) } }
            awaitClose {
                failureJob.cancel()
                deathJob.cancel()
                resultJob.cancel()
                commands?.scanStop(requestId)
            }
        }
    }

    /** Live mode switch for whichever scan session [scanEvents] currently has running (a no-op,
     *  harmlessly remembered for next time, if none is) — see [BleHardwareService]'s own
     *  `desiredLowLatencyScanning` for how this actually swaps the underlying native scan without
     *  this call needing to restart anything on this side. */
    fun setLowLatencyScanning(lowLatency: Boolean) {
        commands?.setLowLatencyScanning(lowLatency)
    }

    // --- Peripheral: GATT server + advertiser lifecycle ---------------------------------------
    // Every call below is fire-and-forget, unlike connect/readCharacteristic/writeChunksPaced
    // above — BleHardwareService's own startPeripheralActorLoop (see its doc) is what serializes
    // these against each other and against the raw gattServer/advertiser fields, exactly the way
    // PeripheralSyncService's own former txChannel/TxCommand actor did before this moved. There is
    // nothing for a caller here to await: the outcome arrives later, if at all, via
    // [advertisingEvents] — see that field's own doc for why a stream, not a pendingX map, is the
    // right shape for a result several calls can end up coalesced into one of.

    /** [freshActivation] mirrors PeripheralSyncService's former handleEnsureUp param: true only
     *  on the tick this device's own radio activity first turns back on, telling BleHardwareService
     *  to discard any stale server/advertiser handle before rebuilding. [primary]/[scanResponse]
     *  are carried directly (unlike the Increment 0 stub's original signature) because a fresh
     *  start can't wait on a later, separate [updateAdvertisedIdentity] call to supply them — see
     *  IBleHardwareCommands' own doc. */
    fun ensureGattServerAndAdvertisingUp(freshActivation: Boolean, lowLatency: Boolean, primary: AdvertiseData, scanResponse: AdvertiseData?) {
        commands?.ensureGattServerAndAdvertisingUp(requestIdGenerator.incrementAndGet(), freshActivation, lowLatency, primary, scanResponse)
    }

    fun tearDownGattServerAndAdvertising() {
        commands?.tearDownGattServerAndAdvertising(requestIdGenerator.incrementAndGet())
    }

    /** A live refresh of the already-running advertised identity — coalesced on
     *  [BleHardwareService]'s own side (see its startPeripheralActorLoop doc) rather than here, so
     *  every call here is cheap to make unconditionally on every servingState/mode/etc. change,
     *  exactly like PeripheralSyncService's former `txChannel.trySend(TxCommand.IdentityChanged)`
     *  call sites did. */
    fun updateAdvertisedIdentity(primary: AdvertiseData, scanResponse: AdvertiseData?) {
        val requestId = requestIdGenerator.incrementAndGet()
        identityUpdateRequestIds.add(requestId)
        commands?.updateAdvertisedIdentity(requestId, primary, scanResponse)
    }

    // Request ids of updateAdvertisedIdentity calls whose outcome hasn't been reported yet, so the
    // matching AdvertisingEvent.Success can say it was an in-place identity update (the advertising
    // set kept running, same address) rather than a start — both arrive through the same AIDL
    // callback, and "[advertise] started" every 60s used to read as a restart that rotates the
    // BLE address, which it isn't (see BleHardwareService.doRefreshAdvertisedIdentity).
    private val identityUpdateRequestIds: MutableSet<Long> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** See AdvertisingRefreshCoalescer.onSuppressionChanged's own doc for what this actually
     *  gates — now applied inside BleHardwareService's own coalescer instead of
     *  PeripheralSyncService's former one, but otherwise unchanged. */
    fun setAdvertisingSuppressed(suppressed: Boolean) {
        commands?.setAdvertisingSuppressed(requestIdGenerator.incrementAndGet(), suppressed)
    }

    /** Answers one relayed [gattWriteRequestEvents]/[gattReadRequestEvents] event — the
     *  cross-process replacement for a direct `gattServer.sendResponse(device, ...)` call.
     *  Fire-and-forget, matching that platform call's own fire-and-forget nature (no completion
     *  callback exists for it either side of the old in-process call). */
    fun sendGattResponse(address: String, attRequestId: Int, status: Int, offset: Int, value: ByteArray?) {
        commands?.sendGattResponse(requestIdGenerator.incrementAndGet(), address, attRequestId, status, offset, value)
    }

    /** Paces [chunks] out one GATT notification at a time, awaited against the real
     *  `onNotificationSent` callback inside [BleHardwareService] — the composite replacement for
     *  PeripheralSyncService's former sendChunked/sendNextChunk and sendPeerPullData/
     *  sendNextPeerChunk pairs, mirroring [writeChunksPaced]'s shape on the central side. See
     *  [NotifyChunksResult.stalled] for how a stuck stream (formerly startChunkWatchdogLoop's own
     *  job) is now reported inline instead.
     *
     *  Increment 5: [chunks] is split into [batchedForBinderSafety] sub-lists before any IPC call
     *  goes out — see that function's own doc for why. Each batch is a separate
     *  `sendNotifyChunksPaced` IPC call, sent only after the previous one completes (so pacing
     *  and ordering stay exactly as if it were one call), with [NotifyChunksResult.chunksSent]
     *  accumulated across every batch a caller sees. A real transfer easily exceeds one safe
     *  batch — `MulePullClient.pull`'s own `getHistorySinceLineNumber` is unbounded by default,
     *  and a race with a lot of accumulated history reassembling from a long way behind can
     *  produce several thousand 509-byte chunks, well past a single Binder-safe call. */
    suspend fun sendNotifyChunksPaced(address: String, characteristicUuid: ParcelUuid, chunks: List<ByteArray>): NotifyChunksResult {
        var totalSent = 0
        for (batch in batchedForBinderSafety(chunks)) {
            val commandsSnapshot = commands ?: return NotifyChunksResult(chunksSent = totalSent, stalled = true)
            val requestId = requestIdGenerator.incrementAndGet()
            val deferred = CompletableDeferred<NotifyChunksResult>()
            pendingNotifyChunks[requestId] = deferred
            commandsSnapshot.sendNotifyChunksPaced(requestId, address, characteristicUuid, ChunkListDto(batch))
            val result = try {
                deferred.await()
            } finally {
                pendingNotifyChunks.remove(requestId)
            }
            totalSent += result.chunksSent
            if (result.stalled || result.chunksSent < batch.size) return NotifyChunksResult(chunksSent = totalSent, stalled = result.stalled)
        }
        return NotifyChunksResult(chunksSent = totalSent, stalled = false)
    }

    /** Raw GATT write requests relayed from [BleHardwareService]'s own GATT server — see
     *  IBleHardwareCallback's own doc for why these carry no requestId (not a reply to any one
     *  command) and PeripheralSyncService's own collector for the business dispatch (the former
     *  handleWrite) that reacts to them. */
    val gattWriteRequestEvents: Flow<GattWriteRequestEvent> = gattWriteRequests
    val gattReadRequestEvents: Flow<GattReadRequestEvent> = gattReadRequests
    val connectionStateChangeEvents: Flow<ConnectionStateChangeEvent> = connectionStateChanges
    val mtuChangeEvents: Flow<MtuChangeEvent> = mtuChanges

    /** Composite connect — mirrors what `MulePullClient.connectOrEvict` used to do in-process
     *  (held-connection reuse, eviction of a poisoned peripheral, MTU negotiation, settle delay),
     *  now entirely inside [BleHardwareService]. Also acquires that process's own per-address
     *  connect mutex/shared-connect-semaphore, held until a matching [disconnect] or
     *  [cancelConnection] call releases them — see [BleHardwareService]'s own doc for why that
     *  lock span now has to cross several separate IPC calls instead of being one Kotlin
     *  `withLock` block. */
    suspend fun connect(address: String): ConnectResultDto {
        val commandsSnapshot = commands
            ?: return ConnectResultDto(success = false, negotiatedMtu = null, errorStatus = null, errorDescription = "subprocess not bound")
        val requestId = requestIdGenerator.incrementAndGet()
        val deferred = CompletableDeferred<ConnectResultDto>()
        pendingConnects[requestId] = deferred
        commandsSnapshot.connect(requestId, address)
        return try {
            deferred.await()
        } catch (e: CancellationException) {
            // The caller gave up (a timeout, or its own cancellation) — oneway and non-blocking, so
            // safe to send from here. Without it the subprocess would go on to take the connect
            // gates for a request nobody is waiting on and never give them back; see
            // BleHardwareService's ConnectLease doc.
            runCatching { commandsSnapshot.abandonConnect(requestId) }
            throw e
        } finally {
            pendingConnects.remove(requestId)
        }
    }

    /** Ends a connection established by a prior successful [connect] — the "it went fine" half.
     *  Releases that connect's held mutex/semaphore permit and leaves the physical link open,
     *  held for a possible next caller to reuse (mirrors `MulePullClient`'s former
     *  `endConnection(succeeded = true)`/`heldConnection`). */
    suspend fun disconnect(address: String): Boolean = endConnection(address, cancel = false)

    /** Ends a connection established by a prior successful [connect] — the "something went
     *  wrong" half. Releases that connect's held mutex/semaphore permit, actually disconnects,
     *  and evicts the cached `Peripheral` (mirrors `MulePullClient`'s former
     *  `endConnection(succeeded = false)`/`evictAfterFailedConnect`), so a later `connect` to
     *  this address gets a genuinely fresh instance rather than inheriting a poisoned one. */
    suspend fun cancelConnection(address: String): Boolean = endConnection(address, cancel = true)

    private suspend fun endConnection(address: String, cancel: Boolean): Boolean {
        val commandsSnapshot = commands ?: return false
        val requestId = requestIdGenerator.incrementAndGet()
        val deferred = CompletableDeferred<Boolean>()
        pendingDisconnects[requestId] = deferred
        if (cancel) commandsSnapshot.cancelConnection(requestId, address) else commandsSnapshot.disconnect(requestId, address)
        return try {
            deferred.await()
        } finally {
            pendingDisconnects.remove(requestId)
        }
    }

    suspend fun readCharacteristic(address: String, characteristicUuid: ParcelUuid): ReadResult {
        val commandsSnapshot = commands ?: return ReadResult(ByteArray(0), ERROR_SUBPROCESS_UNBOUND)
        val requestId = requestIdGenerator.incrementAndGet()
        val deferred = CompletableDeferred<ReadResult>()
        pendingReads[requestId] = deferred
        commandsSnapshot.readCharacteristic(requestId, address, characteristicUuid)
        return try {
            deferred.await()
        } finally {
            pendingReads.remove(requestId)
        }
    }

    suspend fun writeCharacteristic(address: String, characteristicUuid: ParcelUuid, value: ByteArray, writeType: Int): WriteResult {
        val commandsSnapshot = commands ?: return WriteResult(success = false, ERROR_SUBPROCESS_UNBOUND)
        val requestId = requestIdGenerator.incrementAndGet()
        val deferred = CompletableDeferred<WriteResult>()
        pendingWrites[requestId] = deferred
        commandsSnapshot.writeCharacteristic(requestId, address, characteristicUuid, value, writeType)
        return try {
            deferred.await()
        } finally {
            pendingWrites.remove(requestId)
        }
    }

    /** Paces [chunks] through one write per element, all against the same connection — see
     *  [IBleHardwareCommands]'s own doc for why this is one IPC call rather than one per chunk.
     *  Increment 5: batched across multiple IPC calls via [batchedForBinderSafety] — see
     *  [sendNotifyChunksPaced]'s own doc, same reasoning and same accumulated-total shape. */
    suspend fun writeChunksPaced(address: String, characteristicUuid: ParcelUuid, chunks: List<ByteArray>, writeType: Int): WriteChunksResult {
        var totalSent = 0
        for (batch in batchedForBinderSafety(chunks)) {
            val commandsSnapshot = commands ?: return WriteChunksResult(chunksSent = totalSent, failureReason = "subprocess not bound")
            val requestId = requestIdGenerator.incrementAndGet()
            val deferred = CompletableDeferred<WriteChunksResult>()
            pendingWriteChunks[requestId] = deferred
            commandsSnapshot.writeChunksPaced(requestId, address, characteristicUuid, ChunkListDto(batch), writeType)
            val result = try {
                deferred.await()
            } finally {
                pendingWriteChunks.remove(requestId)
            }
            totalSent += result.chunksSent
            if (result.failureReason != null || result.chunksSent < batch.size) {
                return WriteChunksResult(chunksSent = totalSent, failureReason = result.failureReason)
            }
        }
        return WriteChunksResult(chunksSent = totalSent, failureReason = null)
    }

    /** Starts collecting notifications on [characteristicUuid] until a single-byte [endMarkerByte]
     *  arrives (or [timeoutMillis] passes), returning the [Deferred] **unawaited** — the caller
     *  must start this before writing whatever request triggers the peripheral's own notify
     *  stream, then await the result only after that write lands, exactly mirroring
     *  `collectChunkedResponse`'s original subscribe-before-request ordering. */
    fun observeUntilMarker(address: String, characteristicUuid: ParcelUuid, endMarkerByte: Int, timeoutMillis: Long): Deferred<ObserveResult> {
        val commandsSnapshot = commands
        val deferred = CompletableDeferred<ObserveResult>()
        if (commandsSnapshot == null) {
            deferred.completeExceptionally(SubprocessDeadException())
            return deferred
        }
        val requestId = requestIdGenerator.incrementAndGet()
        pendingObserves[requestId] = deferred
        commandsSnapshot.observeUntilMarker(requestId, address, characteristicUuid, endMarkerByte, timeoutMillis)
        deferred.invokeOnCompletion { pendingObserves.remove(requestId) }
        return deferred
    }

    /** Same shape as [observeUntilMarker], for a notify stream with no reliable end-of-stream
     *  marker — see [IBleHardwareCommands.observeUntilQuiet]'s own doc. Returns once no new chunk
     *  has arrived for [quietPeriodMillis], or [timeoutMillis] passes overall. Deliberately
     *  ignorant of this stream's own `seq`/`totalChunks` chunk-header framing (unlike the
     *  in-process `awaitPeerStreamSettled` this replaces, which could return the instant every
     *  expected chunk arrived) — [BleHardwareService] only tracks raw arrival timing, trading
     *  that one latency optimization away for not needing to teach the subprocess
     *  [mobile.racemaster.mule.MuleGattProfile]'s peer-chunk framing; the caller
     *  ([mobile.racemaster.mule.MulePullClient.exchangePeerData]) still does the actual
     *  decode/gap-check against what this returns, unchanged. */
    fun observeUntilQuiet(address: String, characteristicUuid: ParcelUuid, quietPeriodMillis: Long, timeoutMillis: Long): Deferred<ObserveResult> {
        val commandsSnapshot = commands
        val deferred = CompletableDeferred<ObserveResult>()
        if (commandsSnapshot == null) {
            deferred.completeExceptionally(SubprocessDeadException())
            return deferred
        }
        val requestId = requestIdGenerator.incrementAndGet()
        pendingObserves[requestId] = deferred
        commandsSnapshot.observeUntilQuiet(requestId, address, characteristicUuid, quietPeriodMillis, timeoutMillis)
        deferred.invokeOnCompletion { pendingObserves.remove(requestId) }
        return deferred
    }

    suspend fun ping(): Boolean {
        val commandsSnapshot = commands ?: return false
        val deferred = bindMutex.withLock {
            CompletableDeferred<Unit>().also { pendingPong = it }
        }
        commandsSnapshot.ping(requestIdGenerator.incrementAndGet())
        return try {
            deferred.await()
            true
        } catch (e: SubprocessDeadException) {
            false
        }
    }

    fun selfDestructSubprocess() {
        commands?.selfDestruct(requestIdGenerator.incrementAndGet())
    }

    private class SubprocessDeadException : Exception()
    private class ScanFailedException(reason: String) : Exception(reason)

    companion object {
        private const val TAG = "BleSubprocessConnection"

        // errorStatus value used locally (never sent over AIDL) whenever a call couldn't even be
        // issued because nothing is currently bound — distinct from any real GATT status code
        // BleHardwareService itself might report, so a caller logging this can tell "never
        // reached the subprocess" apart from "the subprocess tried and the radio said no."
        const val ERROR_SUBPROCESS_UNBOUND = -1

        // Stable sentinel string for AdvertisingEvent.Failure.reason specifically for
        // ADVERTISE_FAILED_DATA_TOO_LARGE — PeripheralSyncService's own collector pattern-matches
        // on this exact value to decide whether to retry with a smaller scan-response payload
        // (see BleHardwareService.failureReasonFor's own doc for why that decision can't be made
        // in the subprocess itself: only the main process knows how to build a smaller
        // AdvertiseData).
        const val ADVERTISE_FAILED_DATA_TOO_LARGE_REASON = "ADVERTISE_FAILED_DATA_TOO_LARGE"
    }
}

/** Result of a single [BleSubprocessConnection.readCharacteristic] call. [errorStatus] is 0 on
 *  success, matching `BluetoothGatt.GATT_SUCCESS`. */
data class ReadResult(val value: ByteArray, val errorStatus: Int)

/** Result of a single [BleSubprocessConnection.writeCharacteristic] call. */
data class WriteResult(val success: Boolean, val errorStatus: Int)

/** Result of one [BleSubprocessConnection.writeChunksPaced] call — [chunksSent] is how many of
 *  the requested chunks actually went out before [failureReason] (null on full success) stopped
 *  the loop. */
data class WriteChunksResult(val chunksSent: Int, val failureReason: String?)

/** Result of one [BleSubprocessConnection.observeUntilMarker]/[observeUntilQuiet] call. */
data class ObserveResult(val chunks: List<ByteArray>, val timedOut: Boolean)

/** Result of one [BleSubprocessConnection.sendNotifyChunksPaced] call — [stalled] covers both "a
 *  chunk's own onNotificationSent never arrived within BleHardwareService's own BleHardwareTuning.CHUNK_SEND_TIMEOUT"
 *  and "nothing was connected/no such characteristic at all" — a caller doesn't need to tell
 *  those apart, both mean "this stream didn't complete, let the central retry." */
data class NotifyChunksResult(val chunksSent: Int, val stalled: Boolean)

/** One raw GATT write request relayed from [BleHardwareService]'s own GATT server — see
 *  [BleSubprocessConnection.gattWriteRequestEvents]'s own doc. [value] is the full write (already
 *  reassembled if it arrived as a prepared/long write — see BleHardwareService's own
 *  onExecuteWrite doc), never a partial fragment. */
data class GattWriteRequestEvent(
    val address: String,
    val attRequestId: Int,
    val characteristicUuid: ParcelUuid,
    val responseNeeded: Boolean,
    val offset: Int,
    val value: ByteArray,
)

/** One raw GATT read request relayed from [BleHardwareService]'s own GATT server — see
 *  [BleSubprocessConnection.gattReadRequestEvents]'s own doc. */
data class GattReadRequestEvent(val address: String, val attRequestId: Int, val characteristicUuid: ParcelUuid, val offset: Int)

/** A central's connect/disconnect against [BleHardwareService]'s own GATT server — see
 *  [BleSubprocessConnection.connectionStateChangeEvents]'s own doc. */
data class ConnectionStateChangeEvent(val address: String, val connected: Boolean, val status: Int)

/** A negotiated-MTU update for one of [BleHardwareService]'s own GATT server connections — see
 *  [BleSubprocessConnection.mtuChangeEvents]'s own doc. */
data class MtuChangeEvent(val address: String, val mtu: Int)

/** One outcome of a GATT-server/advertiser lifecycle command — see
 *  [BleSubprocessConnection.advertisingEvents]'s own doc for why this arrives as a stream rather
 *  than an awaited call result. [requestId] is whichever call's bytes actually ended up being
 *  applied; several calls coalesced together (see BleHardwareService's own
 *  startPeripheralActorLoop doc) only ever produce one of these, correlated to the most recent
 *  one. */
sealed interface AdvertisingEvent {
    /** [identityUpdate] is true when this reports an [BleSubprocessConnection.updateAdvertisedIdentity]
     *  request — the running advertising set's data was swapped in place — and false when it
     *  reports the advertiser actually starting (or restarting). */
    data class Success(val requestId: Long, val identityUpdate: Boolean = false) : AdvertisingEvent

    /** [reason] is [BleSubprocessConnection.ADVERTISE_FAILED_DATA_TOO_LARGE_REASON] for that one
     *  specific, retryable failure, or a free-text "status=$code"/timeout description otherwise. */
    data class Failure(val requestId: Long, val reason: String) : AdvertisingEvent

    /** addService() either failed or never confirmed via onServiceAdded within
     *  BleHardwareService's own BleHardwareTuning.SERVICE_ADD_TIMEOUT — non-fatal (advertising proceeds anyway, see
     *  BleHardwareService's own startGattServerAndAdvertising doc), reported purely for
     *  PeripheralSyncService's own logging. [status] is BleHardwareService's own
     *  SERVICE_ADD_TIMED_OUT_STATUS sentinel (-1) for the timeout case, a real GATT status
     *  otherwise. */
    data class ServiceAddProblem(val requestId: Long, val status: Int) : AdvertisingEvent
}

// Binder's per-transaction buffer limit isn't a documented constant (it's historically been an
// implementation detail around ~1MB, shared across a process's concurrently in-flight
// transactions, not a hard per-call ceiling) — BINDER_SAFE_BATCH_BYTES picks a conservative
// target several times under even the most pessimistic real-world figure cited for it, so a
// batch built from this never comes close regardless of exactly where that line really sits on
// a given device. Each individual chunk here is already small (MuleGattProfile.MAX_SAFE_CHUNK_SIZE_BYTES,
// 509 bytes), so this bounds how many of them accumulate into one ChunkListDto/Parcel, not the
// shape of any one chunk.
internal const val BINDER_SAFE_BATCH_BYTES = 150_000

/** Splits [chunks] into consecutive sub-lists, each kept under [BINDER_SAFE_BATCH_BYTES] of total
 *  element size (never splitting a single chunk itself, however large) — see
 *  [BleSubprocessConnection.sendNotifyChunksPaced]/[BleSubprocessConnection.writeChunksPaced]'s
 *  own docs for why a whole transfer's chunk list can't just cross the IPC boundary as one
 *  Binder parameter. A transfer under the limit — the common case, most pulls — produces exactly
 *  one batch, so this costs nothing beyond the size summation for anything that was already
 *  Binder-safe before this existed. */
internal fun batchedForBinderSafety(chunks: List<ByteArray>): List<List<ByteArray>> {
    if (chunks.isEmpty()) return listOf(emptyList())
    val batches = mutableListOf<List<ByteArray>>()
    var current = mutableListOf<ByteArray>()
    var currentBytes = 0
    for (chunk in chunks) {
        if (current.isNotEmpty() && currentBytes + chunk.size > BINDER_SAFE_BATCH_BYTES) {
            batches += current
            current = mutableListOf()
            currentBytes = 0
        }
        current += chunk
        currentBytes += chunk.size
    }
    if (current.isNotEmpty()) batches += current
    return batches
}

/** A report from the BLE process about the raw scan — see [IBleHardwareCallback.onScanStats] and
 *  its neighbours. */
sealed interface ScanHealthEvent {
    /** The scan went abruptly silent after a dense stream. */
    data object StallStarted : ScanHealthEvent

    /** Results resumed after a silence of [silentMillis]; [denseBefore] says it cut off a dense stream. */
    data class SilenceEnded(val silentMillis: Long, val denseBefore: Boolean) : ScanHealthEvent

    /** Counts for the last few seconds: everything the radio delivered, and what was forwarded. */
    data class Stats(val rawResults: Int, val forwardedResults: Int) : ScanHealthEvent

    /** The BLE process died and was rebound: anything it had reported is moot. */
    data object SubprocessRestarted : ScanHealthEvent
}
