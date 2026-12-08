package mobile.racemaster.data.mule

import mobile.racemaster.data.localserver.AnnouncementSource
import mobile.racemaster.data.db.entity.HistoryAction
import mobile.racemaster.data.db.entity.HistoryMode
import mobile.racemaster.data.db.entity.RaceEntity

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothGatt
import android.bluetooth.le.AdvertiseData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.ParcelUuid
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.serialization.json.Json
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.milliseconds
import mobile.racemaster.MainActivity
import mobile.racemaster.RacemasterApplication
import mobile.racemaster.data.ble.AdvertisingEvent
import mobile.racemaster.data.ble.ConnectionStateChangeEvent
import mobile.racemaster.data.ble.GattReadRequestEvent
import mobile.racemaster.data.ble.GattWriteRequestEvent
import mobile.racemaster.data.ble.MtuChangeEvent
import mobile.racemaster.data.ble.BleSubprocessConnection
import mobile.racemaster.data.db.dao.PulledSourceSummary
import mobile.racemaster.data.settings.AppMode
import mobile.racemaster.data.settings.DEFAULT_RACE_STALE_AFTER_DAYS
import mobile.racemaster.data.settings.toHistoryMode

/**
 * Runs on every device (Time, Bibs, CP and Mule) regardless of which screen is showing, so a
 * Mule can discover and pull from a Time/Bibs/CP phone without its operator doing anything.
 * Advertises [MuleGattProfile.SERVICE_UUID] (plus a scan-response payload carrying a cheap,
 * non-authoritative name + lastLineNumber hint — see [MuleGattProfile.encodeAdvertisedIdentity]
 * — so a scanner can decide whether it's even worth connecting at all before it does) and
 * answers a pull request by streaming one of three things: this device's own unsynced
 * splits/entries (the default — see [computeRecordsPayload]); for a request naming a specific
 * [RelayManifestEntry], whatever it's separately holding on that origin's behalf in its own
 * pulled inbox (see [computeRelayedRecordsPayload]) — this second path is what lets a Mule
 * relay another Mule's already-pulled data on to a third device, not just serve its own race;
 * or, for [PullRequest.requestRelayManifest], its own current `List<RelayManifestEntry>` (see
 * [computeRelayManifestPayload]) — a puller fetches this only after
 * seeing [DeviceInfo.relayCount] > 0, since the manifest itself travels over the chunked DATA
 * stream rather than the single-read DEVICE_INFO characteristic (see RelayManifestEntry's own
 * doc for why). Also starts [MuleSyncEngine] unconditionally — so every phone,
 * regardless of its own current mode, is simultaneously scanning for and pulling from every
 * *other* nearby device (leaf phone or fellow Mule alike) and pushing to the server, not just
 * serving/self-pushing its own data. This is what lets a single phone record Time or Bibs
 * or CP mode and act as a Mule at the same time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PeripheralSyncService : Service() {

    private val container by lazy { (application as RacemasterApplication).container }
    private val serviceJob = SupervisorJob()

    // A background service that's always running and talks to arbitrary other phones over
    // BLE is exactly the place a stray uncaught exception (a BLE stack quirk, a malformed
    // peer response, ...) must never crash the whole app — the operator could be mid-race on
    // an unrelated screen. Without this handler, any exception escaping a serviceScope.launch
    // block (Kotlin coroutines' default behavior) takes down the entire process; this logs it
    // instead. Individual call sites should still catch what they can anticipate — this is
    // the last-resort net, not a substitute for that.
    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e(TAG, "Uncaught exception in PeripheralSyncService — swallowed to avoid crashing the app", throwable)
    }
    private val serviceScope = CoroutineScope(serviceJob + Dispatchers.IO + exceptionHandler)

    // Fallback baseline for startBleWedgeWatchdogLoop's own elapsed-time check, for the window
    // before either BluetoothStateRepository.lastScanResultAtMillis/lastPolledAtMillis has ever
    // been set at all (a fresh service start, or a radio that's been wedged since before this
    // process even began) — without this, "never happened" (null) would otherwise have to be
    // treated as "not stale yet" rather than potentially the most stale case of all.
    private val serviceStartedAtMillis = System.currentTimeMillis()
    // encodeDefaults = true — kotlinx.serialization otherwise omits a field entirely from the
    // wire JSON whenever its value equals its Kotlin default, e.g. DeviceInfo.pollIntervalMs
    // when this device is running the stock RECOMMENDED_POLL_INTERVAL_MS value. That's harmless
    // for a same-codebase decoder (it just falls back to the identical Kotlin default), but the
    // racemaster web app's own JS decoder has its own, independently-hardcoded fallback
    // (mule-ble.js's DEFAULT_POLL_INTERVAL_MS) that can silently drift out of sync with this
    // one — confirmed in the field: the phone's actual interval was never reaching the web app
    // at all, it was just always using its own stale local default instead.
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    // gattServer/advertiser/advertisingSet/isAdvertising, and every function that used to touch
    // them directly (startGattServerAndAdvertising, handleEnsureUp, retryAdvertisingOnly, the
    // advertise callbacks, the raw GATT-server-callback object itself) have all moved into
    // BleHardwareService (the :ble subprocess) — see that class's own doc. This service now talks
    // to them only through container.bleSubprocessConnection: ensureGattServerAndAdvertisingUp/
    // tearDownGattServerAndAdvertising/updateAdvertisedIdentity/setAdvertisingSuppressed to drive
    // them, and the gattWriteRequestEvents/gattReadRequestEvents/connectionStateChangeEvents/
    // mtuChangeEvents/advertisingEvents collectors below to react to what they report back.
    // buildPrimaryAdvertiseData()/buildScanResponseData() stay here unchanged (they read
    // business state — deviceName, servingState, currentMode, ... — the subprocess must never
    // have), now feeding those IPC calls instead of advertiser/advertisingSet directly.

    private var deviceId: String = ""

    // Kept live for this service's whole lifetime by observeDeviceName() below — a rename via
    // NameDeviceScreen must reach onCharacteristicReadRequest's DeviceInfo replies immediately,
    // not just the next time this long-running service happens to restart. @Volatile for the
    // same cross-thread visibility reason as servingState below — written from a
    // serviceScope coroutine, read from the GATT callback thread.
    @Volatile
    private var deviceName: String = ""

    // Kept live the same way deviceName is above, by observeAppMode() below — this is what lets
    // the advertised scan-response payload's mode byte (see MuleGattProfile.AdvertisedIdentity's
    // own doc) reflect a ModePickerScreen switch on its very next advertisement refresh, not just
    // the next time this long-running service happens to restart.
    @Volatile
    private var currentMode: AppMode? = null

    // Kept live the same way currentMode is above, by observeMuleSyncEnabled() below — independent
    // of currentMode (see SettingsRepository.muleSyncEnabled's own doc): this is what gates
    // advertisedInMule/MULE_MODE_MARKER_SERVICE_UUID in startAdvertising, not currentMode.
    @Volatile
    private var muleSyncEnabled: Boolean = false

    // Mule Mode peer-sync feature, Phase 3 — mirrors MulePullClient's own scan-mode switch (see
    // its setLowLatencyScanning doc) on the advertising side: BALANCED by default, switched to
    // LOW_LATENCY while a same-group peer is nearby OR a mode screen is actively hunting for one
    // at all (see recomputeLowLatencyAdvertising below), to speed up first-detection itself
    // rather than only post-match tracking. A live session chasing a real "not detecting nearby
    // peers" report mistakenly attributed it to exactly this and reverted it to the narrower
    // "nearby only" trigger; confirmed on-device afterward (ble-connection-log.txt — see
    // BleConnectionLog's own doc) that pairing actually completes fine with this widened
    // trigger, so this reverts back to it — the real fault that day was a stuck BLE/software
    // state from a long-running process, not this. Set by recomputeLowLatencyAdvertising below.
    // Read fresh by startAdvertisingAttempt on every (re)start, same as currentMode/muleSyncEnabled.
    @Volatile
    private var lowLatencyAdvertising: Boolean = false

    // Raw input to recomputeLowLatencyAdvertising — see that function's own doc.
    @Volatile
    private var sameGroupPeerNearby: Boolean = false

    // Same-mode peer-sync feature follow-up (TODO.md: a phone that exited its mode screen via
    // Home/Back — settingsRepository.appMode/activeRaceId deliberately left untouched, so this
    // service kept advertising the identical group identity — kept showing up as a pairing
    // CANDIDATE in every other nearby device's own picker, confirmed live as a real bug).
    // Mirrors PeerSyncEngine.setActive's own "is some mode screen actually driving peer sync"
    // signal; see buildScanResponseData's own doc for how this blanks the advertised group
    // identity, not just this device's own pick-making (which PeerSyncEngine.setActive already
    // handled on its own). Defaults false, mirroring PeerSyncEngine.screenActive's own false
    // default — confirmed live as a second instance of the exact same bug: a phone sitting on
    // Mode Picker, having never opened Count/Bibs Mode this app session (so neither this nor the
    // engine's own screenActiveFlow had ever been told otherwise), has a `true` default meant it
    // kept broadcasting its persisted race/mode identity as a normal pairing candidate to every
    // other nearby phone despite no mode screen ever having been open on it at all.
    @Volatile
    private var peerSyncScreenActive: Boolean = false

    // Whether PeerSyncEngine currently reports an actually-confirmed (mutual) partner — see
    // recomputeSuppression's own doc for why suppression is gated on this specifically, not
    // merely sameGroupPeerNearby/peerSyncScreenActive.
    @Volatile
    private var isPaired: Boolean = false

    @Volatile
    private var servingState = ServingState()

    // See DeviceInfo.lastCountStatusLineNumber's own doc — kept live the same way servingState
    // itself is, by observeCountStatusLineNumber() below, rather than computed inline inside
    // onCharacteristicReadRequest: that callback runs synchronously on the platform's own GATT
    // callback thread, never inside a coroutine, so it can only ever read an already-cached
    // value here, exactly like every other DeviceInfo field above it.
    @Volatile
    private var cachedLastCountStatusLineNumber: Long = 0

    // Kept live the same way deviceName is above — what this device is currently able to
    // relay on behalf of other, genuinely different origin devices (its own pulled_records
    // inbox), reflected into DeviceInfo.relayCount on every read and computeRelayManifestPayload's own
    // full list on every fetch, so a neighbour scanning this device sees relay-worthy data
    // appear/advance without this service needing to restart.
    @Volatile
    private var relayManifest: List<PulledSourceSummary> = emptyList()

    // See DeviceInfo.relayManifestVersion's own doc — bumped only in observeRelayManifest()
    // below, and only when the manifest genuinely changed, never on every emission.
    @Volatile
    private var relayManifestVersion: Int = 0

    // This device's own races awaiting a deletion tombstone's acknowledgement (see
    // RaceRepository.requestDeleteRace). Only the ACTIVE race is served as this device's own race,
    // and a deleted race never is one — so each is offered through the relay manifest instead,
    // with this device as its origin, letting mules and the web app pull (and ack) it exactly the
    // way they already pull any relayed source.
    @Volatile
    private var selfTombstones: List<RaceEntity> = emptyList()

    // Kept live the same way deviceName/currentMode are above, by observeRaceStaleAfterDays()
    // below — SettingsRepository.raceStaleAfterDays's general cutoff, applied here to what this
    // device is willing to relay onward to another Mule (see freshRelayManifest below), the BLE
    // counterpart to MuleRepository.pushToServer's own identical cutoff — closes TODO.md's "do
    // not propagate history that is more than 2 days old".
    @Volatile
    private var raceStaleAfterDays: Int = DEFAULT_RACE_STALE_AFTER_DAYS

    private data class ServingState(
        val raceId: Long? = null,
        val raceLabel: String = "",
        val lastLineNumber: Long = 0,
        // Fed into the advertised convergence-group fingerprint (see
        // MuleGattProfile.AdvertisedIdentity.locationCode's own doc) — never read for anything
        // else in this class, since every other use of this device's location already goes
        // through RaceEntity directly.
        val location: String = "",
    )

    // Lets an already-answered PullRequest.requestKey be replayed instead of recomputed —
    // e.g. the same requester retrying after a dropped mid-stream connection, or asking again
    // via a different simultaneous route. Keyed by PullRequest.requestKey (see its own doc for
    // why that's deterministic, not a fresh random value per call — a random key could never
    // collide with itself, so could never actually get deduped here). Invalidated wholesale
    // (see observeServingState/observeRelayManifest below) whenever the underlying data this
    // device could answer with actually changes — that invalidate-on-change hook is what makes
    // correctness here not depend on tuning MAX_CACHED_RESPONSES/CACHED_RESPONSE_MAX_AGE_MS;
    // those two are pure defensive backstops in case a collector is ever missed, not the real
    // correctness mechanism.
    // @Volatile for the same cross-thread visibility reason as deviceName/servingState above —
    // every access happens inside a serviceScope coroutine (Dispatchers.IO's thread pool), not
    // necessarily the same underlying thread each time.
    @Volatile
    private var recentResponses: Map<String, CachedResponse> = emptyMap()

    // Negotiated ATT MTU per connected central (keyed by MAC address) — see onMtuChanged.
    // Falls back to MuleGattProfile.FALLBACK_CHUNK_SIZE_BYTES for a device that never
    // negotiates (or hasn't yet when computeRecordsPayload() runs).
    //
    // Concurrent: written by the MTU-change collector and removed by the connection-state collector,
    // both on serviceScope's Dispatchers.IO threads, and read from the GATT write/read handlers.
    private val deviceMtus = java.util.concurrent.ConcurrentHashMap<String, Int>()

    // The DeviceInfo value each central is part-way through reading, taken at its offset-0 read.
    // A value longer than one read response (negotiated MTU − 1) arrives as a sequence of
    // offset reads ("read blob"); rebuilding it for every one of those let the pieces come from
    // two different versions whenever anything changed in between (a Ping bumping
    // lastLineNumber is enough), splicing into garbage the central can't decode.
    private val deviceInfoSnapshots = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()

    // Raw bytes accumulated for an in-flight PROGRESS_CHARACTERISTIC_UUID delivery, keyed by MAC
    // address — application-level chunking (ordinary immediate writes, terminated by
    // END_OF_STREAM_MARKER, mirroring how this device's own DATA notify stream is framed — see
    // MuleGattProfile's class doc), not Android's own prepared-write/long-write queueing (now
    // handled entirely inside BleHardwareService, which relays only the fully-reassembled write
    // here) — the racemaster web app's own deliverProgress() deliberately avoids relying on that
    // instead (see its own doc: no requestMtu()-equivalent exists for page JS to size chunks
    // against reliably).
    //
    // Concurrent for the same reason as deviceMtus: the map is cleared by the connection-state
    // collector while the write handler fills it. Each per-address list is only ever appended to by
    // that address's own (serial) write handler.
    private val pendingProgressBytes = java.util.concurrent.ConcurrentHashMap<String, MutableList<ByteArray>>()

    // The Mule Mode peer-sync feature's own per-connection state — see
    // mobile.racemaster.data.peersync.PeerSyncEngine's own doc for the central/peripheral role
    // negotiation this belongs to, and each field's own doc below. All keyed by MAC address, all
    // cleared on disconnect in onConnectionStateChange, same lifecycle pendingProgressBytes/
    // deviceInfoSnapshots already have.

    // The dialing device's own deviceId/deviceName, cached from its PEER_HELLO write — what
    // PEER_SINCE's own read responds with (via peerSyncRepository.lastMergedLineNumber/
    // lastMergedCountStatusLineNumber(deviceId)) and what a reassembled PEER_PUSH_DATA stream is
    // merged under.
    private val peerHelloByAddress = java.util.concurrent.ConcurrentHashMap<String, PeerHello>()

    // Computed asynchronously (a suspend DB call) the moment a PEER_HELLO write arrives, cached
    // here so the synchronous onCharacteristicReadRequest callback for PEER_SINCE — which cannot
    // itself suspend — has something to answer with. The PEER_HELLO write's own GATT response is
    // deferred until this is populated (see that branch's own doc), so by the time the dialing
    // side's WithResponse write actually returns and it proceeds to read PEER_SINCE, this is
    // already here.
    private val peerSinceByAddress = java.util.concurrent.ConcurrentHashMap<String, PeerSince>()

    // The full set of framed chunks most recently sent to this address via PEER_PULL_DATA — kept
    // around briefly (cleared on disconnect, same as everything else here; there's no need for a
    // separate retention timer since a resend request only ever makes sense within the same
    // connection that just received the stream it's about) so a PEER_RESEND_CHARACTERISTIC_UUID
    // write can re-notify exactly the missing seq(s) without recomputing the payload.
    private val lastSentPeerPullChunks = java.util.concurrent.ConcurrentHashMap<String, Map<Int, ByteArray>>()

    // Chunks received so far for this address's current PEER_PUSH_DATA_CHARACTERISTIC_UUID
    // stream, keyed by seq — the write-direction twin of lastSentPeerPullChunks. Checked for
    // completeness after every write (see handleWrite's branch); once every seq up to the
    // declared totalChunks is present, the stream is reassembled and merged immediately — no
    // separate "stream finished" signal needed, since WithResponse writes already arrive to this
    // callback strictly one at a time. Left in place (not cleared) once complete, so a late
    // resent duplicate is harmless; PEER_PUSH_STATUS's own read recomputes the gap fresh from
    // whatever's here at read time regardless.
    private val peerPushChunksByAddress = java.util.concurrent.ConcurrentHashMap<String, MutableMap<Int, ByteArray>>()
    private val peerPushTotalChunksByAddress = java.util.concurrent.ConcurrentHashMap<String, Int>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // Normally unreachable — startIfPermitted's own gate gives every call site that starts
        // this service a permission check first. But this is a START_STICKY service, and the
        // OS restarts one itself after its process dies, calling onCreate() directly with no
        // gate in front of it at all. Confirmed in the field: revoking the Bluetooth
        // permissions (e.g. via system Settings) while this service is running kills the
        // process, the OS immediately restarts the sticky service, and startForeground()'s own
        // FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE check throws an uncaught SecurityException
        // when none of them are held anymore — an unrecoverable crash loop until something
        // re-grants one. Stopping cleanly here instead is the only alternative; Setup Device's
        // own Bluetooth status row (see SetupDeviceScreen's BluetoothPermissionStatus) is what
        // lets the operator notice and re-grant it, which restarts this normally.
        if (!hasConnectPermission() || !hasAdvertisePermission() || !hasScanPermission()) {
            stopSelf()
            return
        }
        startForegroundWithNotification()
        observeServingState()
        observeCountStatusLineNumber()
        observeDeviceName()
        observeAppMode()
        observeMuleSyncEnabled()
        observeRelayManifest()
        observeSelfTombstones()
        observeRaceStaleAfterDays()
        observeAdvertisingWarning()
        observeSameGroupPeerNearby()
        observePeerSyncScreenActive()
        observeOwnPickAndConfirmedPartner()
        observeGattWriteRequests()
        observeGattReadRequests()
        observeConnectionStateChanges()
        observeMtuChanges()
        observeAdvertisingEvents()
        startAdvertisingRetryLoop()
        startBleWedgeWatchdogLoop()
        container.muleSyncEngine.start()
        // Independent sibling of muleSyncEngine, not nested inside it — see PeerSyncEngine's own
        // doc for why this feature must keep running (and keep working) regardless of whether
        // Mule Mode's own engine is started, or what its own transport becomes later.
        container.peerSyncEngine.start()
        container.beaconScanEngine.start()
    }

    // Keeps the `deviceName` field genuinely live for the rest of this process's life —
    // without this, a rename via NameDeviceScreen only ever reached SettingsRepository's own
    // DataStore, never this already-running service, so onCharacteristicReadRequest kept
    // answering every DeviceInfo read with whatever name was current when the service last
    // started (confirmed in the field: a device renamed mid-session kept showing its old name
    // to every nearby Mule until the app itself was killed and relaunched). A rename now
    // reaches every device already scanning for this one on its very next DeviceInfo read,
    // same as any other change to servingState.
    private fun observeDeviceName() {
        serviceScope.launch {
            container.settingsRepository.deviceName.collect { name ->
                if (!name.isNullOrBlank()) deviceName = name
            }
        }
    }

    // A mode switch (e.g. Time -> Bibs via ModePickerScreen) must be reflected in the advertised
    // scan-response payload promptly, purely for the informational mode byte it carries (see
    // MuleGattProfile.AdvertisedIdentity.mode's own doc — no picker filter relies on this
    // anymore, see MULE_MODE_MARKER_SERVICE_UUID's own doc for what does).
    // TxCommand.IdentityChanged below routes into the same coalesced refresh
    // observeServingState already drives for lastLineNumber changes — see startTxActorLoop's
    // own doc.
    private fun observeAppMode() {
        serviceScope.launch {
            container.settingsRepository.appMode.collect { mode ->
                Log.i(TAG, "App mode observed: $mode (was $currentMode)")
                currentMode = mode
                refreshAdvertisedIdentity()
            }
        }
    }

    // Independent of observeAppMode above (see SettingsRepository.muleSyncEnabled's own doc) —
    // this is what the racemaster web app's requestDevice() picker filter actually relies on
    // (via MULE_MODE_MARKER_SERVICE_UUID in the primary advertisement, see advertisedInMule in
    // startAdvertising below), so a toggle on SetupOptionsScreen must reach it just as promptly
    // as a ModePickerScreen mode switch reaches observeAppMode above.
    private fun observeMuleSyncEnabled() {
        serviceScope.launch {
            container.settingsRepository.muleSyncEnabled.collect { enabled ->
                Log.i(TAG, "Mule sync enabled observed: $enabled (was $muleSyncEnabled)")
                muleSyncEnabled = enabled
                refreshAdvertisedIdentity()
            }
        }
    }

    // Same-mode peer-sync feature — mirrors observeMuleSyncEnabled's own shape.
    // PeerSyncEngine.hasSameGroupPeerNearby is that engine's own detection, run entirely
    // independently of MuleSyncEngine (see PeerSyncEngine's own doc for why) — this service just
    // collects it to switch its own advertise mode, the same way it drives the GATT-server/
    // advertiser side of ordinary Mule syncing. Collected rather than read once, since a peer can
    // come into/go out of group-relevance for the whole duration this long-running service is up,
    // not just at startup. Sends both IdentityChanged (lowLatencyAdvertising itself affects the
    // next startAdvertisingAttempt's AdvertiseSettings) and SuppressionChanged — see
    // startTxActorLoop's own doc for why a same-group peer being nearby suppresses the refresh
    // this would otherwise trigger, and why becoming un-suppressed is itself enough to catch the
    // broadcast back up without a second, separate mechanism.
    private fun observeSameGroupPeerNearby() {
        serviceScope.launch {
            container.peerSyncEngine.hasSameGroupPeerNearby.collect { nearby ->
                sameGroupPeerNearby = nearby
                recomputeLowLatencyAdvertising()
                recomputeSuppression()
            }
        }
    }

    // See peerSyncScreenActive's own doc for the identity-blanking half of what this drives.
    // Also feeds recomputeLowLatencyAdvertising/recomputeSuppression below (the other two
    // halves). Mirrors observeSameGroupPeerNearby's shape — collected rather than read once,
    // since a mode screen can open/exit any number of times for the whole duration this
    // long-running service is up.
    private fun observePeerSyncScreenActive() {
        serviceScope.launch {
            container.peerSyncEngine.screenActive.collect { active ->
                if (active != peerSyncScreenActive) {
                    Log.i(TAG, "Peer-sync screen active observed: $active (was $peerSyncScreenActive)")
                    peerSyncScreenActive = active
                    refreshAdvertisedIdentity()
                }
                recomputeLowLatencyAdvertising()
                recomputeSuppression()
            }
        }
    }

    // Confirmed live as a real bug, twice over: suppression used to key purely off
    // sameGroupPeerNearby, whose whole point (see AdvertisingRefreshCoalescer's own doc) is
    // protecting a device's BLE address from churning while startPullLoop's own fast, repeated
    // GATT connect to a CONFIRMED partner depends on reaching the same target. First bug: once
    // this device goes inactive (Stop/Home/Back), there's no connect left to protect, and a
    // same-group peer is almost always still nearby in the field (several phones at one pen), so
    // the "go blank my now-stale identity" refresh observePeerSyncScreenActive asks for was
    // getting suppressed indefinitely — a phone sitting on Mode Picker for 6+ minutes after Stop,
    // still broadcasting its pre-stop race/location identity the whole time. Second bug (gating
    // on peerSyncScreenActive alone didn't yet fix this one): with pickHint added to the
    // broadcast (see its own doc — pairing-discovery no longer needs a GATT connect at all, only
    // the post-pairing sync still does), sameGroupPeerNearby and peerSyncScreenActive are BOTH
    // already true the instant two phones first auto-pick each other — exactly suppressing the
    // very refresh needed to broadcast that first pick. Gating on isPaired too means suppression
    // only ever actually kicks in once there is a real connect to protect, letting every pick
    // change broadcast immediately during the brief Undecided negotiation.
    private fun recomputeSuppression() {
        container.bleSubprocessConnection.setAdvertisingSuppressed(sameGroupPeerNearby && peerSyncScreenActive && isPaired)
    }

    // The last ownPick value this device has actually sent an IdentityChanged for — see
    // observeOwnPickAndConfirmedPartner's own doc for why this is tracked explicitly rather than
    // just reacting to every ownPick emission as a "changed" signal.
    @Volatile
    private var lastSeenOwnPick: Long? = null

    // Confirmed live as a real, repeatable bug: observing PeerSyncEngine.ownPick and
    // PeerSyncEngine.confirmedPartnerId as two SEPARATE collect loops (as this used to be split)
    // raced against each other whenever a pick is confirmed Paired — both values change in the
    // very same PeerSyncEngine detection tick, but two independently-scheduled coroutines give no
    // guarantee which one's own collect{} body runs first. When isPaired's own SuppressionChanged
    // happened to land in the actor loop's queue before ownPick's own IdentityChanged for that
    // exact same transition, the broadcast froze showing the pre-pick pickHint (0 — "no pick")
    // forever: once suppressed, AdvertisingRefreshCoalescer.nextCheckDelayMillis never fires
    // again regardless of how long something's been pending, and nothing else was ever going to
    // flip isPaired back to false to release it. The OTHER side's scanner then sees this device's
    // own broadcast perpetually reporting no pick, so it can never confirm mutual pairing either
    // — confirmed live: one side reached Paired and stayed there, the other sat at Undecided for
    // 18+ minutes straight despite its own scanner correctly detecting the first side the whole
    // time (ble-connection-log.txt's own "pairing outcome changed" trace on each side, compared
    // side by side, is what actually caught this). Combining both into ONE collector fixes it
    // structurally rather than patching around the race: both values arrive together in the same
    // tuple, so sending IdentityChanged (if ownPick actually changed since last time) before
    // recomputeSuppression is now guaranteed in program order, not a race between two schedulers.
    private fun observeOwnPickAndConfirmedPartner() {
        serviceScope.launch {
            container.peerSyncEngine.ownPick.combine(container.peerSyncEngine.confirmedPartnerId) { ownPick, confirmedPartnerId ->
                ownPick to confirmedPartnerId
            }.collect { (ownPick, confirmedPartnerId) ->
                if (ownPick != lastSeenOwnPick) {
                    lastSeenOwnPick = ownPick
                    refreshAdvertisedIdentity()
                }
                isPaired = confirmedPartnerId != null
                recomputeSuppression()
            }
        }
    }

    // See lowLatencyAdvertising's own doc for why both inputs (not just sameGroupPeerNearby)
    // drive it. Sends IdentityChanged itself (lowLatencyAdvertising affects the next
    // startAdvertisingAttempt's AdvertiseSettings) — separate from observePeerSyncScreenActive's
    // own IdentityChanged send above, which is for the identity-blanking change, not this.
    private fun recomputeLowLatencyAdvertising() {
        val wantsLowLatency = sameGroupPeerNearby || peerSyncScreenActive
        if (wantsLowLatency != lowLatencyAdvertising) {
            Log.i(TAG, "Low-latency advertising: $wantsLowLatency (was $lowLatencyAdvertising)")
            lowLatencyAdvertising = wantsLowLatency
            refreshAdvertisedIdentity()
        }
    }

    // Same "keep it live for this service's whole lifetime" reasoning as observeDeviceName —
    // a fresh BLE pull landing in this device's pulled_records inbox must be reflected in the
    // very next DeviceInfo read a neighbour performs, not just the next time this long-running
    // service happens to restart.
    //
    // sourceSummaries is a Room @Query Flow — it can re-emit on a write to the underlying table
    // that doesn't actually change *this* result set (e.g. an unrelated column write elsewhere),
    // not just on a genuine content change. The `summaries != relayManifest` guard is what keeps
    // relayManifestVersion (see its own doc) — and recentResponses's own invalidation — tied to
    // real changes only, rather than bumping on every such spurious re-emission.
    private fun observeRelayManifest() {
        serviceScope.launch {
            container.muleRepository.sourceSummaries.collect { summaries ->
                if (summaries != relayManifest) {
                    relayManifest = summaries
                    relayManifestVersion++
                    recentResponses = emptyMap()
                }
            }
        }
    }

    // See selfTombstones' own doc. Bumps relayManifestVersion like observeRelayManifest, so a
    // puller re-fetches the manifest rather than reusing its cached copy.
    private fun observeSelfTombstones() {
        serviceScope.launch {
            container.raceRepository.observePendingDeleteRaces().collect { races ->
                if (races != selfTombstones) {
                    selfTombstones = races
                    relayManifestVersion++
                    recentResponses = emptyMap()
                }
            }
        }
    }

    private fun selfTombstoneFor(originDeviceId: String?, originRaceLabel: String?): RaceEntity? =
        if (originDeviceId != null && originDeviceId == deviceId) selfTombstones.firstOrNull { it.label == originRaceLabel } else null

    // See raceStaleAfterDays' own doc.
    private fun observeRaceStaleAfterDays() {
        serviceScope.launch {
            container.settingsRepository.raceStaleAfterDays.collect { days -> raceStaleAfterDays = days }
        }
    }

    // relayManifest only refreshes on a genuine change to the underlying pulled_records table
    // (see observeRelayManifest's own `!=` guard) — but staleness is purely a function of
    // elapsed wall-clock time, unrelated to any write happening, so it can't be baked into that
    // field once and left; it has to be recomputed fresh on every actual use (a DEVICE_INFO read
    // or a relay-manifest fetch) instead. See isRaceStale's own doc for the shared cutoff rule.
    private fun freshRelayManifest(): List<PulledSourceSummary> =
        relayManifest.filterNot { isRaceStale(it.lastPulledAtMillis, raceStaleAfterDays) }

    // Surfaces BluetoothStateRepository.advertisingWarning (see its own doc) in the ongoing
    // foreground notification too, not just MuleModeScreen — this service, and the
    // wedged-advertising failure it exists to report, both keep running whether or not the
    // operator has that screen open at the time.
    private fun observeAdvertisingWarning() {
        serviceScope.launch {
            container.bluetoothStateRepository.advertisingWarning.collect { warning ->
                updateNotification(warning)
            }
        }
    }

    // Advertising (and the GATT server backing it) used to start once, at service creation,
    // gated on a one-shot Bluetooth-enabled check — meaning a device that had Bluetooth off
    // at that exact moment (or toggled it off and back on at any later point) would silently
    // never advertise itself again for the rest of the process's life, with no way to
    // recover short of killing the whole app. This instead re-checks periodically and
    // (re)establishes the server/advertiser fresh on every transition from disabled to
    // enabled, so every device stays discoverable whenever Bluetooth genuinely is available
    // — in every mode (Time/Bibs/CP/Mule), matching the same requirement the scanning side
    // already got (see BluetoothStateRepository / MuleModeViewModel's own retry loop).
    private fun startAdvertisingRetryLoop() {
        serviceScope.launch {
            // Advertising must wait for deviceName to actually resolve first — attempting it
            // immediately would race the DataStore read and could advertise a blank name for
            // the brief window before it completes. getOrCreateDeviceName() always ends up
            // with a real generated name, so this is purely an ordering fix, not a "wait
            // indefinitely" concern.
            deviceId = container.settingsRepository.getOrCreateDeviceId()
            deviceName = container.settingsRepository.getOrCreateDeviceName()
            var wasActive = false
            while (isActive) {
                // bluetoothOff is an explicit operator choice to stop being discoverable/servable
                // at all, distinct from the radio itself being off — unlike a disabled radio
                // (which kills advertising/the GATT server at the OS level on its own), turning
                // it off in-app leaves the system radio on, so this loop has to tear both down
                // itself rather than just skipping the (re)start below.
                val bluetoothOff = container.settingsRepository.bluetoothOff.first()
                // Used to also require an active race (or unsynced history left over from one)
                // before advertising at all — but that left a phone with no race set up
                // completely invisible over BLE, including to a Mule, which is exactly the
                // device that needs to *find* this phone to hand it the web app's currently
                // announced race (see AnnouncedRaceRepository / the ANNOUNCED_RACES BLE write in
                // MuleSyncEngine.deliverAnnouncedRacesIfAny). A phone must stay discoverable
                // purely on "radio enabled, not explicitly turned off in-app" — race state only
                // affects WHAT identity it advertises (see ServingState/buildScanResponseData),
                // never WHETHER it advertises.
                val shouldBeActive = !bluetoothOff && container.bluetoothStateRepository.isEnabled()
                // This loop is now a pure policy producer — it decides WHETHER the GATT
                // server/advertiser should be up, but never touches either directly; see
                // startTxActorLoop's own doc for why every actual touch funnels through there
                // instead now. freshActivation (handleEnsureUp's own param) mirrors what this
                // branch used to decide inline: any earlier server/advertiser reference is
                // stale once the radio's cycled, so it must be torn down before rebuilding
                // fresh rather than trusted as still good — but that decision now happens
                // inside the actor itself, which is the only thing left reading gattServer/
                // isAdvertising, so it can do so without racing a producer-side read of the
                // same fields.
                if (shouldBeActive) {
                    // Belt-and-braces alongside the call-site ordering above (deviceName is
                    // resolved before this loop starts) — a nameless device has nothing
                    // meaningful to identify itself with in the nearby-devices list (see
                    // MuleModeScreen), so it shouldn't be discoverable at all until it has one.
                    // This guard used to live inside BleHardwareService's own
                    // startGattServerAndAdvertising (back when it was
                    // PeripheralSyncService.startGattServerAndAdvertising) — it has to live here
                    // now instead, since deviceName is business state the subprocess must never
                    // have.
                    if (deviceName.isNotBlank()) {
                        sendAdvertisedIdentity { primary, scanResponse ->
                            container.bleSubprocessConnection.ensureGattServerAndAdvertisingUp(
                                freshActivation = !wasActive,
                                lowLatency = lowLatencyAdvertising,
                                primary = primary,
                                scanResponse = scanResponse,
                            )
                        }
                    }
                } else if (wasActive) {
                    container.bleSubprocessConnection.tearDownGattServerAndAdvertising()
                }
                wasActive = shouldBeActive
                delay(BLUETOOTH_RECHECK_INTERVAL)
            }
        }
    }

    // Cheap to call unconditionally on every servingState/mode/muleSyncEnabled/
    // lowLatencyAdvertising/peerSyncScreenActive/ownPick change — BleHardwareService's own
    // startPeripheralActorLoop (see its doc) is what coalesces a burst of these into one actual
    // radio refresh now, exactly like PeripheralSyncService's own former txChannel/
    // AdvertisingRefreshCoalescer pairing did before that whole mechanism moved there with
    // gattServer/advertiser themselves.
    private fun refreshAdvertisedIdentity() {
        sendAdvertisedIdentity { primary, scanResponse ->
            container.bleSubprocessConnection.updateAdvertisedIdentity(primary, scanResponse)
        }
    }

    // Serializes "read the current state into a payload" with "hand that payload to the BLE
    // process". Every refresh trigger (screen active, own pick, low latency, line number, the
    // 3s retry loop) runs on serviceScope's Dispatchers.IO threads, so without this a trigger
    // that read the state EARLY can be delayed and reach the BLE process AFTER a trigger that read
    // it later, leaving the older payload as the one that goes on air. Seen live (16:06:09 and
    // 15:38:08 on mighty-bunting, 9-14 ms apart): the screen-active refresh read "no pick", the
    // own-pick refresh built the right payload, then the screen-active one landed last — the
    // stale "no pick" was flushed to the radio, pairing suppression engaged straight after, and
    // the partner saw hint=0 for as long as the pair lasted. Held across both steps, the last
    // payload sent is always the last one built, and every state change triggers its own build,
    // so the last build always reflects the latest state.
    private val advertisedIdentityLock = Any()

    private fun sendAdvertisedIdentity(send: (primary: AdvertiseData, scanResponse: AdvertiseData?) -> Unit) {
        synchronized(advertisedIdentityLock) {
            send(buildPrimaryAdvertiseData(), buildScanResponseData())
        }
    }

    /** Catches a failure mode [startAdvertisingRetryLoop]/[handleEnsureUp] above can't: a silent
     *  HCI/firmware-level BLE wedge, where no exception or failure callback ever fires, so
     *  [isAdvertising] just stays `true` forever and that loop's own `!isAdvertising` branch
     *  never triggers. NOT what actually caused the "Left the pen?" false-alarm incident this was
     *  first written in response to (mighty-bunting/zingy-brook) — `dumpsys bluetooth_manager`'s
     *  stale "last GATT activity" timestamp on both phones looked like this at first, but turned
     *  out to be consistent with GATT connects/pulls genuinely having stopped while the shared
     *  *scan* itself (no GATT involved) stayed alive the whole time — see
     *  [mobile.racemaster.ui.countmode.CountModeViewModel.collectAdvertisements]'s own doc for
     *  that incident's real root cause, a Count-Mode-specific bug with nothing to do with the
     *  radio. This watchdog is kept anyway as a safety net for the genuinely different, already
     *  separately-documented incident TODO.md records (an advertiser gone fully dark, recovered
     *  only by a force-stop + relaunch) — a real scenario this file's own retry/warning paths
     *  still can't catch, [BluetoothStateRepository.advertisingWarning] included, since that one
     *  only reacts to an explicit OS failure callback, which a true silent wedge never fires.
     *
     *  **Increment 4 (automatic self-destruct + rebind):** this used to only flag a warning for
     *  an operator to confirm a whole-app restart (the now-removed
     *  `BluetoothStateRepository.bleWedgedWarning`/`BleWedgedWarningDialog`). It now acts
     *  directly instead — see
     *  [mobile.racemaster.data.ble.BleSubprocessConnection.selfDestructSubprocess]/
     *  [mobile.racemaster.data.ble.BleHardwareService.selfDestruct]'s own docs for why a kill
     *  reaches the `:ble` subprocess even while it's otherwise wedged, and
     *  [mobile.racemaster.data.ble.BleSubprocessConnection.handleSubprocessDeath]'s own doc for
     *  the rebind that follows — no operator confirmation needed, since this only ever affects
     *  the isolated subprocess, never the rest of the app. Two independent trigger conditions,
     *  either sufficient alone:
     *  1. The original check: both [BluetoothStateRepository.lastScanResultAtMillis] and
     *     [BluetoothStateRepository.lastPolledAtMillis] quiet for [BLE_WEDGE_THRESHOLD] — kept
     *     for the "advertiser gone fully dark" scenario this watchdog was first written for (see
     *     above).
     *  2. [BluetoothStateRepository.connectWedgeStreak] past [CONNECT_WEDGE_STREAK_THRESHOLD] —
     *     added after a live field incident (device "zingy-brook", 2026-12-04) condition 1 would
     *     never have caught: a central-connect semaphore stuck inside `BleHardwareService` left
     *     every `connect()` attempt timing out at exactly `CONNECT_TIMEOUT` (10s) for 17+
     *     minutes straight, against dozens of different peer addresses, while this phone's own
     *     scan kept finding fresh advertisements the entire time — `lastScanResultAtMillis`
     *     never went stale, so condition 1 alone would have left this phone wedged indefinitely.
     *     Manually confirmed in the field that killing just the `:ble` subprocess clears it
     *     (connects resumed succeeding within seconds of the subprocess rebinding) — this is that
     *     same recovery, automated.
     *
     *  Gated on the same `shouldBeActive` policy [startAdvertisingRetryLoop] itself computes
     *  (radio enabled, in-app Bluetooth not turned off) so a device that's deliberately gone
     *  fully quiet is never flagged. [BluetoothStateRepository.resetConnectWedgeStreak] is called
     *  right after acting, so the fresh subprocess starts its own streak from zero instead of the
     *  very next tick immediately re-triggering before it's had a chance to prove itself. */
    private fun startBleWedgeWatchdogLoop() {
        serviceScope.launch {
            while (isActive) {
                delay(BLE_WEDGE_CHECK_INTERVAL)
                val bluetoothOff = container.settingsRepository.bluetoothOff.first()
                val shouldBeActive = !bluetoothOff && container.bluetoothStateRepository.isEnabled()
                if (!shouldBeActive) continue
                val now = System.currentTimeMillis()
                val lastScanResultAtMillis = container.bluetoothStateRepository.lastScanResultAtMillis.value ?: serviceStartedAtMillis
                val lastTransactionAtMillis = container.bluetoothStateRepository.lastPolledAtMillis.value ?: serviceStartedAtMillis
                val lastActivityAtMillis = maxOf(lastScanResultAtMillis, lastTransactionAtMillis)
                val scanStaleSeconds = (now - lastActivityAtMillis) / 1000
                val scanWedged = now - lastActivityAtMillis >= BLE_WEDGE_THRESHOLD.inWholeMilliseconds
                val connectStreak = container.bluetoothStateRepository.connectWedgeStreak.value
                val scanSilentMillis = now - lastScanResultAtMillis
                val connectWedged = shouldSelfDestructForConnectFailures(connectStreak, scanSilentMillis)
                if (!scanWedged && !connectWedged) continue
                // .warn, not .log — unlike the heuristic-only version this replaces, this now
                // triggers a real action (a subprocess kill), so it's worth having on record
                // regardless of whether Setup Options' logging toggle happens to be on; see
                // BleConnectionLog.warn's own doc.
                container.bleConnectionLog.warn(
                    "watchdog",
                    if (connectWedged) {
                        "connect() failed $connectStreak times in a row with no success (no scan result for ${scanSilentMillis / 1000}s) — " +
                            "self-destructing :ble subprocess"
                    } else {
                        "no scan/BT activity for ${scanStaleSeconds}s — self-destructing :ble subprocess"
                    },
                )
                container.bleSubprocessConnection.selfDestructSubprocess()
                container.bluetoothStateRepository.resetConnectWedgeStreak()
                container.bluetoothStateRepository.recordBleAutoRecovery()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    // A foreground service otherwise keeps running (and advertising) even after the user
    // swipes the app away from Recents — by design, that's what lets a Mule keep relaying in
    // the background while the operator is on another screen or the phone's asleep. But once
    // the whole app is genuinely dismissed, this device shouldn't keep showing up as a nearby
    // advertiser to every other phone forever; stopSelf() here tears everything down via the
    // usual onDestroy() path below. android:stopWithTask="true" (see the manifest) is the
    // declarative form of the same intent, but relying on that alone has proven unreliable
    // for foreground services on some OEM Android skins — this is the explicit, always-honored
    // backstop.
    override fun onTaskRemoved(rootIntent: Intent?) {
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        container.bleSubprocessConnection.tearDownGattServerAndAdvertising()
        // The central/scanning side of Mule sync — started alongside this service in
        // onCreate() above, but never itself tied to this service's own lifecycle before; see
        // MuleSyncEngine.stop's own doc for why that let scanning silently outlive this service.
        container.muleSyncEngine.stop()
        container.peerSyncEngine.stop()
        container.beaconScanEngine.stop()
        serviceJob.cancel()
        super.onDestroy()
    }

    private fun observeServingState() {
        serviceScope.launch {
            container.settingsRepository.activeRaceId
                .flatMapLatest { raceId ->
                    if (raceId == null) {
                        flowOf(ServingState())
                    } else {
                        container.raceRepository.observeRace(raceId).map { race ->
                            ServingState(
                                raceId = raceId,
                                raceLabel = race?.label.orEmpty(),
                                lastLineNumber = (race?.nextLineNumber ?: 1) - 1,
                                location = race?.location.orEmpty(),
                            )
                        }
                    }
                }
                .distinctUntilChanged()
                .collect {
                    servingState = it
                    recentResponses = emptyMap()
                    // A stored progress payload for a race that's no longer active must never
                    // leak into DeviceInfo.progressGeneratedAt/a puller for whatever race
                    // replaces it — see ProgressRepository.clearIfRaceChanged's own doc.
                    container.progressRepository.clearIfRaceChanged(it.raceId)
                    refreshAdvertisedIdentity()
                }
        }
    }

    // Feeds DeviceInfo.lastCountStatusLineNumber — see that field's own doc, and
    // cachedLastCountStatusLineNumber's own doc for why this has to be a reactively-maintained
    // cache rather than a direct suspend call from onCharacteristicReadRequest. Re-derives from
    // observeStatusEvents (CountModeRepository's own current-segment, Ping/etc.-filtered view)
    // rather than duplicating its filtering here, then narrows further to just the three actions
    // a Count Mode peer-sync pull actually merges — see countRelevantRows's own doc in
    // CountModeRepository for why even observeStatusEvents' own filtering isn't narrow enough on
    // its own (it still leaves non-count rows like LOCATION in place for its other callers).
    private fun observeCountStatusLineNumber() {
        serviceScope.launch {
            container.settingsRepository.activeRaceId
                .flatMapLatest { raceId ->
                    if (raceId == null) {
                        flowOf(0L)
                    } else {
                        container.countModeRepository.observeStatusEvents(raceId).map { rows ->
                            rows.filter {
                                it.action == HistoryAction.COUNT_SEEN || it.action == HistoryAction.COUNT_EJECTED || it.action == HistoryAction.COUNT_UNEJECTED
                            }.maxOfOrNull { it.lineNumber } ?: 0L
                        }
                    }
                }
                .distinctUntilChanged()
                .collect { cachedLastCountStatusLineNumber = it }
        }
    }

    // Own packet from the primary advertisement (which stays bare — just the service UUID, as
    // before) so a scanner can read this device's name + lastLineNumber without ever
    // connecting (see MuleGattProfile.encodeAdvertisedIdentity / MuleSyncEngine's
    // shouldConnect gate, which is the entire point of carrying this at all).
    @Volatile
    private var advertisingAttempt = 0

    // Collects BleHardwareService's own advertising-lifecycle outcomes — the cross-process
    // replacement for what used to be inline logging/bookkeeping inside this class's former
    // startAdvertisingAttempt/advertiseCallback/advertisingSetCallback, now that the actual
    // startAdvertising/startAdvertisingSet calls happen in that other process. See
    // AdvertisingEvent's own doc for each variant's meaning.
    private fun observeAdvertisingEvents() {
        serviceScope.launch {
            container.bleSubprocessConnection.advertisingEvents.collect { event ->
                when (event) {
                    is AdvertisingEvent.Success -> {
                        container.bleConnectionLog.log("advertise", if (event.identityUpdate) "identity updated in place" else "started")
                        container.bluetoothStateRepository.recordAdvertisingSuccess()
                    }
                    is AdvertisingEvent.Failure -> {
                        // A single startAdvertising()/startAdvertisingSet() call fails atomically
                        // for both packets it's given — so if the scan-response payload ever
                        // pushes the combined advertisement over what this chipset's controller
                        // can accept, this retries with a smaller payload rather than this device
                        // going dark entirely. Byte-budget math (see
                        // MuleGattProfile.ADVERTISED_NAME_MAX_BYTES) says this should never
                        // legitimately trigger — this is defense-in-depth, not an expected path.
                        if (event.reason == BleSubprocessConnection.ADVERTISE_FAILED_DATA_TOO_LARGE_REASON &&
                            advertisingAttempt < MAX_SCAN_RESPONSE_ATTEMPTS
                        ) {
                            advertisingAttempt++
                            sendAdvertisedIdentity { primary, scanResponse ->
                                container.bleSubprocessConnection.ensureGattServerAndAdvertisingUp(
                                    freshActivation = false,
                                    lowLatency = lowLatencyAdvertising,
                                    primary = primary,
                                    scanResponse = scanResponse,
                                )
                            }
                            return@collect
                        }
                        container.bleConnectionLog.warn("advertise", "start failed: ${event.reason}")
                        container.bluetoothStateRepository.recordAdvertisingFailure()
                    }
                    is AdvertisingEvent.ServiceAddProblem -> {
                        if (event.status == SERVICE_ADD_TIMED_OUT_STATUS) {
                            Log.w(TAG, "addService() never confirmed via onServiceAdded — advertising anyway")
                        } else {
                            Log.w(TAG, "addService() failed with status=${event.status}")
                        }
                    }
                }
            }
        }
    }

    // MULE_MODE_MARKER_SERVICE_UUID rides in the primary packet (not the scan response),
    // alongside SERVICE_UUID — see its own doc for why service-UUID filtering, not
    // manufacturer data, is what the web app's picker actually relies on now, and why this
    // fits the legacy 31-byte primary-advertisement budget (SERVICE_UUID alone already costs
    // 18 of those; a short-form 16-bit UUID costs only 4 more). Shared by both
    // startLegacyAdvertisingAttempt/startAdvertisingSetAttempt and doRefreshAdvertisedIdentity's
    // own in-place update, so all three can never drift apart on what's actually broadcast.
    private fun buildPrimaryAdvertiseData(): AdvertiseData {
        val advertisedInMule = muleSyncEnabled
        val builder = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(ParcelUuid(MuleGattProfile.SERVICE_UUID))
        if (advertisedInMule) {
            builder.addServiceUuid(ParcelUuid(MuleGattProfile.MULE_MODE_MARKER_SERVICE_UUID))
        }
        Log.i(
            TAG,
            "Primary advertisement service UUIDs: SERVICE_UUID" +
                (if (advertisedInMule) " + MULE_MODE_MARKER_SERVICE_UUID" else "") +
                " (mode=$currentMode, muleSyncEnabled=$muleSyncEnabled)",
        )
        return builder.build()
    }

    // attempt 0: name + lastLineNumber. attempt 1 (only reached after a DATA_TOO_LARGE retry):
    // lastLineNumber only, name dropped. attempt >= 2: no scan response at all — identical to
    // this app's advertisement before this change, guaranteeing the worst case is never worse
    // than what already shipped.
    // Guarded by advertisedIdentityLock (buildScanResponseData only runs inside sendAdvertisedIdentity).
    private var lastLoggedPayloadHex: String? = null

    private fun buildScanResponseData(): AdvertiseData? {
        if (advertisingAttempt >= MAX_SCAN_RESPONSE_ATTEMPTS) {
            Log.i(TAG, "Scan response: attempt $advertisingAttempt >= $MAX_SCAN_RESPONSE_ATTEMPTS — advertising with NO scan response (mode=$currentMode won't be visible to the web picker's filter)")
            return null
        }
        val name = if (advertisingAttempt == 0) deviceName else ""
        // peerSyncScreenActive false: no mode screen is actually driving this device's own
        // peer-sync participation right now (PeerSyncEngine.setActive(false) — e.g. the operator
        // left via Home/Back, leaving the race's mode itself untouched/resumable). Blanking
        // raceLabel/location here (NOT currentMode/lastLineNumber, which other consumers of this
        // same advertisement — e.g. the web app's own mode-filtered device picker — still need
        // unconditionally) makes encodeAdvertisedIdentity emit groupRaceId=0, which
        // PeerGroupDetector.groupKeyOf/sameGroupPeerKeys already treat as "no real group, never
        // matched" (an existing, already-safe convention — see that function's own doc) — so
        // every OTHER nearby device's own peer-sync scan simply stops matching this device at
        // all, exactly like PeerSyncEngine.setActive(false) already stopped this device's own
        // auto-pick from matching anyone. No new wire field/ADVERTISING_FORMAT_VERSION bump
        // needed.
        val raceLabel = if (peerSyncScreenActive) servingState.raceLabel else ""
        val location = if (peerSyncScreenActive) servingState.location else ""
        val payload = MuleGattProfile.encodeAdvertisedIdentity(
            servingState.lastLineNumber, deviceId, name, currentMode,
            raceLabel = raceLabel, location = location,
            ownPickedShortDeviceId = container.peerSyncEngine.ownPickedPeerId,
        )
        // Hex dump of what goes on air, so it can be compared byte-for-byte against mule-ble.js's
        // own "expected prefix" log and chrome://bluetooth-internals' raw advertisement view — and,
        // for the two bytes before the name length (the pick hint), what a partner will see. Behind
        // the Bluetooth logging toggle like every other BLE trace.
        // Only when it changes: the retry loop rebuilds this every few seconds.
        val payloadHex = payload.joinToString(" ") { "%02x".format(it) }
        if (payloadHex != lastLoggedPayloadHex) {
            lastLoggedPayloadHex = payloadHex
            container.bleConnectionLog.log(
                "advertise",
                "scan response payload (attempt $advertisingAttempt, mode=$currentMode, lastLineNumber=${servingState.lastLineNumber}, name=\"$name\"): $payloadHex",
            )
        }
        return AdvertiseData.Builder()
            .addManufacturerData(MuleGattProfile.ADVERTISING_MANUFACTURER_ID, payload)
            .build()
    }

    // --- GATT server business dispatch -------------------------------------------------
    // The former gattServerCallback object is gone — gattServer itself now lives in
    // BleHardwareService (see that class's own doc), which relays every raw read/write request
    // here via container.bleSubprocessConnection's event flows, with zero business
    // interpretation on its side. Every handleWrite/onCharacteristicReadRequest branch below is
    // otherwise unchanged from before the move: same business logic, same container.* calls,
    // same deferred-response timing for ACK/PEER_HELLO — only `device: BluetoothDevice` became
    // `address: String` and `gattServer?.sendResponse(device, ...)` became
    // `container.bleSubprocessConnection.sendGattResponse(address, ...)`.

    private fun observeGattReadRequests() {
        serviceScope.launch {
            container.bleSubprocessConnection.gattReadRequestEvents.collect { event ->
                onCharacteristicReadRequest(event.address, event.attRequestId, event.offset, event.characteristicUuid.uuid)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun onCharacteristicReadRequest(address: String, requestId: Int, offset: Int, characteristicUuid: UUID) {
        val bleSubprocessConnection = container.bleSubprocessConnection
        if (characteristicUuid == MuleGattProfile.PEER_SINCE_CHARACTERISTIC_UUID) {
            val bytes = json.encodeToString(peerSinceByAddress[address] ?: PeerSince(0, 0)).toByteArray(Charsets.UTF_8)
            if (offset > bytes.size) {
                bleSubprocessConnection.sendGattResponse(address, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
            } else {
                bleSubprocessConnection.sendGattResponse(address, requestId, BluetoothGatt.GATT_SUCCESS, offset, bytes.copyOfRange(offset, bytes.size))
            }
            return
        }
        if (characteristicUuid == MuleGattProfile.PEER_PUSH_STATUS_CHARACTERISTIC_UUID) {
            val total = peerPushTotalChunksByAddress[address]
            val received = peerPushChunksByAddress[address]?.keys ?: emptySet()
            val missing = if (total == null) emptyList() else MuleGattProfile.missingPeerChunkSeqs(total, received)
            val bytes = json.encodeToString(PeerPushStatus(missing)).toByteArray(Charsets.UTF_8)
            if (offset > bytes.size) {
                bleSubprocessConnection.sendGattResponse(address, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
            } else {
                bleSubprocessConnection.sendGattResponse(address, requestId, BluetoothGatt.GATT_SUCCESS, offset, bytes.copyOfRange(offset, bytes.size))
            }
            return
        }
        if (characteristicUuid != MuleGattProfile.DEVICE_INFO_CHARACTERISTIC_UUID) {
            bleSubprocessConnection.sendGattResponse(address, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
            return
        }
        // isSink=false — exactly the same "only bumps lastWebAppSeenAtMillis if this
        // address was already identified as the web app's own" no-op-for-an-ordinary-Mule
        // behavior recordWebAppSeen's own doc already describes for a phone-to-phone
        // CONTROL write. Needed here too: mule-ble.js's pullFromConnectedPhone always reads
        // DeviceInfo on every poll, but deliberately skips the CONTROL write entirely
        // (isSink:true never sent) once this device has both no race of its own and nothing
        // left to relay — the exact state a Mule is in right after its held history is
        // cleared. Without this, "web app last seen" freezes there forever even while the
        // web app keeps successfully reading this device fine every few seconds — confirmed
        // live in the field as a real, currently-connected browser session whose reads kept
        // succeeding the whole time this stayed stuck on "never".
        container.bluetoothStateRepository.recordWebAppSeen(address, isSink = false)
        // Unconditional, unlike recordWebAppSeen above — every central (an ordinary Mule
        // phone or the web app alike) always reads DEVICE_INFO on every poll tick, so this
        // is the one hook point that lets a leaf device (which otherwise never sees who's
        // connecting to it) show its own operator a plain "last polled" timestamp. See
        // BluetoothStateRepository.lastPolledAtMillis's own doc.
        container.bluetoothStateRepository.recordPolled()
        val snapshot = deviceInfoSnapshots[address]
        val bytes = if (offset == 0 || snapshot == null) {
            val info = DeviceInfo(
                deviceId = deviceId,
                raceLabel = servingState.raceLabel,
                lastLineNumber = servingState.lastLineNumber,
                deviceName = deviceName,
                relayCount = freshRelayManifest().size + selfTombstones.size,
                relayManifestVersion = relayManifestVersion,
                progressGeneratedAt = container.progressRepository.generatedAtFor(servingState.raceId),
                lastCountStatusLineNumber = cachedLastCountStatusLineNumber,
                peerPickedShortDeviceId = container.peerSyncEngine.ownPickedPeerId ?: 0,
            )
            json.encodeToString(info).toByteArray(Charsets.UTF_8).also { fresh ->
                deviceInfoSnapshots[address] = fresh
                val singleRead = singleReadLimit(deviceMtus[address])
                if (fresh.size > singleRead) {
                    Log.w(TAG, "DeviceInfo is ${fresh.size} bytes but $address's MTU carries only $singleRead per read — it will be read in pieces")
                }
            }
        } else {
            snapshot
        }
        if (offset > bytes.size) {
            bleSubprocessConnection.sendGattResponse(address, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
            return
        }
        bleSubprocessConnection.sendGattResponse(address, requestId, BluetoothGatt.GATT_SUCCESS, offset, bytes.copyOfRange(offset, bytes.size))
    }

    // Every onGattWriteRequest event already carries a fully-reassembled value (prepared/long
    // writes are reassembled inside BleHardwareService itself before relaying — see that
    // class's own onExecuteWrite doc), so there's no preparedWrite branch left here at all;
    // this collector goes straight to handleWrite, unlike the former direct
    // BluetoothGattServerCallback override which had to branch on preparedWrite first.
    private fun observeGattWriteRequests() {
        serviceScope.launch {
            container.bleSubprocessConnection.gattWriteRequestEvents.collect { event ->
                handleWrite(event.address, event.attRequestId, event.characteristicUuid.uuid, event.responseNeeded, event.value)
            }
        }
    }

    private fun observeConnectionStateChanges() {
        serviceScope.launch {
            container.bleSubprocessConnection.connectionStateChangeEvents.collect { event ->
                if (event.connected) {
                    container.bleConnectionLog.log("gatt-server", "inbound connect: address=${event.address} status=${event.status}")
                    return@collect
                }
                if (event.status != BluetoothGatt.GATT_SUCCESS) {
                    container.bleConnectionLog.warn("gatt-server", "inbound disconnect with error: address=${event.address} status=${event.status}")
                } else {
                    container.bleConnectionLog.log("gatt-server", "inbound disconnect: address=${event.address}")
                }
                deviceMtus.remove(event.address)
                deviceInfoSnapshots.remove(event.address)
                // Same backstop for a progress delivery that never sent its terminator before
                // dropping.
                pendingProgressBytes.remove(event.address)
                // Peer-sync's own per-connection state — see each map's own doc.
                peerHelloByAddress.remove(event.address)
                peerSinceByAddress.remove(event.address)
                lastSentPeerPullChunks.remove(event.address)
                peerPushChunksByAddress.remove(event.address)
                peerPushTotalChunksByAddress.remove(event.address)
            }
        }
    }

    private fun observeMtuChanges() {
        serviceScope.launch {
            container.bleSubprocessConnection.mtuChangeEvents.collect { event -> deviceMtus[event.address] = event.mtu }
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleWrite(address: String, requestId: Int, characteristicUuid: UUID, responseNeeded: Boolean, value: ByteArray) {
        val bleSubprocessConnection = container.bleSubprocessConnection
        when (characteristicUuid) {
            MuleGattProfile.CONTROL_CHARACTERISTIC_UUID -> {
                val request = runCatching { json.decodeFromString<PullRequest>(String(value, Charsets.UTF_8)) }.getOrNull()
                // Every CONTROL write's address/isSink/decode outcome: tells a write that never reaches
                // here at all apart from one that reaches here but decodes wrong (first used chasing a
                // "web app last seen" that stayed stuck while the web app was still polling).
                container.bleConnectionLog.log("gatt-server", "CONTROL write: address=$address isSink=${request?.isSink} decodedOk=${request != null} rawLen=${value.size}")
                // request?.isSink defaults to false on a decode failure — a no-op unless
                // this address was already identified as the web app's own by an earlier
                // call (see recordWebAppSeen's own doc), same as an ordinary phone-to-phone
                // Mule's request (isSink always false) is treated.
                container.bluetoothStateRepository.recordWebAppSeen(address, request?.isSink == true)
                if (request != null) {
                    val originDeviceId = request.originDeviceId
                    serviceScope.launch {
                        // A genuine sink's own sinceLineNumber is proof it already has
                        // everything below it, even if this device's own ack-bookkeeping
                        // never heard back — see backfillSinkAck's own doc. Run ahead of
                        // the data response below (not raced against it) so a browser that
                        // reconnected after silently missing an earlier ack gets its
                        // "Synced to" state caught up before this same tick's new delta
                        // arrives, not one tick later. Its own runCatching, separate from
                        // the data-response one below — a failure here must never cost the
                        // puller its actual data response.
                        if (request.isSink && !request.requestRelayManifest) {
                            runCatching { backfillSinkAck(originDeviceId, request.originRaceLabel, request.sinceLineNumber) }
                                .onFailure { Log.e(TAG, "backfillSinkAck failed for $address", it) }
                        }
                        // try/catch + timeout, not a bare call — the CONTROL write's own
                        // GATT response is sent unconditionally below regardless of what
                        // happens here, so the puller has no idea whether a data response
                        // is even coming; if compute() (real DB work, contended under a
                        // busy multi-phone mesh) hangs or throws, this device just silently
                        // never sends anything and the puller sits waiting on DATA
                        // notifications that never start. On failure, still send a
                        // terminating empty response rather than leaving the puller
                        // hanging — cheap, and safe: it just sees "nothing new" and retries
                        // on its own next cycle.
                        runCatching {
                            withTimeout(RESPOND_WITH_CACHE_TIMEOUT) {
                                respondWithCache(address, request.requestKey) {
                                    when {
                                        request.requestRelayManifest -> computeRelayManifestPayload()
                                        originDeviceId == null && request.countStatusOnly ->
                                            computeCountStatusEventsPayload(request.sinceLineNumber, request.maxRecords)
                                        originDeviceId == null -> computeRecordsPayload(request.sinceLineNumber, request.maxRecords)
                                        else -> computeRelayedRecordsPayload(originDeviceId, request.originRaceLabel.orEmpty(), request.sinceLineNumber, request.maxRecords)
                                    }
                                }
                            }
                        }.onFailure {
                            Log.e(TAG, "respondWithCache failed/timed out for $address", it)
                            sendChunked(address, "[]")
                        }
                    }
                }
                if (responseNeeded) {
                    bleSubprocessConnection.sendGattResponse(address, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                }
            }
            MuleGattProfile.ACK_CHARACTERISTIC_UUID -> {
                val ack = runCatching { json.decodeFromString<AckPayload>(String(value, Charsets.UTF_8)) }.getOrNull()
                // Logs the receipt unconditionally, like the CONTROL branch above: a write that never
                // reaches here is distinguishable from one that reaches here but decodes wrong or
                // stalls in markSynced (added for the Sony-Mule investigation, where the central side
                // timed out waiting for this write's response with no visibility from this side).
                val ackReceivedAtMillis = System.currentTimeMillis()
                container.bleConnectionLog.log(
                    "gatt-server",
                    "ACK write: address=$address decodedOk=${ack != null} rawLen=${value.size} " +
                        "ackedOrigins=${ack?.ackedOrigins?.size} sinkConfirmed=${ack?.sinkConfirmedOrigins?.size} isSink=${ack?.isSink}",
                )
                // Recorded synchronously, ahead of markSynced's own (deferred, timeout-guarded)
                // DB work below — an ack write reaching this far already proves this
                // device's own data just reached a genuine sink (see AckPayload.isSink's own
                // doc — currently only ever the racemaster web app's BLE client), regardless
                // of whether markSynced itself later succeeds, times out, or throws.
                if (ack != null && ack.isSink) {
                    container.bluetoothStateRepository.recordWebAppPush(address)
                }
                // Deliberately waits for markSynced to actually finish before sending the
                // GATT write-response, rather than firing the response immediately and
                // processing in the background — the central (MulePullClient.pull) treats a
                // successful write as license to stop re-offering this ack's
                // sinkConfirmedOrigins (see MuleRepository.pullFrom's
                // markConfirmationRelayed). A response sent before markSynced even started
                // left a window where a crash/disconnect right after could silently lose a
                // confirmation the central had already marked told — confirmed as the root
                // cause of unreliable sink-ack delivery in the field. No thread is blocked
                // waiting for this: the response is just sent later, once genuinely true,
                // which is ordinary (and well within spec) for a GATT write-with-response.
                if (ack != null) {
                    serviceScope.launch {
                        // try/finally, not markSynced followed by sendResponse — a puller's
                        // ack write() blocks until this response arrives (that's the whole
                        // point, see the doc above), so if markSynced ever throws (or, with
                        // this timeout, simply hangs — a DB stall, say) and nothing here
                        // still sent a response, that puller is stuck forever with no way to
                        // recover short of the OS tearing down the connection. Confirmed in
                        // the field: a stalled Mule-to-server-app sync that only cleared once
                        // Bluetooth was manually toggled off and on.
                        try {
                            withTimeout(MARK_SYNCED_TIMEOUT) { markSynced(ack) }
                            container.bleConnectionLog.log("gatt-server", "ACK write: markSynced finished for address=$address in ${System.currentTimeMillis() - ackReceivedAtMillis}ms")
                        } catch (e: Throwable) {
                            // The "simply hangs" case the surrounding try/finally's own doc anticipates:
                            // logging it turns that from a guess into a timeline entry.
                            Log.w(TAG, "ACK write: markSynced failed/timed out for address=$address after ${System.currentTimeMillis() - ackReceivedAtMillis}ms", e)
                            throw e
                        } finally {
                            if (responseNeeded) {
                                Log.d(TAG, "ACK write: sending response for address=$address ${System.currentTimeMillis() - ackReceivedAtMillis}ms after receipt")
                                bleSubprocessConnection.sendGattResponse(address, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                            }
                        }
                    }
                } else if (responseNeeded) {
                    bleSubprocessConnection.sendGattResponse(address, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                }
            }
            MuleGattProfile.ANNOUNCED_RACES_CHARACTERISTIC_UUID -> {
                // One single write, no chunk buffering — see that characteristic's own doc
                // in MuleGattProfile for why this payload never needs it. Replaces this
                // device's own AnnouncedRaceRepository outright (see its own doc on why a
                // plain overwrite, not a merge, is an accepted simplification for now) — the
                // same leaf object LocalHttpServer's WiFi-announce route writes into, so
                // MuleRepository.getAvailableRaces picks this up with no further plumbing,
                // regardless of whether it arrived over WiFi or (as here) Bluetooth.
                val races = runCatching { json.decodeFromString<List<AvailableRace>>(String(value, Charsets.UTF_8)) }.getOrNull()
                if (races != null) {
                    container.announcedRaceRepository.replace(races, AnnouncementSource.MULE_BLUETOOTH)
                }
                if (responseNeeded) {
                    bleSubprocessConnection.sendGattResponse(address, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                }
            }
            MuleGattProfile.PROGRESS_CHARACTERISTIC_UUID -> {
                val buffered = pendingProgressBytes.computeIfAbsent(address) { mutableListOf() }
                if (isProgressTerminatorChunk(value)) {
                    val bytes = reassembleProgressChunks(buffered)
                    pendingProgressBytes.remove(address)
                    container.bleConnectionLog.log("gatt-server", "progress write complete from $address: ${bytes.size} bytes in ${buffered.size} chunk(s)")
                    serviceScope.launch { handleProgressPayload(bytes) }
                } else {
                    val totalSoFar = buffered.sumOf { it.size } + value.size
                    if (totalSoFar > MAX_PROGRESS_PAYLOAD_BYTES) {
                        Log.w(TAG, "progress write from $address exceeded $MAX_PROGRESS_PAYLOAD_BYTES bytes — dropping")
                        container.bleConnectionLog.log("gatt-server", "progress write from $address exceeded $MAX_PROGRESS_PAYLOAD_BYTES bytes — dropped")
                        pendingProgressBytes.remove(address)
                    } else {
                        buffered.add(value)
                    }
                }
                if (responseNeeded) {
                    bleSubprocessConnection.sendGattResponse(address, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                }
            }
            MuleGattProfile.PEER_HELLO_CHARACTERISTIC_UUID -> {
                val helloReceivedAtMillis = System.currentTimeMillis()
                val hello = runCatching { json.decodeFromString<PeerHello>(String(value, Charsets.UTF_8)) }.getOrNull()
                // Persisted trail for "the dialing side timed out sending its hello": did the write
                // ever arrive here, and how long did answering it take?
                container.bleConnectionLog.log("peer-sync", "PEER_HELLO write received: address=$address decodedOk=${hello != null} responseNeeded=$responseNeeded rawLen=${value.size}")
                if (hello == null) {
                    if (responseNeeded) bleSubprocessConnection.sendGattResponse(address, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
                    return
                }
                // A hello opens an exchange. The dialing side now keeps its link to this device open
                // between exchanges (see PeerSyncEngine's PARTNER_LINK_REUSE_WINDOW), so none of the
                // previous exchange's state is wiped by a disconnect any more: a leftover push chunk
                // would make this exchange's first chunk look like a complete stream and merge a mix
                // of the two, and a leftover resend cache would answer for chunks that were never sent
                // in this one.
                peerSinceByAddress.remove(address)
                lastSentPeerPullChunks.remove(address)
                peerPushChunksByAddress.remove(address)
                peerPushTotalChunksByAddress.remove(address)
                peerHelloByAddress[address] = hello
                // See PeerSyncEngine.recordFullDeviceName's own doc — this is the peripheral
                // side's only way to ever learn who just connected to it, so it's captured
                // unconditionally here rather than only if mergePeerPushPayload later finds
                // new records to merge (the common case has none).
                container.peerSyncEngine.recordFullDeviceName(MuleGattProfile.shortDeviceId(hello.deviceId), hello.deviceName)
                // The PEER_SINCE read that follows this write (see MulePullClient.exchangePeerData's
                // own ordering) needs peerSinceByAddress already populated — deferring this
                // write's own GATT response until that's done (same shape as the ACK branch's
                // own wait-for-markSynced-before-responding above) is what guarantees that,
                // since the dialing side's WithResponse write doesn't return until this fires.
                serviceScope.launch {
                    // See PeerSyncRepository.knownOriginCursors' own doc — groupKey uses the
                    // same bucket-#2 (no-arg) mapping PeerSyncEngine.computeOwnContextFlow's
                    // own doc explains, mode the location-aware bucket-#1 one, exactly
                    // mirroring mergePeerPushPayload's own pair of calls below.
                    val appMode = currentMode
                    val mode = appMode?.toHistoryMode(servingState.location)
                    val groupKey = appMode?.let { container.peerGroupDetector.ownGroupKey(servingState.raceLabel, servingState.location, it.toHistoryMode()) }
                    val since = runCatching {
                        PeerSince(
                            sinceLineNumber = container.peerSyncRepository.lastMergedLineNumber(hello.deviceId),
                            sinceCountStatusLineNumber = container.peerSyncRepository.lastMergedCountStatusLineNumber(hello.deviceId),
                            sinceByOrigin = if (groupKey != null && mode != null) {
                                container.peerSyncRepository.knownOriginCursors(groupKey, mode, hello.deviceId, countStatusOnly = false)
                            } else {
                                emptyMap()
                            },
                            sinceCountStatusByOrigin = if (groupKey != null && mode != null) {
                                container.peerSyncRepository.knownOriginCursors(groupKey, mode, hello.deviceId, countStatusOnly = true)
                            } else {
                                emptyMap()
                            },
                            syncedSinceMillis = if (groupKey != null && mode != null) {
                                container.peerSyncRepository.maxSyncedAtMillis(groupKey, mode, hello.deviceId)
                            } else {
                                0L
                            },
                        )
                    }.getOrDefault(PeerSince(0, 0))
                    peerSinceByAddress[address] = since
                    if (responseNeeded) {
                        bleSubprocessConnection.sendGattResponse(address, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                    }
                    container.bleConnectionLog.log("peer-sync", "PEER_HELLO answered after ${System.currentTimeMillis() - helloReceivedAtMillis}ms: address=$address")
                    // This device's own pull-direction payload for the dialing side — its own
                    // countStatusOnly-ness picks which of hello's two cursors applies, the same
                    // way the CONTROL branch's countStatusOnly comes from the *requester* for an
                    // ordinary Mule pull, except here both sides are already known to share one
                    // mode/group (see PeerHello's own doc), so this device's own currentMode is
                    // the right source rather than anything carried on the wire.
                    runCatching {
                        val countStatusOnly = mode == HistoryMode.COUNT
                        val sinceLineNumber = if (countStatusOnly) hello.sinceCountStatusLineNumber else hello.sinceLineNumber
                        val sinceByOrigin = if (countStatusOnly) hello.sinceCountStatusByOrigin else hello.sinceByOrigin
                        val payload = computePeerPullPayload(countStatusOnly, sinceLineNumber, groupKey, mode, hello.deviceId, sinceByOrigin, hello.syncedSinceMillis)
                        if (payload != null) sendPeerPullData(address, payload)
                    }.onFailure { Log.e(TAG, "peer pull-data payload computation failed for $address", it) }
                }
            }
            MuleGattProfile.PEER_PUSH_DATA_CHARACTERISTIC_UUID -> {
                val chunk = MuleGattProfile.decodePeerChunk(value)
                if (chunk != null) {
                    val buffer = peerPushChunksByAddress.getOrPut(address) { ConcurrentHashMap() }
                    buffer[chunk.seq] = chunk.payload
                    peerPushTotalChunksByAddress[address] = chunk.totalChunks
                    if ((0 until chunk.totalChunks).all { it in buffer }) {
                        val hello = peerHelloByAddress[address]
                        val assembled = (0 until chunk.totalChunks).fold(ByteArray(0)) { acc, seq -> acc + (buffer[seq] ?: ByteArray(0)) }
                        val payloadJson = String(assembled, Charsets.UTF_8)
                        if (hello != null) {
                            serviceScope.launch {
                                runCatching { mergePeerPushPayload(hello, payloadJson) }
                                    .onFailure { Log.e(TAG, "peer push-data merge failed for $address", it) }
                            }
                        }
                    }
                }
                if (responseNeeded) {
                    bleSubprocessConnection.sendGattResponse(address, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                }
            }
            MuleGattProfile.PEER_RESEND_CHARACTERISTIC_UUID -> {
                val request = runCatching { json.decodeFromString<ResendRequest>(String(value, Charsets.UTF_8)) }.getOrNull()
                if (request != null) {
                    val sent = lastSentPeerPullChunks[address]
                    if (sent != null) {
                        val missingChunks = request.missingSeqs.mapNotNull { seq -> sent[seq] }
                        if (missingChunks.isNotEmpty()) {
                            serviceScope.launch {
                                bleSubprocessConnection.sendNotifyChunksPaced(
                                    address, ParcelUuid(MuleGattProfile.PEER_PULL_DATA_CHARACTERISTIC_UUID), missingChunks,
                                )
                            }
                        }
                    }
                }
                if (responseNeeded) {
                    bleSubprocessConnection.sendGattResponse(address, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                }
            }
            else -> {
                if (responseNeeded) {
                    bleSubprocessConnection.sendGattResponse(address, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                }
            }
        }
    }

        // Decodes and stores a fully-reassembled progress delivery (see the PROGRESS_CHARACTERISTIC_UUID
        // branch above). Only a cheap "does this device currently have ANY active race open at
        // all" guard is applied here — deliberately NOT a race-label string comparison (this
        // device's own buildRaceLabel()-equivalent and the web app's own deriveRaceLabel() are
        // separate implementations that could in principle diverge) — the browser's own
        // pre-delivery raceLabel match (mule-ble.js's pullFromConnectedPhone) is the sole
        // authority for whether this delivery should have happened at all; this is
        // defense-in-depth against storing progress for literally nothing, not a security
        // boundary of its own.
        private suspend fun handleProgressPayload(bytes: ByteArray) {
            val payload = runCatching { json.decodeFromString<ProgressPayload>(String(bytes, Charsets.UTF_8)) }.getOrNull()
            if (payload == null) {
                Log.w(TAG, "progress write failed to decode (${bytes.size} bytes)")
                container.bleConnectionLog.log("gatt-server", "progress write failed to decode (${bytes.size} bytes)")
                return
            }
            // Phase 3 targeting (see ProgressPayload.targetDeviceId's own doc): non-null and not
            // this device's own id means "forward this on, don't adopt it" — cached in the
            // targeted-relay inbox rather than merged into this device's own race, since this
            // device may hold no active race of its own at all (a pure-Mule intermediate hop) or
            // may hold a completely unrelated one; either way this payload isn't for it.
            val targetDeviceId = payload.targetDeviceId
            if (targetDeviceId != null && targetDeviceId != deviceId) {
                container.progressRepository.cacheTargetedProgress(targetDeviceId, payload)
                Log.i(TAG, "progress cached for forwarding: targetDeviceId=$targetDeviceId generatedAt=${payload.generatedAt} entries=${payload.entries.size}")
                // The web app may reach this mule over Bluetooth but not the server — if this
                // mule is logged in, it records the adoption server-side too, so the target
                // phone (or another mule) can also pick it up over HTTP.
                val from = payload.fromRaceLabel
                val name = payload.targetDeviceName
                val target = payload.targetRaceLabel
                if (from != null && name != null && target != null) {
                    container.muleRepository.writeAdoptionOnBehalf(from, name, target)
                }
                return
            }
            val raceId = servingState.raceId
            if (raceId == null) {
                container.bleConnectionLog.log("gatt-server", "progress dropped: this phone has no active race (generatedAt=${payload.generatedAt} entries=${payload.entries.size})")
                return
            }
            // Targeted at this device specifically, and naming a different race than the one
            // it's currently recording under — the adoption signal (TODO.md's phase 3: "when
            // the app receives a progress.json file via the mule, it is a signal ... that this
            // phone should adopt the race"). Runs before storeFromBle below so the progress this
            // same delivery carries lands under the newly-adopted identity, not the
            // about-to-be-superseded old one.
            val targetRaceLabel = payload.targetRaceLabel
            var effectiveRaceLabel = servingState.raceLabel
            if (targetDeviceId == deviceId && targetRaceLabel != null && targetRaceLabel != servingState.raceLabel) {
                runCatching { container.raceRepository.adoptRaceIdentity(raceId, targetRaceLabel) }
                    .onFailure { Log.w(TAG, "adoption failed: raceId=$raceId targetRaceLabel=$targetRaceLabel", it) }
                    // observeServingState()'s own Room Flow collection updates servingState
                    // asynchronously — using targetRaceLabel here directly, rather than waiting
                    // on that emission, is what lets this same delivery's own storeFromBle call
                    // below land under the identity it was just adopted into, not the
                    // about-to-be-superseded one still cached in servingState for a few more ms.
                    .onSuccess { effectiveRaceLabel = targetRaceLabel; Log.i(TAG, "adopted race identity: raceId=$raceId targetRaceLabel=$targetRaceLabel") }
            }
            // An adoption-only payload (no progress cached for the target race yet) carries no
            // entries and no generatedAt — storing it would leave an empty progress file behind.
            // (An ordinary delta can legitimately have zero entries, but always has a generatedAt.)
            if (payload.entries.isEmpty() && payload.generatedAt.isBlank()) return
            container.progressRepository.storeFromBle(raceId, effectiveRaceLabel, payload)
            Log.i(TAG, "progress stored: raceId=$raceId generatedAt=${payload.generatedAt} entries=${payload.entries.size}")
            container.bleConnectionLog.log("gatt-server", "progress stored: raceId=$raceId generatedAt=${payload.generatedAt} entries=${payload.entries.size}")
        }

    // --- Streaming delta records out to a connected Mule ---------------------------------

    // Computes the reply for a CONTROL write and sends it chunked, replaying an
    // already-cached payload for a repeated [requestKey] instead of recomputing/resending it —
    // see recentResponses' own doc. [compute] returning null means "nothing to send" (e.g. no
    // active race — see computeRecordsPayload) and is honored even on a fresh, uncached
    // request: no stream is sent at all, matching this protocol's existing behavior of simply
    // not answering rather than sending an empty one.
    private suspend fun respondWithCache(address: String, requestKey: String?, compute: suspend () -> String?) {
        val cached = requestKey?.let { recentResponses[it] }
        val payloadJson = cached?.payloadJson ?: compute() ?: return
        if (requestKey != null && cached == null) {
            recentResponses = cacheAfterAnswering(
                recentResponses,
                requestKey,
                payloadJson,
                nowMillis = System.currentTimeMillis(),
                maxEntries = MAX_CACHED_RESPONSES,
                maxAgeMillis = CACHED_RESPONSE_MAX_AGE_MS,
            )
        }
        sendChunked(address, payloadJson)
    }

    // Null means "no active race" — respondWithCache honors that as "send nothing at all",
    // matching this protocol's existing behavior for that case.
    //
    // Unconditional — not scoped to servingState.mode: a mixed-mode race (nothing in the
    // app prevents switching AppMode without starting a new race) must still sync
    // everything this device holds over BLE, regardless of which mode's screen the
    // operator currently has open. Fixes a latent bug: this used to only ever stream
    // whichever category matched the currently displayed screen.
    // maxRecords caps the response to this many of the earliest not-yet-sent lines — see
    // PullRequest.maxRecords's own doc for why a requester caps this at all (PeerSyncEngine's own
    // Count Mode sync path, catching up a backlog in bounded pages rather than one unbounded
    // pull). Null (every other caller) keeps the original unbounded behavior.
    private suspend fun computeRecordsPayload(sinceLineNumber: Long, maxRecords: Int? = null): String? {
        val raceId = servingState.raceId ?: return null
        val race = container.raceRepository.getRace(raceId)
        val records = container.raceRepository.getHistorySinceLineNumber(raceId, sinceLineNumber)
            .let { if (maxRecords != null) it.take(maxRecords) else it }
            .map { row -> row.toSyncRecord(race?.timeModeStartedAtMillis) }
        return json.encodeToString(records)
    }

    // PullRequest.countStatusOnly's own responder — see that field's own doc. Deliberately a
    // separate function from computeRecordsPayload above rather than a branch inside it: this one
    // goes through CountModeRepository.countStatusEventsSince's own current-segment filtering
    // (COUNT_SEEN/COUNT_EJECTED/COUNT_UNEJECTED only), never RaceRepository.getHistorySinceLineNumber's
    // raw, unfiltered race history.
    private suspend fun computeCountStatusEventsPayload(sinceLineNumber: Long, maxRecords: Int?): String? {
        val raceId = servingState.raceId ?: return null
        val race = container.raceRepository.getRace(raceId)
        val records = container.countModeRepository.countStatusEventsSince(raceId, sinceLineNumber, maxRecords)
            .map { row -> row.toSyncRecord(race?.timeModeStartedAtMillis) }
        return json.encodeToString(records)
    }

    // Same-mode peer-sync's own pull-direction payload (PEER_HELLO_CHARACTERISTIC_UUID's own
    // write handler above) — this device's own local records (same two queries as
    // computeRecordsPayload/computeCountStatusEventsPayload) PLUS anything it has separately
    // merged from a THIRD device that [excludeOriginDeviceId] (always the connecting central)
    // hasn't already told it it has (via [sinceByOrigin]) — see
    // PeerSyncRepository.relayedRecordsSince's own doc for why. Deliberately its own function
    // rather than extending the two general ones above: those also serve the ordinary CONTROL
    // branch's Mule relay pull (a wholly different, unrelated feature — see PeerSyncRepository's
    // own class doc), which must never pick up this relay behavior.
    private suspend fun computePeerPullPayload(
        countStatusOnly: Boolean,
        sinceLineNumber: Long,
        groupKey: String?,
        mode: HistoryMode?,
        excludeOriginDeviceId: String,
        sinceByOrigin: Map<String, Long>,
        // See PeerHello.syncedSinceMillis — Count Mode only; the general path never refreshes.
        syncedSinceMillis: Long = 0,
    ): String? {
        val raceId = servingState.raceId ?: return null
        val race = container.raceRepository.getRace(raceId)
        val local = if (countStatusOnly) {
            container.countModeRepository.countStatusEventsSince(raceId, sinceLineNumber, null, syncedSinceMillis)
                .map { row -> row.toSyncRecord(race?.timeModeStartedAtMillis) }
        } else {
            container.raceRepository.getHistorySinceLineNumber(raceId, sinceLineNumber)
                .map { row -> row.toSyncRecord(race?.timeModeStartedAtMillis) }
        }
        val relayed = if (groupKey != null && mode != null) {
            container.peerSyncRepository.relayedRecordsSince(groupKey, mode, excludeOriginDeviceId, countStatusOnly, sinceByOrigin)
        } else {
            emptyList()
        }
        return json.encodeToString(local + relayed)
    }

    // Answers a mule-to-mule relay pull request — the pulled-inbox equivalent of
    // computeRecordsPayload above, for a RelayManifestEntry this device is holding on another,
    // genuinely different device's behalf rather than its own race. Deliberately does not
    // filter by whether these rows have already been synced to the internet server: only the
    // line-number delta matters here, exactly like computeRecordsPayload's own behavior — a
    // record already on the server must still be offered to a neighbor mule that hasn't caught
    // up to it yet.
    // maxRecords: same page cap as computeRecordsPayload — a Mule catching up on a large backlog of
    // a relayed origin asks for it in bounded pages too (see PullRequest.maxRecords's own doc).
    private suspend fun computeRelayedRecordsPayload(
        originDeviceId: String,
        originRaceLabel: String,
        sinceLineNumber: Long,
        maxRecords: Int? = null,
    ): String {
        val tombstoned = selfTombstoneFor(originDeviceId, originRaceLabel)
        if (tombstoned != null) {
            val records = container.raceRepository.getHistorySinceLineNumber(tombstoned.id, sinceLineNumber)
                .let { if (maxRecords != null) it.take(maxRecords) else it }
                .map { row -> row.toSyncRecord(tombstoned.timeModeStartedAtMillis) }
            return json.encodeToString(records)
        }
        return json.encodeToString(
            container.muleRepository.relayedRecordsSince(originDeviceId, originRaceLabel, sinceLineNumber)
                .let { if (maxRecords != null) it.take(maxRecords) else it },
        )
    }

    // Answers a PullRequest.requestRelayManifest request — this device's own current relay
    // manifest (see RelayManifestEntry's own doc for why it travels as its own chunked pull
    // rather than riding along in DeviceInfo, which only ever reports relayCount). Read fresh
    // from relayManifest, same live field DEVICE_INFO's own read uses, so a manifest fetched
    // right after seeing relayCount > 0 always reflects what that count was counting.
    private fun computeRelayManifestPayload(): String {
        val entries = freshRelayManifest().map { RelayManifestEntry(it.sourceDeviceId, it.deviceName, it.sourceRaceLabel, it.lastLineNumber) } +
            selfTombstones.map { RelayManifestEntry(deviceId, deviceName, it.label, it.nextLineNumber - 1) }
        return json.encodeToString(entries)
    }

    // Decodes and merges a fully-reassembled PEER_PUSH_DATA_CHARACTERISTIC_UUID stream — see that
    // characteristic's own handleWrite branch for the completeness check that leads here. Computes
    // its own groupKey/mode from currentMode/servingState exactly like PeerSyncEngine's own
    // computeOwnContextFlow does on the central side — both sides are already known to share one
    // convergence group by construction (PeerGroupDetector matching happened before the dialing
    // side ever selected this peer), so there's no need for either value to travel over the wire.
    //
    // groupKey MUST use the plain, location-blind mapping (AppMode.toHistoryMode(), bucket #2 —
    // see computeOwnContextFlow's own doc for why location is folded in via locationCode instead,
    // through PeerSyncRepository.groupKey's own BIBS-only rule), never the location-aware [mode]
    // below — confirmed live as a real bug: using [mode] (COUNT) here landed every pushed record
    // in raceGroupId "<race>:COUNT:0" while CountModeViewModel's own queries
    // (peerSeenBeaconsFlow/peerStatusRowsFlow) ask PeerGroupDetector.ownGroupKey for
    // "<race>:BIBS:<locationCode>" — two different buckets, so a push that completed and merged
    // perfectly well (confirmed in peer_seen_records) never once reached Count Mode's own screen.
    private suspend fun mergePeerPushPayload(hello: PeerHello, payloadJson: String) {
        val raceId = servingState.raceId ?: return
        val appMode = currentMode ?: return
        val mode = appMode.toHistoryMode(servingState.location)
        val records: List<SyncRecord> = if (payloadJson.isBlank()) emptyList() else json.decodeFromString(payloadJson)
        if (records.isEmpty()) return
        val groupKey = container.peerGroupDetector.ownGroupKey(servingState.raceLabel, servingState.location, appMode.toHistoryMode())
        val ownDeviceId = container.settingsRepository.getOrCreateDeviceId()
        container.peerSyncRepository.mergeRecords(groupKey, mode, hello.deviceId, hello.deviceName, ownDeviceId, records)
    }

    // Peer-sync's own mirror of sendChunked below, for PEER_PULL_DATA_CHARACTERISTIC_UUID — see
    // that characteristic's own doc for the chunk framing difference (every chunk
    // self-describing via MuleGattProfile.encodePeerChunk, no END_OF_STREAM_MARKER). Both this
    // and sendChunked now pace their notifications through
    // BleSubprocessConnection.sendNotifyChunksPaced — a single composite IPC call into
    // BleHardwareService, which owns the actual gattServer/onNotificationSent pacing loop (see
    // its own doc) — rather than each popping its own in-process queue off onNotificationSent,
    // which also eliminates the need for a separate chunk-stream watchdog: a stalled stream now
    // times out and force-disconnects inside that one call instead of a separate polling loop.
    private suspend fun sendPeerPullData(address: String, recordsJson: String) {
        val negotiatedMtu = deviceMtus[address]
        val chunkSize = ((negotiatedMtu?.let { (it - 3).coerceAtLeast(1) } ?: MuleGattProfile.FALLBACK_CHUNK_SIZE_BYTES)
            .coerceAtMost(MuleGattProfile.MAX_SAFE_CHUNK_SIZE_BYTES) - MuleGattProfile.PEER_CHUNK_HEADER_BYTES)
            .coerceAtLeast(1)
        val bytes = recordsJson.toByteArray(Charsets.UTF_8)
        val payloadChunks = if (bytes.isEmpty()) listOf(ByteArray(0)) else bytes.toList().chunked(chunkSize).map { it.toByteArray() }
        val totalChunks = payloadChunks.size
        val framed = payloadChunks.mapIndexed { seq, payload -> MuleGattProfile.encodePeerChunk(seq, totalChunks, payload) }
        lastSentPeerPullChunks[address] = framed.withIndex().associate { (seq, chunk) -> seq to chunk }
        val result = container.bleSubprocessConnection.sendNotifyChunksPaced(
            address, ParcelUuid(MuleGattProfile.PEER_PULL_DATA_CHARACTERISTIC_UUID), framed,
        )
        if (result.stalled) {
            Log.w(TAG, "Peer pull-data stream to $address stalled after ${result.chunksSent}/${framed.size} chunks")
        }
    }

    // ATT header is 3 bytes, so the usable notification payload is (MTU - 3). Sizing to
    // whatever actually got negotiated (see mtuChangeEvents) is what fixed real truncation
    // corruption in the field: a fixed chunk size larger than the un-negotiated default
    // MTU (23 bytes) gets silently cut off in transit by the BLE stack. The negotiated
    // MTU is *not* a reliable upper bound on its own though — Android doesn't guarantee
    // it matches what was requested, and a large enough negotiated value here produced a
    // chunk over the platform's hard 512-byte GATT attribute limit, which crashed the
    // whole app (notifyCharacteristicChanged throws, uncaught) rather than just failing
    // the one transfer — so this is always capped to a safe max too. Shared by every
    // respondWithCache call site so this already field-tested sizing logic never has to be
    // reimplemented (or drift) a second time — encoding stays at each computeXPayload
    // function (kotlinx.serialization's encodeToString needs the payload's own static
    // type), only the resulting bytes are generic here.
    private suspend fun sendChunked(address: String, payloadJson: String) {
        val negotiatedMtu = deviceMtus[address]
        val chunkSize = (negotiatedMtu?.let { (it - 3).coerceAtLeast(1) } ?: MuleGattProfile.FALLBACK_CHUNK_SIZE_BYTES)
            .coerceAtMost(MuleGattProfile.MAX_SAFE_CHUNK_SIZE_BYTES)
        val bytes = payloadJson.toByteArray(Charsets.UTF_8)
        val chunks = bytes.toList().chunked(chunkSize).map { it.toByteArray() } +
            listOf(byteArrayOf(MuleGattProfile.END_OF_STREAM_MARKER))
        val result = container.bleSubprocessConnection.sendNotifyChunksPaced(
            address, ParcelUuid(MuleGattProfile.DATA_CHARACTERISTIC_UUID), chunks,
        )
        if (result.stalled) {
            Log.w(TAG, "Chunk stream to $address stalled after ${result.chunksSent}/${chunks.size} chunks")
        }
    }

    // A genuine sink's own PullRequest.sinceLineNumber is proof it already durably has
    // everything up to and including it for this leg — same inclusive meaning this protocol's
    // own delta-sync query already gives it (HistoryLineDao.getSinceLineNumber's own
    // "lineNumber > :sinceLineNumber": X itself is never re-sent, exactly because the requester
    // is trusted to already have it). mule-ble.js only ever advances its locally-persisted
    // cursor after a pull's DATA stream is fully received and stored (see
    // advanceLastPulledLineNumber's own call site), strictly before it writes the matching ack
    // — so a request for sinceLineNumber=X is exactly as strong a signal as an explicit ack for
    // everything up to and including X would have been. What it's proof *against* is
    // specifically a dropped-ack, not a dropped-anything-else: the browser reconnecting after
    // silently losing just the ack write (data safely received and stored, only the "you can
    // mark this synced" confirmation lost) previously left those lines stuck red/orange
    // forever, since a fresh connection's next request only ever asks for what's still missing
    // (past X), never re-requests X's own lineNumbers for this to key an explicit ack off of.
    // [originDeviceId]/
    // [originRaceLabel] null means this device's own race; non-null means a relayed leg for
    // that true origin, matching markSynced's own two-table split just below. Deliberately
    // gated by callers to isSink requests only (never an ordinary phone-to-phone Mule's own
    // PullRequest, whose sinceLineNumber says nothing about anything reaching a genuine sink)
    // — see this function's own call site.
    private suspend fun backfillSinkAck(originDeviceId: String?, originRaceLabel: String?, sinceLineNumber: Long) {
        if (sinceLineNumber <= 0) return
        selfTombstoneFor(originDeviceId, originRaceLabel)?.let { race ->
            val lineNumbers = container.raceRepository.unsyncedLineNumbersUpTo(race.id, sinceLineNumber)
            if (lineNumbers.isEmpty()) return
            container.raceRepository.markHistorySyncedByLineNumber(race.id, lineNumbers)
            container.raceRepository.recordLineSyncs(race.id, lineNumbers, WEB_APP_TARGET_ID, targetName = WEB_APP_TARGET_NAME, isSink = true)
            return
        }
        if (originDeviceId == null) {
            val raceId = servingState.raceId ?: return
            val lineNumbers = container.raceRepository.unsyncedLineNumbersUpTo(raceId, sinceLineNumber)
            if (lineNumbers.isEmpty()) return
            container.raceRepository.markHistorySyncedByLineNumber(raceId, lineNumbers)
            container.raceRepository.recordLineSyncs(raceId, lineNumbers, WEB_APP_TARGET_ID, targetName = WEB_APP_TARGET_NAME, isSink = true)
        } else {
            val lineNumbers = container.muleRepository.unsyncedPulledLineNumbersUpTo(originDeviceId, originRaceLabel.orEmpty(), sinceLineNumber)
            container.muleRepository.markRelayedRecordsSynced(originDeviceId, originRaceLabel.orEmpty(), lineNumbers, WEB_APP_TARGET_NAME)
        }
    }

    // [ack] identifies the puller that just took these records and — critically — whether that
    // puller is itself a genuine data sink, and what it separately already knows is
    // sink-confirmed further up an N-hop mule chain (see AckPayload's own doc).
    //
    // Each AckedOrigin group routes straight at the one table it actually belongs to: a null
    // originDeviceId means this device's own recorded lines (`history_lines`), scoped to
    // [servingState.raceId]; a non-null one means a relayed copy of some other, genuinely
    // different device's data this Mule is holding on its behalf (see PulledRecordEntity's own
    // doc), scoped to that exact sourceDeviceId/sourceRaceLabel in `pulled_records`. Grouping by
    // origin (rather than one flat, un-scoped identifier list) is what makes this routing
    // possible at all — a bare lineNumber is only unambiguous within the one origin it's paired
    // with, never across every origin an ack might cover at once (this device's own race plus
    // zero or more relayed legs pulled in the same round trip).
    //
    // For this device's OWN race: a plain (not yet sink-confirmed) relay hop still gets a
    // LineSyncEntity row (isSink = false) so it's visible as "Synced to: X" — the new
    // intermediate (orange) state — while [sinkConfirmedOrigins] additionally get
    // HistoryLineEntity.syncedAtMillis set (green) plus their own isSink = true row (see that
    // field's own doc for why it may name an intermediate mule rather than the true originating
    // sink once data has crossed more than one hop).
    //
    // For a RELAYED copy in pulled_records: there's no orange state to track there at all (Mule
    // Source Detail deliberately stays plain red/green — see MuleRepository.markRelayedRecordsSynced's
    // own doc), so only [sinkConfirmedOrigins] ever needs writing there.
    //
    // Unconditional — not scoped to servingState.mode, for the same reason as computeRecordsPayload: a
    // mixed-mode race's ack can cover rows from either family.
    private suspend fun markSynced(ack: AckPayload) {
        val raceId = servingState.raceId
        val confirmed = sinkConfirmedOrigins(ack)
        val confirmedKeys = confirmed.map { it.originDeviceId to it.originRaceLabel }.toSet()

        val plainRelayed = ack.ackedOrigins.filterNot { (it.originDeviceId to it.originRaceLabel) in confirmedKeys }
        for (origin in plainRelayed) {
            // One of this device's own deletion tombstones, pulled via the relay manifest — a
            // mule has taken it, which is enough for RaceRepository.purgeConfirmedDeletes.
            selfTombstoneFor(origin.originDeviceId, origin.originRaceLabel)?.let { race ->
                container.raceRepository.recordLineSyncs(race.id, origin.lineNumbers, ack.deviceId, targetName = ack.deviceName, isSink = false)
                continue
            }
            // A plain (not-yet-confirmed) relay hop for someone else's data gets no write at all
            // here — see this function's own doc on why pulled_records has no orange state.
            if (origin.originDeviceId == null && raceId != null) {
                container.raceRepository.recordLineSyncs(raceId, origin.lineNumbers, ack.deviceId, targetName = ack.deviceName, isSink = false)
            }
        }

        for (origin in confirmed) {
            selfTombstoneFor(origin.originDeviceId, origin.originRaceLabel)?.let { race ->
                container.raceRepository.markHistorySyncedByLineNumber(race.id, origin.lineNumbers)
                container.raceRepository.recordLineSyncs(race.id, origin.lineNumbers, ack.deviceId, targetName = ack.deviceName, isSink = true)
                continue
            }
            if (isOwnOrigin(origin.originDeviceId, deviceId)) {
                // A Mule relaying a sink confirmation back to the very device that recorded the
                // lines names that device by its own id (MuleRepository.pullFrom tags every
                // confirmation with the source's id, direct pull or not) — only the web app's own
                // ack, and a plain pull's ackedOrigins, use null for "this device's own race".
                // Treating only null as "mine" left every Mule-relayed confirmation falling
                // through to the relay branch below, a no-op for a phone's own lines: the Mule
                // showed them green and marked them told, the recording phone showed them orange
                // forever. A confirmation naming this device resolves its race by the label it
                // carries (which can differ from the active race, e.g. after a race switch).
                val ownRaceId = if (origin.originDeviceId == null) raceId else container.raceRepository.getRaceByLabel(origin.originRaceLabel.orEmpty())?.id
                if (ownRaceId != null) {
                    container.raceRepository.markHistorySyncedByLineNumber(ownRaceId, origin.lineNumbers)
                    container.raceRepository.recordLineSyncs(ownRaceId, origin.lineNumbers, ack.deviceId, targetName = ack.deviceName, isSink = true)
                } else {
                    container.bleConnectionLog.log("gatt-server", "sink confirmation for this device's race \"${origin.originRaceLabel}\" ignored — no such local race (${origin.lineNumbers.size} lines)")
                }
            } else {
                container.muleRepository.markRelayedRecordsSynced(origin.originDeviceId!!, origin.originRaceLabel.orEmpty(), origin.lineNumbers, ack.deviceName)
            }
        }
    }

    // --- Notification / permissions -----------------------------------------------------

    private fun startForegroundWithNotification() {
        val notification = buildNotification(warning = null)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    // Re-posts the same ongoing notification with updated text — startForeground() itself is
    // only for the initial post, a plain NotificationManager.notify() against the same ID is
    // the normal way to update it afterward without re-entering the foreground-service start
    // path (and its Android 12+ restrictions — see startIfPermitted's own doc).
    private fun updateNotification(warning: String?) {
        if (!hasNotificationPermission()) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIFICATION_ID, buildNotification(warning))
    }

    private fun buildNotification(warning: String?): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Race data sync", NotificationManager.IMPORTANCE_MIN),
            )
        }
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(if (warning != null) "RaceMaster sync — action needed" else "RaceMaster sync")
            .setContentText(warning ?: "Ready for a Mule to connect")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .build()
    }

    private fun hasConnectPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun hasAdvertisePermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED

    private fun hasScanPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED

    // Only startForeground()'s own initial post is exempt from this runtime permission — every
    // later NotificationManager.notify() update against the same ID (updateNotification) still
    // needs it on Android 13+, so this guards that one. No-ops rather than throwing if it's
    // missing/never granted: the ongoing foreground notification just stops refreshing its text,
    // which is strictly less bad than crashing the sync service over it.
    private fun hasNotificationPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    companion object {
        private const val TAG = "PeripheralSyncService"
        private const val CHANNEL_ID = "mule_sync"
        private const val NOTIFICATION_ID = 1
        private val BLUETOOTH_RECHECK_INTERVAL = 3_000.milliseconds

        // See startBleWedgeWatchdogLoop's own doc. CHECK_INTERVAL is well under THRESHOLD so the
        // warning fires reasonably promptly once the threshold is actually crossed, rather than
        // adding its own extra delay on top. THRESHOLD itself is deliberately generous (minutes,
        // not seconds, unlike e.g. CountModeViewModel's own WALKED_AWAY_QUIET_MILLIS) — long
        // enough that a phone legitimately alone with nothing nearby for a while never trips it,
        // short enough to catch the problem well within a single race rather than after hours,
        // as happened in the field incident this exists to catch.
        private val BLE_WEDGE_CHECK_INTERVAL = 5_000.milliseconds
        private val BLE_WEDGE_THRESHOLD = 180_000.milliseconds

        private const val MAX_SCAN_RESPONSE_ATTEMPTS = 2
        private const val MAX_CACHED_RESPONSES = 64
        private const val CACHED_RESPONSE_MAX_AGE_MS = 60_000L

        // Defensive cap on pendingProgressBytes — a progress delivery that never sends its
        // terminator (a stalled/aborted write sequence, still connected) can't grow this buffer
        // unboundedly. A real race's progress.json is expected to be at most a few tens of KB
        // even for a large entry list; this leaves generous headroom above that.
        //
        // Increment 5: lowered from 2_000_000 — re-examined as part of the plan's own flagged
        // "Binder transaction size" risk, but it turns out not to be one for this specific path:
        // every individual PROGRESS_CHARACTERISTIC_UUID write (and therefore every individual
        // BleHardwareService.onGattWriteRequest relay of one) already arrives pre-chunked at
        // MuleGattProfile.MAX_SAFE_CHUNK_SIZE_BYTES (509 bytes) or less by the sender (the web
        // app's own js/mule-ble.js) — this constant only ever bounds how much accumulates across
        // many already-small IPC calls in pendingProgressBytes, never the size of any one of
        // them. Still tightened, purely as a sane upper bound for what this data actually is (see
        // above) rather than a leftover number from before this process split existed.
        private const val MAX_PROGRESS_PAYLOAD_BYTES = 500_000

        // Mirrors mule-ble.js's own WEB_DEVICE_ID/deviceName exactly (see sendSinkAck there) —
        // used only for backfillSinkAck's own inferred LineSyncEntity rows, so a "Synced to"
        // entry looks identical in Race History regardless of whether it came from an explicit
        // ack or was backfilled from a reconnect's own sinceLineNumber.
        private const val WEB_APP_TARGET_ID = "racemaster-web"
        private const val WEB_APP_TARGET_NAME = "RaceMaster (web)"

        // Bounds how long a deferred ACK response is allowed to wait on markSynced (a few
        // suspend DB calls) before sending the response anyway — see its own call site's doc
        // for why the response must always eventually go out regardless.
        private val MARK_SYNCED_TIMEOUT = 5_000.milliseconds

        // Bounds respondWithCache's compute() phase — see its call site's own doc for why a
        // hang here previously meant the puller got no signal at all, not even a slow one.
        private val RESPOND_WITH_CACHE_TIMEOUT = 5_000.milliseconds

        // Mirrors BleHardwareService's own SERVICE_ADD_TIMED_OUT_STATUS sentinel — reported
        // through AdvertisingEvent.ServiceAddProblem.status when addService() never confirmed
        // via onServiceAdded within that process's own SERVICE_ADD_TIMEOUT, as distinct from a
        // real (non-negative) GATT status code for an addService() call that did get a result.
        private const val SERVICE_ADD_TIMED_OUT_STATUS = -1

        /** No-ops quietly if Bluetooth runtime permissions haven't been granted yet — the
         *  permission-request flow calls this again once they have been. */
        fun startIfPermitted(context: Context) {
            val hasConnect = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
            val hasAdvertise = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED
            // Missing before: this service also drives MuleSyncEngine's scan (see onCreate
            // below), which needs BLUETOOTH_SCAN, not just CONNECT/ADVERTISE — without this
            // check the service could start with scanning permanently broken, which
            // MuleSyncEngine's generic exception handler then misreported as "Bluetooth is
            // off" instead of a permission problem.
            val hasScan = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
            if (!hasConnect || !hasAdvertise || !hasScan) return
            // Called unconditionally from Application.onCreate(), which also runs when the
            // OS silently respawns the process in the background (e.g. after a previous
            // crash, restarting a START_STICKY service) with no foreground Activity — Android
            // 12+ throws ForegroundServiceStartNotAllowedException in exactly that situation,
            // which would otherwise crash the app a second time on its very next launch
            // attempt (confirmed via a real device crash log cascading from an unrelated
            // service crash). Best-effort: if it's blocked, the service just doesn't start
            // this time; MuleModeScreen/permission flow retries it from a foreground context.
            try {
                ContextCompat.startForegroundService(context, Intent(context, PeripheralSyncService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't start PeripheralSyncService (no foreground context available)", e)
            }
        }

        /** Explicit stop for the one path that otherwise leaves everything running: the
         *  operator confirming Exit from the mode picker. That finishes the Activity, but
         *  Android doesn't tear a Service down just because the Activity that started it
         *  finished — and neither `onTaskRemoved` nor the manifest's `stopWithTask="true"`
         *  fire either, since both are about the task being removed from Recents (a swipe),
         *  not a plain `finish()` call. `stopService` here calls this service's own
         *  `onDestroy()` (see its own doc — tears down advertising, the GATT server, and
         *  [MuleSyncEngine]'s scan/auto-sync loops together), so call this before
         *  `Activity.finish()`, not after. */
        fun stop(context: Context) {
            context.stopService(Intent(context, PeripheralSyncService::class.java))
        }
    }
}

/** Whether an ack's [originDeviceId] names this device's own recorded lines: null (the wire
 *  convention for "the peripheral's own race" — a plain pull ack, or the web app's) or this
 *  device's own id (how a Mule tags a sink confirmation it relays back to the phone that
 *  recorded the lines). Anything else is a relayed copy of some other device's data held in
 *  `pulled_records`. Pulled out as a pure function, matching [sinkConfirmedOrigins]'s precedent. */
internal fun isOwnOrigin(originDeviceId: String?, ownDeviceId: String): Boolean =
    originDeviceId == null || originDeviceId == ownDeviceId

/**
 * Which lines an [AckPayload] confirms as fully synced (reached a genuine sink) as opposed to
 * merely relayed to a mule, grouped by origin (see [AckedOrigin]'s own doc for why a flat,
 * un-scoped list can't safely represent this once more than one origin is in play).
 * [AckPayload.ackedOrigins] (what the acker just pulled) only counts once the acker's own
 * [AckPayload.isSink] says it's a real destination; [AckPayload.sinkConfirmedOrigins] always
 * counts — those are already confirmed by definition, relayed here from further along an N-hop
 * mule chain. Origin groups present in both are merged (lineNumbers unioned, not duplicated).
 * Pulled out as a top-level pure function (matching MuleSyncEngine's own
 * `relevantRelayEntries`/`dedupRelayRows` precedent) so this decision is directly testable
 * without PeripheralSyncService's live BLE/Service dependencies.
 */
internal fun sinkConfirmedOrigins(ack: AckPayload): List<AckedOrigin> {
    val merged = LinkedHashMap<Pair<String?, String?>, MutableSet<Long>>()
    fun add(origins: List<AckedOrigin>) {
        for (origin in origins) {
            merged.getOrPut(origin.originDeviceId to origin.originRaceLabel) { mutableSetOf() }.addAll(origin.lineNumbers)
        }
    }
    if (ack.isSink) add(ack.ackedOrigins)
    add(ack.sinkConfirmedOrigins)
    return merged.map { (key, lineNumbers) -> AckedOrigin(key.first, key.second, lineNumbers.toList()) }
}

/** A CONTROL request's already-computed answer — see [PeripheralSyncService]'s `recentResponses`
 *  field doc for why this exists (replaying an answer to a repeated [PullRequest.requestKey]
 *  instead of recomputing/resending it) and [cacheAfterAnswering] for how it's maintained. */
internal data class CachedResponse(val payloadJson: String, val computedAtMillis: Long)

/**
 * Folds a freshly-computed [payloadJson] for [requestKey] into [cache], then applies the two
 * purely defensive backstops described on `PeripheralSyncService.recentResponses`' own doc — an
 * absolute age ceiling ([maxAgeMillis]) and a hard size cap ([maxEntries], evicting the oldest
 * entries first) — in case the real correctness mechanism (invalidating the whole cache the
 * moment the underlying data changes; see `PeripheralSyncService.observeServingState`/
 * `observeRelayManifest`) is ever missed for some reason. Pulled out as a pure top-level
 * function (matching [sinkConfirmedUuids]'s own precedent) so this policy is directly testable
 * without PeripheralSyncService's live BLE/Service dependencies.
 */
internal fun cacheAfterAnswering(
    cache: Map<String, CachedResponse>,
    requestKey: String,
    payloadJson: String,
    nowMillis: Long,
    maxEntries: Int,
    maxAgeMillis: Long,
): Map<String, CachedResponse> {
    val withNew = cache + (requestKey to CachedResponse(payloadJson, nowMillis))
    val notStale = withNew.filterValues { nowMillis - it.computedAtMillis < maxAgeMillis }
    if (notStale.size <= maxEntries) return notStale
    return notStale.entries
        .sortedByDescending { it.value.computedAtMillis }
        .take(maxEntries)
        .associate { it.key to it.value }
}

/** Whether a single write to PROGRESS_CHARACTERISTIC_UUID is the end-of-stream terminator
 *  (a lone [MuleGattProfile.END_OF_STREAM_MARKER] byte) rather than another chunk of the payload
 *  itself — the same framing [MuleGattProfile]'s own class doc describes for the DATA notify
 *  stream, just applied to an inbound write instead of an outbound notify. Pulled out as a
 *  top-level pure function, matching [sinkConfirmedUuids]/[cacheAfterAnswering]'s own precedent,
 *  so this framing decision is directly testable without PeripheralSyncService's live BLE/Service
 *  dependencies. */
internal fun isProgressTerminatorChunk(value: ByteArray): Boolean =
    value.size == 1 && value[0] == MuleGattProfile.END_OF_STREAM_MARKER

/** Concatenates [chunks] (accumulated PROGRESS_CHARACTERISTIC_UUID writes, in receive order) into
 *  the single byte array the phone then JSON-decodes as a [ProgressPayload] — pulled out as a
 *  pure function for the same reason as [isProgressTerminatorChunk] above. */
internal fun reassembleProgressChunks(chunks: List<ByteArray>): ByteArray =
    chunks.fold(ByteArray(0)) { acc, chunk -> acc + chunk }

// See startBleWedgeWatchdogLoop's own doc for the field incident these answer to. The streak counts
// *recorded attempts* (one per MuleSyncEngine readDeviceInfo call, see
// BluetoothStateRepository.recordConnectAttempt), and each of those is itself up to
// READ_DEVICE_INFO_ATTEMPTS (3) raw connects of ~5s each — so 5 means ~15 raw failures (~100s) with zero
// successes anywhere. Was 8 (~24 raw failures, ~150s) checked only every 30s: measured on the
// "zingy-brook" Mule on 2026-12-04, every wedge episode (9 in 6 hours) then ran 26–55 raw failures —
// roughly 3 minutes of nothing reaching the web app — before the kill fired. The longest *non*-wedge
// streak in that same log was 11 raw failures (~4 recorded attempts), so 5 still sits above ordinary
// RF flakiness.
private const val CONNECT_WEDGE_STREAK_THRESHOLD = 5

// The lower bar when the scan has ALSO gone quiet — see shouldSelfDestructForConnectFailures.
private const val SCAN_SILENT_CONNECT_STREAK_THRESHOLD = 2
private const val SCAN_SILENT_MILLIS = 45_000L

/**
 * Whether the BLE watchdog should kill the `:ble` subprocess for a run of failed connects.
 * [connectStreak] failed `readDeviceInfo` calls in a row with no success anywhere is a wedge on its
 * own at [CONNECT_WEDGE_STREAK_THRESHOLD]; but if the scan has ALSO delivered nothing for
 * [SCAN_SILENT_MILLIS], a much shorter run is enough ([SCAN_SILENT_CONNECT_STREAK_THRESHOLD]).
 * Confirmed live on the "zingy-brook" Mule (2026-12-04): its scan delivered no result at all —
 * of any device — for 3.4 minutes, while the count phones changed their random address about every
 * 40s, so every dial went to an address that no longer existed ("Disconnect detected" after ~5s,
 * surfaced as IllegalStateException). Connect attempts kept the "no activity" check fresh, and the
 * plain streak needed 5 failed calls (~2 minutes) — the stall cost most of that again. A silent scan
 * plus failing connects is a different situation from failing connects with a healthy scan (a
 * genuinely unreachable peer), which is why the quiet scan is part of the condition: on its own, a
 * quiet scan in an empty room is normal. Pure so it's directly testable.
 */
internal fun shouldSelfDestructForConnectFailures(connectStreak: Int, scanSilentMillis: Long): Boolean =
    connectStreak >= CONNECT_WEDGE_STREAK_THRESHOLD ||
        (connectStreak >= SCAN_SILENT_CONNECT_STREAK_THRESHOLD && scanSilentMillis >= SCAN_SILENT_MILLIS)
