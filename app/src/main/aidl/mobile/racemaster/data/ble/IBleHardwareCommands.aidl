package mobile.racemaster.data.ble;

import mobile.racemaster.data.ble.ChunkListDto;
import mobile.racemaster.data.ble.IBleHardwareCallback;
import android.bluetooth.le.AdvertiseData;
import android.os.ParcelUuid;

// Main process -> subprocess (BleHardwareService). Every method is oneway and takes a
// requestId: a synchronous call here would leave the calling Binder thread parked inside the
// transaction if the subprocess's own native BT call is the thing that's wedged, which is
// exactly the un-killable-via-cancellation problem this whole boundary exists to get away from.
// Results arrive later through IBleHardwareCallback, correlated by the same requestId.
//
// Composite ops (writeChunksPaced/observeUntilMarker/observeUntilQuiet/sendNotifyChunksPaced)
// exist so that an operation whose only reason for multiple native round trips is pacing against
// a hardware completion callback (onNotificationSent, a WithResponse write's own completion)
// crosses the IPC boundary once per transfer, not once per physical BLE packet — the main
// process pre-frames the whole chunk sequence (pure business/wire-format logic, e.g.
// MuleGattProfile's chunk encoding) and hands the subprocess the finished list to pace through.
oneway interface IBleHardwareCommands {

    void registerCallback(IBleHardwareCallback callback);

    // --- Central: scanning ---
    void scanStart(long requestId, boolean lowLatency);
    void scanStop(long requestId);
    void setLowLatencyScanning(boolean lowLatency);

    // --- Central: connect/GATT (composite connect mirrors today's connectOrEvict: service
    // discovery + MTU negotiation + held-connection reuse, all inside this one call) ---
    void connect(long requestId, String address);
    void disconnect(long requestId, String address);
    void cancelConnection(long requestId, String address);
    // The main process gave up on connect(connectRequestId) — timed out or cancelled — before (or
    // just as) it got the result. Cancels the connect if it's still running, or ends the
    // connection it already made, so the connect gates it holds are always given back. See
    // ConnectLease's own doc for the leak this closes.
    void abandonConnect(long connectRequestId);
    void readCharacteristic(long requestId, String address, in ParcelUuid characteristicUuid);
    void writeCharacteristic(long requestId, String address, in ParcelUuid characteristicUuid,
            in byte[] value, int writeType);
    void writeChunksPaced(long requestId, String address, in ParcelUuid characteristicUuid,
            in ChunkListDto chunks, int writeType);
    void observeUntilMarker(long requestId, String address, in ParcelUuid characteristicUuid,
            int endMarkerByte, long timeoutMillis);
    void observeUntilQuiet(long requestId, String address, in ParcelUuid characteristicUuid,
            long quietPeriodMillis, long timeoutMillis);

    // --- Peripheral: GATT server + advertiser lifecycle ---
    // ensureGattServerAndAdvertisingUp carries the already-built identity bytes directly (unlike
    // the Increment 0 stub's original (requestId, freshActivation)-only signature) because a
    // fresh start can't wait for a separate, later updateAdvertisedIdentity call to supply them —
    // buildPrimaryAdvertiseData()/buildScanResponseData() stay in the main process (they read
    // business state this process must never have, see this interface's own class doc), so the
    // bytes for a brand-new advertising session have to arrive with the command that starts one.
    void ensureGattServerAndAdvertisingUp(long requestId, boolean freshActivation, boolean lowLatency,
            in AdvertiseData primary, in AdvertiseData scanResponse);
    void tearDownGattServerAndAdvertising(long requestId);
    void updateAdvertisedIdentity(long requestId, in AdvertiseData primary,
            in AdvertiseData scanResponse);
    void setAdvertisingSuppressed(long requestId, boolean suppressed);

    // --- Peripheral: responding to a relayed GATT request + composite notify send ---
    void sendGattResponse(long requestId, String address, int attRequestId, int status,
            int offset, in byte[] value);
    void sendNotifyChunksPaced(long requestId, String address, in ParcelUuid characteristicUuid,
            in ChunkListDto chunks);

    // --- Lifecycle ---
    // selfDestruct deliberately attempts no graceful teardown first — the whole premise is that
    // the radio may be wedged below anything a normal teardown could reach anyway (mirrors
    // util/AppRestart.kt's existing reasoning for the whole-process case). Serviced by a fresh
    // Binder thread-pool thread, independent of whatever thread is parked inside a wedged native
    // call, so it runs even while this process is otherwise stuck — see BleHardwareService's own
    // doc for the full reasoning.
    void selfDestruct(long requestId);
    void ping(long requestId);
}
