package mobile.racemaster.ble;

import mobile.racemaster.ble.AdvertisementDto;
import mobile.racemaster.ble.ChunkListDto;
import mobile.racemaster.ble.ConnectResultDto;
import android.os.ParcelUuid;

// Subprocess (BleHardwareService) -> main process. Every method is oneway: the main process
// never blocks waiting on one of these, since the whole point of this boundary is that nothing
// on either side should ever be left parked inside a Binder transaction a wedged native call
// could leave unanswered forever. Request-correlated events (onConnectResult etc.) carry the
// same requestId the triggering IBleHardwareCommands call used, so BleSubprocessConnection can
// resolve the right pending CompletableDeferred; continuous events (onScanResult,
// onGattWriteRequest, onConnectionStateChanged, ...) carry none, since they're not replies to
// any one command.
oneway interface IBleHardwareCallback {

    // --- Central: scanning ---
    void onScanResult(in AdvertisementDto advertisement);
    void onScanFailed(long requestId, String reason);
    // About the RAW scan (everything the radio delivers, before the BLE process drops what isn't
    // ours — see ScanForwardFilter), which the main process no longer sees directly.
    // The scan went abruptly silent after a dense stream (see ScanStallTracker).
    void onScanStallStarted();
    // Results resumed after a silence of at least a few seconds.
    void onScanSilenceEnded(long silentMillis, boolean denseBefore);
    // Every few seconds while scanning: how many raw results arrived, and how many were forwarded.
    void onScanStats(int rawResults, int forwardedResults);

    // --- Central: connect/GATT ---
    void onConnectResult(long requestId, in ConnectResultDto result);
    void onDisconnectResult(long requestId, boolean success);
    void onReadResult(long requestId, in byte[] value, int errorStatus);
    void onWriteResult(long requestId, boolean success, int errorStatus);
    void onWriteChunksPacedResult(long requestId, int chunksSent, String failureReason);
    void onObserveResult(long requestId, in ChunkListDto chunks, boolean timedOut);
    void onConnectionStateChanged(String address, boolean connected, int status);
    void onMtuChanged(String address, int mtu);

    // --- Peripheral: GATT server + advertiser ---
    // Raw events handleWrite/onCharacteristicReadRequest now react to in the main process —
    // see PeripheralSyncService's own doc for why the business branches themselves never moved.
    void onGattWriteRequest(String address, int attRequestId, in ParcelUuid characteristicUuid,
            boolean responseNeeded, int offset, in byte[] value);
    void onGattReadRequest(String address, int attRequestId, in ParcelUuid characteristicUuid,
            int offset);
    void onNotifyChunksPacedResult(long requestId, int chunksSent, boolean stalled);
    void onAdvertisingSuccess(long requestId);
    void onAdvertisingFailure(long requestId, String reason);
    // Why the advertiser did something that changes the on-air address (a real start/restart, the
    // stack stopping or pausing a set), for the main process's BleConnectionLog. Free text.
    void onAdvertisingDiagnostic(String message);
    void onServiceAddFailedOrTimedOut(long requestId, int status);

    // --- Lifecycle ---
    void onPong(long requestId);
}
