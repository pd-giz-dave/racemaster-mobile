package mobile.racemaster.ble

import android.os.ParcelUuid
import mobile.racemaster.clocksync.AppClock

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
data class GattReadRequestEvent(
    val address: String,
    val attRequestId: Int,
    val characteristicUuid: ParcelUuid,
    val offset: Int,
    /** When the main process received the request over AIDL, so the handler can report how long it
     *  sat queued behind the collector before being answered (see PeripheralSyncService's DeviceInfo
     *  read log line). */
    val receivedAtMillis: Long = AppClock.nowMillis(),
)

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

    /** A line of BleHardwareService's own advertiser bookkeeping — why a real (re)start happened,
     *  or the stack stopping/pausing/resuming the set — relayed because that process has no
     *  BleConnectionLog. See PeripheralSyncService.observeAdvertisingEvents. */
    data class Diagnostic(val message: String) : AdvertisingEvent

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
