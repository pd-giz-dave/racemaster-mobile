package mobile.racemaster.data.ble;

import mobile.racemaster.data.ble.AdvertisementDto;
import mobile.racemaster.data.ble.ChunkListDto;
import mobile.racemaster.data.ble.ConnectResultDto;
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
    void onServiceAddFailedOrTimedOut(long requestId, int status);

    // --- Lifecycle ---
    void onPong(long requestId);
}
