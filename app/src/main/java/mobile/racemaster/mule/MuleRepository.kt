package mobile.racemaster.mule

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import mobile.racemaster.ble.AdvertisementDto
import mobile.racemaster.entrylog.DELETED_RACE_NOTE
import mobile.racemaster.entrylog.HistoryAction
import mobile.racemaster.entrylog.SERVER_TARGET_ID
import mobile.racemaster.localserver.AnnouncedRaceRepository
import mobile.racemaster.localserver.RaceAnnouncement
import mobile.racemaster.platformstatus.BluetoothStateRepository
import mobile.racemaster.platformstatus.DataChannel
import mobile.racemaster.progress.HeldProgress
import mobile.racemaster.progress.ProgressPage
import mobile.racemaster.progress.ProgressRepository
import mobile.racemaster.progress.ProgressTuning
import mobile.racemaster.progress.ProgressVector
import mobile.racemaster.progress.advancedBy
import mobile.racemaster.progress.encodeVector
import mobile.racemaster.progress.mergePages
import mobile.racemaster.progress.parseVector
import mobile.racemaster.progress.peerVectorFrom
import mobile.racemaster.race.RaceRepository
import mobile.racemaster.race.isRaceStale
import mobile.racemaster.serversync.AvailableRace
import mobile.racemaster.serversync.MuleSyncClient
import mobile.racemaster.serversync.ServerRequestException
import mobile.racemaster.serversync.formatServerTimestamp
import mobile.racemaster.settings.SettingsRepository

private const val TAG = "MuleRepository"

// See MuleRepository.storeRecordsFromLocalPush's own doc. Distinct from
// LocalHttpServer's WEB_APP_WIFI_TARGET_ID — that one names the web app as a SINK (something an
// ack confirms data reached); this names it as a pulled-records SOURCE (something that pushed new
// data in), a different PulledRecordEntity identity even though both ultimately mean "the
// racemaster web app, talking to this exact phone."
private const val LOCAL_PUSH_SOURCE_DEVICE_ID = "racemaster-web-local"

// deviceName comes from the entity's own column, not the decoded record — SyncRecord itself
// carries no per-line device name (see its own doc). syncedToLabel mirrors a local race's own
// LineSyncEntity.targetName (see PulledRecordEntity.syncedTargetName's own doc) so a pulled
// record's "Synced to: X" tag matches a local race's exactly, not just a bare color.
data class PulledRecordDisplay(val record: SyncRecord, val deviceName: String, val syncedAtMillis: Long?, val syncedToLabel: String?)

/**
 * Orchestrates Mule Mode: pulling records from genuinely different nearby Time/Bibs phones
 * over BLE (via [MulePullClient]) into a local inbox, and pushing that inbox — plus this
 * device's own history, built fresh on demand rather than staged anywhere (see
 * [pushToServer]'s own doc) — on to the racemaster server over HTTP (via [MuleSyncClient])
 * once logged in — each race label's records land under that race's own folder server-side
 * (`mobile/<user>/<race label>/`), no target dataset needs picking. Mule can lock onto one
 * Bibs device and one Time device at once — either independently, or both together (the
 * caller is responsible for checking their race labels match; see
 * [mobile.racemaster.mule.MuleModeViewModel]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MuleRepository(
    private val pulledRecordDao: PulledRecordDao,
    private val settingsRepository: SettingsRepository,
    private val pullClient: MulePullClient,
    private val syncClient: MuleSyncClient,
    private val raceRepository: RaceRepository,
    private val knownDeviceDao: KnownDeviceDao,
    private val bluetoothStateRepository: BluetoothStateRepository,
    private val announcedRaceRepository: AnnouncedRaceRepository,
) {
    private val json = Json { ignoreUnknownKeys = true }

    // Combines what's genuinely pulled from other devices (pulled_records) with this device's
    // own outstanding history (RaceRepository's own device-wide aggregates) — see
    // pushToServer's own doc for why self is no longer staged in pulled_records at all, and
    // hence why that table alone can no longer answer "how much is left to sync" on its own.
    val unsyncedCount: Flow<Int> = combine(
        pulledRecordDao.observeUnsyncedCount(),
        raceRepository.unsyncedHistoryCountAcrossAllRaces,
    ) { pulled, self -> pulled + self }
    val lastSyncedAtMillis: Flow<Long?> = combine(
        pulledRecordDao.observeLastSyncedAtMillis(),
        raceRepository.lastHistorySyncedAtMillisAcrossAllRaces,
    ) { pulled, self -> maxOfNullable(pulled, self) }
    val isLoggedIn: Flow<Boolean> = settingsRepository.authToken.map { it != null }
    val autoSyncStopped: Flow<Boolean> = settingsRepository.autoSyncStopped
    val bluetoothOff: Flow<Boolean> = settingsRepository.bluetoothOff
    val serverSyncOff: Flow<Boolean> = settingsRepository.serverSyncOff
    val peerSyncOff: Flow<Boolean> = settingsRepository.peerSyncOff

    val sourceSummaries: Flow<List<PulledSourceSummary>> = pulledRecordDao.observeSourceSummaries()
    val tombstonedSources: Flow<Set<Pair<String, String>>> = pulledRecordDao.observeTombstonedSources()
        .map { keys -> keys.map { it.sourceDeviceId to it.sourceRaceLabel }.toSet() }
    val deviceName: Flow<String?> = settingsRepository.deviceName

    // Distinct from lastSyncedAtMillis above, which is really "last time anything was
    // sink-confirmed" and bumps on a BLE ack from a web-app/mule sink just as much as on an
    // actual HTTP push — too conflated to answer "is this phone still successfully talking to
    // the server" on its own (confirmed as a source of confusion: a device could look "synced"
    // purely from BLE relay confirmations while its own server connection had been broken for
    // hours). Set at the end of every pushToServer() call that returns normally having actually asked
    // the server about a race (even with nothing new to send — a no-op reconcile still proves the
    // server round trip itself succeeded; a call that skipped every quiet race proves nothing), so Mule Mode can show this as its own plain "last push to server" timestamp.
    // In-memory only (unlike lastSyncedAtMillis, which is DB-backed) — this is a liveness signal
    // for the current process, not sync history worth persisting across restarts.
    private val lastPushAttemptAtMillisFlow = MutableStateFlow<Long?>(null)

    // When pushToServer() last asked the server about each race label, for the quiet-race backstop there.
    private val lastServerCheckAtMillisByLabel = java.util.concurrent.ConcurrentHashMap<String, Long>()
    val lastPushAttemptAtMillis: StateFlow<Long?> = lastPushAttemptAtMillisFlow.asStateFlow()

    // Exposed for Race History to show a *Mule-pulled* source as "too old, no longer checked
    // against the server" — see PulledRecordDao.RaceLabelActivity's own doc for why this is
    // scoped to genuinely-pulled-from-others data only; a local race's own staleness uses
    // RaceRepository.observeLastActivityAtMillis instead.
    val raceStaleAfterDays: Flow<Int> = settingsRepository.raceStaleAfterDays
    val raceLabelLastTouchedAtMillis: Flow<Map<String, Long>> = pulledRecordDao.observeLastTouchedByRaceLabel()
        .map { rows -> rows.associate { it.sourceRaceLabel to it.lastTouchedAtMillis } }

    // See PulledRecordDao.deleteForSource's own doc for why this is always safe to offer,
    // unlike deleting a local race.
    suspend fun deleteSource(sourceRaceLabel: String, sourceDeviceId: String) {
        pulledRecordDao.deleteForSource(sourceRaceLabel, sourceDeviceId)
    }

    fun observeRecordsForSource(sourceRaceLabel: String, sourceDeviceId: String): Flow<List<PulledRecordDisplay>> =
        pulledRecordDao.observeForSource(sourceRaceLabel, sourceDeviceId)
            .map { entities ->
                entities.map {
                    PulledRecordDisplay(json.decodeFromString(it.payloadJson), it.deviceName, it.syncedAtMillis, it.syncedTargetName)
                }
            }

    fun scanForDevices(): Flow<AdvertisementDto> = pullClient.scanForDevices()


    /** See [MulePullClient.scanForMules]'s own doc. */
    fun scanForMules(): Flow<AdvertisementDto> = pullClient.scanForMules()

    /** See [MulePullClient.scanForAdvertisements]'s own doc — the unfiltered counterpart to
     *  [scanForDevices], for a beacon-detection consumer that isn't looking for other
     *  RaceMaster phones at all. */
    fun scanForAdvertisements(): Flow<AdvertisementDto> = pullClient.scanForAdvertisements()

    // See MulePullClient.decodeAdvertisedIdentity's own doc — a cheap, no-connect-required
    // hint used by MuleSyncEngine to decide whether readDeviceInfo below is even worth
    // attempting on a given tick.
    fun decodeAdvertisedIdentity(advertisement: AdvertisementDto): MuleGattProfile.AdvertisedIdentity? =
        pullClient.decodeAdvertisedIdentity(advertisement)

    // See MulePullClient.setLowLatencyScanning's own doc — each caller registers its own want under
    // its own [owner] name, and the scan runs at full duty while any owner has one.
    fun setLowLatencyScanning(owner: String, lowLatency: Boolean) = pullClient.setLowLatencyScanning(owner, lowLatency)

    // [sourceDeviceId]/[sourceRaceLabel], when this source has already been resolved at least
    // once before, let this same connection also deliver any sink confirmation already owed to
    // it — see MulePullClient.readDeviceInfo's own doc for why piggybacking onto a connection
    // already being made for this refresh, rather than a separate relayConfirmationOnly-style
    // reconnect moments later, is what makes that delivery reliable rather than a
    // 100%-reproducible failure against a real device. Harmless, self-correcting redundancy on
    // a tick where pullFrom also ends up running afterward and delivers the same confirmation
    // again via its own ack — nothing is left to redeliver by the next tick either way.
    suspend fun readDeviceInfo(
        advertisement: AdvertisementDto,
        sourceDeviceId: String? = null,
        sourceRaceLabel: String? = null,
        // Progress this Mule already holds (from a BLE delivery or a direct server fetch — see
        // ProgressRepository) that it should propagate on to whoever's on the other end of this
        // connection, piggybacked exactly like the sink confirmation above — see
        // MulePullClient.readDeviceInfo's own progressToDeliver doc for why.
        // Forwarded straight through; both null (the default) is a no-op, same as
        // sinkConfirmedOrigins ending up empty above.
        progressToDeliver: HeldProgress? = null,
        // Forwarded straight through to MulePullClient.readDeviceInfo's own param of the same
        // name — see its own doc. A no-op default, same as that one, for the common case (no
        // caller cares, or sinkConfirmedOrigins ends up empty so it never fires anyway).
        onAckFailure: suspend (String) -> Unit = {},
        // Same idea as onAckFailure, for the progress-delivery write.
        onProgressDeliveryFailure: suspend (String) -> Unit = {},
        // Forwarded to MulePullClient.readDeviceInfo — see its own doc.
        onProgressSending: (sent: Int, total: Int) -> Unit = { _, _ -> },
        // Forwarded to MulePullClient.readDeviceInfo — see its own doc.
        freshAdvertisement: suspend () -> AdvertisementDto? = { null },
        // Forwarded to MulePullClient.readDeviceInfo — see its own doc.
        onDialed: (AdvertisementDto) -> Unit = {},
        // Forwarded to MulePullClient.readDeviceInfo — see its own doc.
        reuseWindow: kotlin.time.Duration = MulePullClient.DEFAULT_REUSE_WINDOW,
    ): DeviceInfo {
        val sinkConfirmedOrigins = if (sourceDeviceId != null && sourceRaceLabel != null) {
            val lineNumbers = pulledRecordDao.getUnrelayedSinkConfirmedLineNumbersForSource(sourceDeviceId, sourceRaceLabel)
            if (lineNumbers.isEmpty()) emptyList() else listOf(AckedOrigin(sourceDeviceId, sourceRaceLabel, lineNumbers))
        } else {
            emptyList()
        }
        if (sinkConfirmedOrigins.isEmpty() && progressToDeliver == null) {
            val info = pullClient.readDeviceInfo(advertisement, freshAdvertisement = freshAdvertisement, onDialed = onDialed, reuseWindow = reuseWindow)
            // See BluetoothStateRepository.recordPolled's own doc — this device acting as the
            // central here is the other half of the "any successful BT transaction" signal that
            // function's one other call site (PeripheralSyncService, the peripheral/served side)
            // can't see on its own.
            bluetoothStateRepository.recordPolled()
            return info
        }
        val myDeviceId = settingsRepository.getOrCreateDeviceId()
        val myDeviceName = settingsRepository.getOrCreateDeviceName()
        val info = pullClient.readDeviceInfo(
            advertisement,
            myDeviceId,
            myDeviceName,
            sinkConfirmedOrigins,
            progressToDeliver = progressToDeliver,
            onConfirmationsRelayed = { relayedOrigins ->
                for (origin in relayedOrigins) {
                    if (origin.originDeviceId == null || origin.originRaceLabel == null) continue
                    pulledRecordDao.markConfirmationRelayed(origin.originDeviceId, origin.originRaceLabel, origin.lineNumbers, System.currentTimeMillis())
                }
            },
            onAckFailure = onAckFailure,
            onProgressDeliveryFailure = onProgressDeliveryFailure,
            peerProgress = peerProgressMemory,
            onProgressSending = onProgressSending,
            freshAdvertisement = freshAdvertisement,
            onDialed = onDialed,
            reuseWindow = reuseWindow,
        )
        bluetoothStateRepository.recordPolled()
        return info
    }

    // See MulePullClient.pullRelayManifest's own doc — a separate, chunked fetch of a peer's
    // full relay manifest, only worth calling once readDeviceInfo has shown relayCount > 0.
    suspend fun pullRelayManifest(advertisement: AdvertisementDto): List<RelayManifestEntry> = pullClient.pullRelayManifest(advertisement)

    /** See [MulePullClient.releaseHeldLink]. */
    suspend fun releaseHeldLink(address: String) = pullClient.releaseHeldLink(address)

    // Phase 3: hands [pieces] — a held targeted envelope already split into Bluetooth-sized pages, see
    // chunkEnvelope — off to whoever's on the other end of [advertisement], each tagged for
    // [targetDeviceId]. See MulePullClient.deliverTargetedProgress's own doc for the connection this
    // opens and what it returns, and MuleSyncEngine's own call sites for how the caller already
    // knows this connection is either directly with the target or with a peer proven (via its own
    // relay manifest) to be able to reach it. Deliberately bypasses readDeviceInfo's own
    // progressToDeliver/shouldDeliverProgress raceLabel-match gate entirely: this delivery is
    // already addressed by device id, not race identity (see TODO.md's phase-3 "targeting model"
    // decision — a device's self-reported raceLabel is exactly the thing that can't be trusted
    // here). Stamps [targetDeviceId] onto every piece itself (overwriting whatever it already
    // carried — a forwarding hop always addresses the next leg explicitly, never trusts an
    // upstream sender's own copy of this field to already be correct for THIS hop).
    suspend fun deliverTargetedProgress(
        advertisement: AdvertisementDto,
        targetDeviceId: String,
        pieces: List<ProgressPayload>,
        onPieceDelivered: (delivered: Int) -> Unit = {},
    ): Int =
        pullClient.deliverTargetedProgress(advertisement, pieces.map { it.copy(targetDeviceId = targetDeviceId) }, onPieceDelivered)

    // What each peer last reported as its progress vector in DeviceInfo, keyed by device id + race
    // label — what this Mule offers a web app that can only reach the peer through it (see
    // RelayManifestEntry.progressVector). It is a hint that the next DeviceInfo read of the peer
    // replaces. The race label in the key means a new race never inherits an old race's position.
    // It is saved (see [persistPeerVectors]) because a Mule that restarted with none would report no
    // vector, and a web app with none sends the peer's whole log again; an entry not touched for
    // raceStaleAfterDays is dropped at load, so phones switched on days later for a new race start clean
    // (the same cutoff as the relay manifest and the relay inbox). Loaded on first use, blocking that
    // caller for one small DataStore read: the callers are the engine and the local server's request
    // threads, never the main thread.
    private val peerProgressVectors = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val peerVectorTouchedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val peerVectorsLoaded: Unit by lazy {
        runBlocking(Dispatchers.IO) {
            val maxAgeDays = settingsRepository.raceStaleAfterDays.first()
            val saved = settingsRepository.loadPeerProgressVectors()
                ?.let { runCatching { json.decodeFromString<Map<String, SavedPeerVector>>(it) }.getOrNull() }
                .orEmpty()
            for ((key, entry) in saved) {
                if (isRaceStale(entry.touchedAtMillis, maxAgeDays)) continue
                peerProgressVectors[key] = entry.vector
                peerVectorTouchedAt[key] = entry.touchedAtMillis
            }
        }
    }

    @kotlinx.serialization.Serializable
    private data class SavedPeerVector(val vector: String, val touchedAtMillis: Long)

    private fun rememberPeerVector(key: String, vector: String) {
        peerVectorsLoaded
        peerProgressVectors[key] = vector
        peerVectorTouchedAt[key] = System.currentTimeMillis()
    }

    // Writes are requested often (every visit) and only the latest state matters, so requests are
    // conflated and the writer waits between saves.
    private val persistRequests = Channel<Unit>(Channel.CONFLATED)
    private val persistScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        persistScope.launch {
            for (request in persistRequests) {
                runCatching {
                    val now = System.currentTimeMillis()
                    val snapshot = peerProgressVectors.mapValues { (key, vector) -> SavedPeerVector(vector, peerVectorTouchedAt[key] ?: now) }
                    settingsRepository.savePeerProgressVectors(json.encodeToString(snapshot))
                }.onFailure { Log.w("MuleRepository", "could not save the peer progress vectors", it) }
                delay(MuleTuning.PEER_VECTOR_SAVE_INTERVAL)
            }
        }
    }

    private fun persistPeerVectors() {
        persistRequests.trySend(Unit)
    }

    // A report cut at the author cap keeps what we remembered of the authors it left out (see
    // [peerVectorFrom]); this is also what each visit pages from, so a peer holding a fourth author
    // is not sent that author's pages again on every visit.
    fun recordPeerProgressVector(deviceId: String, raceLabel: String, vector: String): ProgressVector {
        val key = "$deviceId|$raceLabel"
        peerVectorsLoaded
        val merged = peerVectorFrom(parseVector(vector), parseVector(peerProgressVectors[key].orEmpty()))
        rememberPeerVector(key, encodeVector(merged))
        persistPeerVectors()
        return merged
    }

    private val peerProgressMemory = object : PeerProgressMemory {
        override fun reported(info: DeviceInfo): ProgressVector =
            recordPeerProgressVector(info.deviceId, info.raceLabel, info.progressVector)
        override fun delivered(info: DeviceInfo, vector: ProgressVector) {
            rememberPeerVector("${info.deviceId}|${info.raceLabel}", encodeVector(vector))
            persistPeerVectors()
        }
    }

    // After pages were written towards [deviceId] (to it, or to a peer that forwards for it), move
    // what is remembered of it up to match. Without this the vector offered to the web app stays at
    // the peer's last DeviceInfo read, so every web-app push re-sends the same records, this Mule
    // hands the same 500 on again, and the cycle repeats until the peer is next read directly. If
    // the pages never get there, that read replaces this with the peer's own word. Nothing is
    // remembered for a peer never read, so nothing is invented for one.
    fun recordPeerProgressDelivered(deviceId: String, pages: List<ProgressPage>) {
        val prefix = "$deviceId|"
        peerVectorsLoaded
        for ((key, text) in peerProgressVectors.entries.toList()) {
            if (key.startsWith(prefix)) rememberPeerVector(key, encodeVector(advancedBy(parseVector(text), pages)))
        }
        persistPeerVectors()
    }

    /** What is remembered of [deviceId]'s progress across every race label held for it, the highest line
     *  per author, or null if nothing is. For a caller that holds progress addressed to the device but
     *  not the race label (the relay inbox). */
    fun peerProgressVectorFor(deviceId: String): ProgressVector? {
        peerVectorsLoaded
        val prefix = "$deviceId|"
        val vectors = peerProgressVectors.filterKeys { it.startsWith(prefix) }.values.map { parseVector(it) }
        if (vectors.isEmpty()) return null
        return vectors.flatMap { it.entries }.groupBy({ it.key }, { it.value }).mapValues { (_, lines) -> lines.max() }
    }

    fun peerProgressVector(deviceId: String, raceLabel: String): String? {
        peerVectorsLoaded
        return peerProgressVectors["$deviceId|$raceLabel"]
    }

    // The durable "seen devices" roster — see KnownDeviceEntity's own doc for how this differs
    // from MuleSyncEngine's own in-memory discoveredFlow.
    val knownDevices: Flow<List<KnownDeviceEntity>> = knownDeviceDao.observeAll()

    // Called from MuleSyncEngine.mergeDeviceInfo on every successful GATT resolve — a blank
    // deviceName would only ever come from a device mid-setup that hasn't picked one yet (see
    // MuleSyncEngine.selfDevice's own handling of that same case), not worth cluttering this
    // list with.
    suspend fun recordDeviceSeen(deviceId: String, deviceName: String) {
        if (deviceName.isBlank()) return
        knownDeviceDao.upsert(KnownDeviceEntity(deviceId, deviceName, System.currentTimeMillis()))
    }

    // "Forget" — see MuleSyncEngine.forgetDevice's own doc for the full picture (the live
    // discoveredFlow/relayFlow purge happens there; this clears the persisted state). Drops the
    // roster entry AND this device's relayed copies in pulled_records: those rows are what the
    // relay manifest is built from, so leaving them made a forgotten phone still count in the
    // web app's "mule · N" (and in DeviceInfo.relayCount) and still be offered to every sink.
    // Rows not yet delivered anywhere are lost if the device is out of reach (the operator asked
    // to forget it); if it is still around the next pull re-fetches its whole history. Always safe
    // to call with a raw BLE address that was never actually resolved/upserted (see
    // KnownDeviceDao.delete's own doc) — forgetting a still-unresolved "Discovering…" ghost is
    // exactly the case this needs to be a harmless no-op for.
    suspend fun forgetKnownDevice(deviceId: String) {
        knownDeviceDao.delete(deviceId)
        pulledRecordDao.deleteForDevice(deviceId)
    }

    // Lets MuleSyncEngine self-loop-guard a relay manifest entry (never pull my own data back
    // from a mule that happens to be relaying it) without reaching into SettingsRepository
    // directly.
    suspend fun myDeviceId(): String = settingsRepository.getOrCreateDeviceId()

    // Answers a mule-to-mule relay pull request — the pulled-inbox equivalent of
    // RaceRepository.getHistorySinceLineNumber, called from PeripheralSyncService.streamRelayedRecords
    // when a neighbor asks for a specific origin's data rather than this device's own race.
    suspend fun relayedRecordsSince(sourceDeviceId: String, sourceRaceLabel: String, sinceLineNumber: Long): List<SyncRecord> =
        pulledRecordDao.getRecordsSince(sourceDeviceId, sourceRaceLabel, sinceLineNumber).mapNotNull { decodeSyncRecord(it, json) }

    // The BLE-ack counterpart to pushToServer's own confirmed-via-status-check marking — lets a
    // relayed pulled_records row be recognized as sink-confirmed the moment a downstream device
    // says so (PeripheralSyncService.markSynced), rather than only ever learning that from this
    // device's own next server push. Deliberately no orange/"relayed onward" state for
    // pulled_records rows (unlike a local race's own LineSyncEntity) — Mule Source Detail stays
    // plain red/green, so a plain (not yet sink-confirmed) relay ack needs no write here at all;
    // only genuinely sink-confirmed uuids are ever passed to this. Safe to call with uuids that
    // don't belong to this device's own pulled_records inbox at all (e.g. they're actually this
    // device's own directly-recorded lines) — see PeripheralSyncService.markSynced's own doc for
    // why that's always a harmless no-op rather than needing to be filtered out first.
    suspend fun markRelayedRecordsSynced(sourceDeviceId: String, sourceRaceLabel: String, lineNumbers: List<Long>, targetName: String) {
        if (lineNumbers.isEmpty()) return
        pulledRecordDao.markSynced(sourceDeviceId, sourceRaceLabel, lineNumbers, System.currentTimeMillis(), targetName)
        lastRelayedAckAtMillis = System.currentTimeMillis()
        _confirmationOwed.tryEmit(Unit)
    }

    // When the web app last acked relayed rows (see markRelayedRecordsSynced): it is evidently there to confirm.
    @Volatile
    private var lastRelayedAckAtMillis: Long = 0L

    /** Whether a sink is likely to confirm rows pulled now, soon enough to be worth waiting for: the server (sync
     *  on and logged in) or a web app that acked in the last 30 s. A visit holds its link for the confirmation
     *  only then (see [MuleTuning.SINK_CONFIRMATION_WAIT]). */
    suspend fun sinkLikelyToConfirm(): Boolean =
        (!serverSyncOff.first() && isLoggedIn.first()) || System.currentTimeMillis() - lastRelayedAckAtMillis < 30_000L

    private val _confirmationOwed = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )

    /** Emits when a sink (the web app) has just confirmed relayed rows, so a confirmation is now owed to the
     *  phone they came from. [MuleSyncEngine] revisits that phone at once instead of waiting for its timer. */
    val confirmationOwed: kotlinx.coroutines.flow.SharedFlow<Unit> = _confirmationOwed

    // Used by LocalHttpServer's own backfillRelayAck. Inclusive of sinceLineNumber itself.
    suspend fun unsyncedPulledLineNumbersUpTo(sourceDeviceId: String, sourceRaceLabel: String, sinceLineNumber: Long): List<Long> =
        pulledRecordDao.getUnsyncedLineNumbersUpTo(sourceDeviceId, sourceRaceLabel, sinceLineNumber)

    suspend fun setAutoSyncStopped(stopped: Boolean) {
        settingsRepository.setAutoSyncStopped(stopped)
    }

    suspend fun setBluetoothOff(off: Boolean) {
        settingsRepository.setBluetoothOff(off)
    }

    suspend fun setServerSyncOff(off: Boolean) {
        settingsRepository.setServerSyncOff(off)
    }

    suspend fun setPeerSyncOff(off: Boolean) {
        settingsRepository.setPeerSyncOff(off)
    }

    // The delta-sync cutoff for the next pull from this specific device/race — 0 (request
    // everything) if nothing's ever been pulled from it before.
    suspend fun lastPulledLineNumber(sourceDeviceId: String, sourceRaceLabel: String): Long =
        pulledRecordDao.getLastPulledLineNumber(sourceDeviceId, sourceRaceLabel) ?: 0

    // Lets MuleSyncEngine.pullAllVisibleDevices decide whether to reconnect to a source that has
    // no new lines to pull, purely to relay a sink confirmation it's already holding for that
    // source (see pullFrom's own doc on sinkConfirmedOrigins) — without this, a source that's
    // already fully pulled would never get told its data has since reached a sink, since the
    // normal delta-driven pull would never fire again for it.
    suspend fun hasSinkConfirmationToRelay(sourceDeviceId: String, sourceRaceLabel: String): Boolean =
        pulledRecordDao.getUnrelayedSinkConfirmedLineNumbersForSource(sourceDeviceId, sourceRaceLabel).isNotEmpty()

    // count starts at 0 and is only ever set from inside pullClient.pull()'s onReceived
    // callback — which runs (and must complete, storing the records) strictly before pull()
    // acks the peripheral. See MulePullClient.pull()'s doc for why that ordering matters.
    // [sourceDeviceName] comes from the same DeviceInfo read that already supplied
    // sourceRaceLabel/sourceDeviceId (see MuleSyncEngine.pullAllVisibleDevices) — SyncRecord
    // itself carries no per-line device name (see its own doc for why).
    //
    // [requestOriginDeviceId]/[requestOriginRaceLabel] are what turn this into a mule-to-mule
    // relay pull rather than a direct one: left null (the default), the wire request asks the
    // peer for its own race, exactly as before this parameter pair existed. Set, they ask the
    // peer to relay a specific RelayManifestEntry instead — [sourceDeviceId]/[sourceRaceLabel]
    // above must then be that entry's true origin (not the peer's own identity), which is what
    // keeps origin attribution intact across arbitrary hop depth once storePulledRecords writes
    // these rows. See MuleSyncEngine.pullAllVisibleDevices for the call site that sets these.
    suspend fun pullFrom(
        advertisement: AdvertisementDto,
        sourceRaceLabel: String,
        sourceDeviceId: String,
        sourceDeviceName: String,
        sinceLineNumber: Long,
        requestOriginDeviceId: String? = null,
        requestOriginRaceLabel: String? = null,
        // Caps this one request to that many of the source's earliest not-yet-pulled lines — see
        // PullRequest.maxRecords's own doc. Null asks for everything since [sinceLineNumber].
        maxRecords: Int? = null,
    ): Int {
        var count = 0
        val myDeviceId = settingsRepository.getOrCreateDeviceId()
        val myDeviceName = settingsRepository.getOrCreateDeviceName()
        // Piggybacked onto whatever ack this pull ends up sending (see MulePullClient.pull's
        // own doc) — everything already held for this exact source that's since become
        // sink-confirmed but not yet told back to it, so that confirmation keeps climbing back
        // toward wherever this source's data originally came from, one hop per sync tick — see
        // getUnrelayedSinkConfirmedLineNumbersForSource's own doc for why this is scoped to
        // unrelayed ones only (a bounded delta), and only trustworthy to mark relayed at all
        // because of PeripheralSyncService's deferred GATT response.
        val sinkConfirmedLineNumbers = pulledRecordDao.getUnrelayedSinkConfirmedLineNumbersForSource(sourceDeviceId, sourceRaceLabel)
        val sinkConfirmedOrigins = if (sinkConfirmedLineNumbers.isEmpty()) emptyList() else listOf(AckedOrigin(sourceDeviceId, sourceRaceLabel, sinkConfirmedLineNumbers))
        pullClient.pull(
            advertisement,
            myDeviceId,
            myDeviceName,
            sinceLineNumber,
            requestOriginDeviceId,
            requestOriginRaceLabel,
            sinkConfirmedOrigins,
            maxRecords = maxRecords,
            onReceived = { records ->
                count = storePulledRecords(sourceRaceLabel, sourceDeviceId, sourceDeviceName, records, direct = requestOriginDeviceId == null)
            },
            onConfirmationsRelayed = { relayedOrigins ->
                // Only retire the "needs relaying" flag once this confirmation has reached [sourceDeviceId] itself
                // (requestOriginDeviceId == null: a direct pull), not merely another mule relaying the same origin. The
                // sinkConfirmedOrigins are still included in a relay pull's ack so the intermediate mule can relay them
                // onward; this only gates whether *this* device stops re-offering them. See
                // docs/mule-sync-field-lessons.md, "A confirmation must reach its source".
                if (requestOriginDeviceId == null) {
                    for (origin in relayedOrigins) {
                        if (origin.originDeviceId == null || origin.originRaceLabel == null) continue
                        pulledRecordDao.markConfirmationRelayed(origin.originDeviceId, origin.originRaceLabel, origin.lineNumbers, System.currentTimeMillis())
                    }
                }
            },
        )
        return count
    }

    /** Thin passthrough to [MulePullClient.exchangePeerData] — see
     *  [mobile.racemaster.peersync.PeerSyncEngine]'s own doc for why peer-sync needs its own
     *  primitive separate from [pullFrom]/[pull]: that pair unconditionally stages whatever it
     *  receives into this device's own relay-to-server inbox (storePulledRecords ->
     *  PulledRecordEntity) — correct for an ordinary Mule pull, but not what peer-sync does
     *  itself: it merges into its own on-screen cache (reflect-only — see [mobile.racemaster.peersync.PeerRecordExchange]). See
     *  [MulePullClient.exchangePeerData]'s own doc, and
     *  [mobile.racemaster.peersync.PeerSyncEngine]'s for the central/peripheral role
     *  negotiation this belongs to. */
    suspend fun exchangePeerData(
        advertisement: AdvertisementDto,
        expectPeerPullData: Boolean,
        myLastLineNumber: Long,
        sinceByOrigin: Map<String, Long> = emptyMap(),
        mySyncedSinceMillis: Long = 0,
        myRecordsSince: suspend (sinceLineNumber: Long, since: PeerSince) -> List<SyncRecord>,
        onPeerRecordsReceived: suspend (List<SyncRecord>) -> Unit,
    ) {
        val myDeviceId = settingsRepository.getOrCreateDeviceId()
        val myDeviceName = settingsRepository.getOrCreateDeviceName()
        pullClient.exchangePeerData(
            advertisement, myDeviceId, myDeviceName, expectPeerPullData,
            myLastLineNumber, sinceByOrigin, mySyncedSinceMillis,
            myRecordsSince = myRecordsSince, onPeerRecordsReceived = onPeerRecordsReceived,
        )
    }

    private suspend fun storePulledRecords(
        sourceRaceLabel: String,
        sourceDeviceId: String,
        sourceDeviceName: String,
        records: List<SyncRecord>,
        // Pulled straight from the source device itself (not relayed via another mule) — its
        // current history is the truth, so the generation ordering below never refuses it.
        direct: Boolean,
        // Told how many of [records] were stored as new (the rest were already held), for callers
        // that report what a transfer added. The returned count stays "records received".
        onInserted: (Int) -> Unit = {},
    ): Int {
        if (records.isEmpty()) return 0
        // A "NewRace" marker anywhere in this freshly-pulled batch (see HistoryAction.NEW_RACE's
        // own doc) means the source's race identity was just reset — whatever we already have
        // cached for this exact (sourceDeviceId, sourceRaceLabel) pair is from a different,
        // since-superseded race that merely reused the same label, and must be wiped before the
        // fresh batch (marker included) is stored, not merged with it. Reuses
        // deleteForSource — the same function already backing the manual "delete Mule source" UI
        // action (see MuleRepository.deleteSource) — nothing is actually lost here: the batch
        // that triggered the wipe is inserted immediately after in this same call. No separate
        // cursor reset is needed afterward, unlike the web app's own persisted localStorage
        // cursor — lastPulledLineNumber here is derived fresh from PulledRecordEntity's own
        // current contents each time, so wiping the table alone is self-correcting.
        val newRace = records.firstOrNull { it.action == "NewRace" }
        val heldNewRace = pulledRecordDao.getFirstForSource(sourceDeviceId, sourceRaceLabel)
            ?.let { runCatching { json.decodeFromString<SyncRecord>(it.payloadJson) }.getOrNull() }
            ?.takeIf { it.action == "NewRace" }
        var generation = classifyPulledBatch(heldNewRace, newRace)
        // An older generation than the one held (a copy another mule pulled before the source
        // deleted or recreated its race), or plain deltas against a deletion tombstone: refused,
        // so it can't overwrite the newer data and get relayed or pushed on — unless it came
        // straight from the device, which is never stale about itself. Then a batch with its
        // NewRace replaces what's held; one without (only the lines past a cursor that described
        // what's held, e.g. a tombstone this device has since been adopted over) clears the held
        // copy so the next pull starts from scratch and brings the NewRace with it.
        if (generation == PulledGeneration.SUPERSEDED && direct) {
            if (newRace == null) {
                pulledRecordDao.deleteForSource(sourceRaceLabel, sourceDeviceId)
                return 0
            }
            generation = PulledGeneration.FRESH
        }
        if (generation == PulledGeneration.SUPERSEDED) return 0
        if (newRace != null && generation == PulledGeneration.FRESH) {
            pulledRecordDao.deleteForSource(sourceRaceLabel, sourceDeviceId)
            // The same NewRace marker (same lineNumber and timestamp) already held under a
            // DIFFERENT label for this device means the device was adopted into a new label
            // (RaceRepository.adoptRaceIdentity) and is re-sending that same history under it —
            // the old-label copy would otherwise keep being pushed to the old server folder,
            // resurrecting the device file the web app removes once the adoption has landed.
            val candidates = pulledRecordDao.getAtLineNumberUnderOtherLabels(sourceDeviceId, sourceRaceLabel, newRace.lineNumber)
            for (oldLabel in relabeledSourceLabels(candidates, newRace, json)) pulledRecordDao.deleteForSource(oldLabel, sourceDeviceId)
        }
        val now = System.currentTimeMillis()
        val inserted = pulledRecordDao.insertAll(
            records.map { record ->
                PulledRecordEntity(
                    sourceDeviceId = sourceDeviceId,
                    sourceRaceLabel = sourceRaceLabel,
                    lineNumber = record.lineNumber,
                    deviceName = sourceDeviceName,
                    payloadJson = json.encodeToString(record),
                    pulledAtMillis = now,
                )
            },
        )
        onInserted(inserted.count { it != -1L })
        return records.size
    }

    /** Called by the new local HTTP server (see
     *  [mobile.racemaster.localserver.LocalHttpServer]) when the web app pushes records
     *  into this phone over its WiFi bridge rather than this phone pulling them from a BLE
     *  peripheral — the local-WiFi twin of [storePulledRecords]'s own BLE call site. Lands in
     *  the exact same pulled-records inbox, under [raceLabel] (this device's own active race,
     *  not a genuinely different device's), so [pushToServer] relays it to the remote server on
     *  its own next cycle exactly like any other Mule-pulled data — see TODO.md's own "Mule mode
     *  tweak" plan for why nothing further needs to change for that half. `direct = true`: this
     *  came straight from the pushing party (the web app) itself, never relayed through another
     *  mule, so generation ordering never has reason to refuse it. */
    suspend fun storeRecordsFromLocalPush(
        raceLabel: String,
        deviceName: String,
        records: List<SyncRecord>,
        onInserted: (Int) -> Unit = {},
    ): Int =
        storePulledRecords(
            sourceRaceLabel = raceLabel,
            sourceDeviceId = LOCAL_PUSH_SOURCE_DEVICE_ID,
            sourceDeviceName = deviceName,
            records = records,
            direct = true,
            onInserted = onInserted,
        )

    /** Startup cleanup of what an earlier build left behind: peer sync used to stage the paired phone's rows as a source of its own
     *  (`<author>~via~<holder>`), which showed up as a device and was pushed upstream. Remove in a later release. */
    suspend fun purgeViaLeftovers() {
        pulledRecordDao.deleteViaSources()
        knownDeviceDao.deleteViaDevices()
    }

    suspend fun login(baseUrl: String, username: String, password: String) {
        val normalizedUrl = normalizeBaseUrl(baseUrl)
        val response = syncClient.login(normalizedUrl, username, password)
        settingsRepository.setServerSession(normalizedUrl, response.token, response.username)
    }

    // pushToServer's own last-resort recovery from a 401/403 — see ServerRequestException's own
    // doc for the field report this exists to fix: a server-side session reset (this app's dev
    // server rebuilding sessions.txt from a remote pull, in the confirmed case, but any restart
    // that happens to drop an old token would do the same) invalidates every already-logged-in
    // phone's saved token, with nothing on the phone itself wrong at all. Reaches for
    // SettingsRepository.serverCredentialHistory — most-recent-first, so the first entry for
    // this exact baseUrl is whatever this phone last actually typed and submitted here — rather
    // than needing a separately-tracked "current username" this repository has never kept.
    // Deliberately swallows every failure into a plain null (no saved credentials for this URL,
    // or they no longer work either — e.g. the password itself changed server-side) rather than
    // throwing a second, more confusing exception from in here: either way, the caller's own
    // original ServerRequestException is what should actually reach the operator.
    private suspend fun reauthenticate(baseUrl: String): String? {
        val credential = settingsRepository.serverCredentialHistory.first()
            .firstOrNull { normalizeBaseUrl(it.url) == baseUrl } ?: return null
        return runCatching { syncClient.login(baseUrl, credential.username, credential.password) }
            .onSuccess { settingsRepository.setServerSession(baseUrl, it.token, it.username) }
            .getOrNull()?.token
    }

    // See SettingsRepository.clearServerSession's own doc.
    suspend fun clearServerSession() {
        settingsRepository.clearServerSession()
    }

    // Defaults to https:// when the operator doesn't type a scheme — real deployments
    // (including racemaster's own, behind Traefik) serve over TLS, and Android blocks
    // cleartext HTTP by default (targetSdk 28+), so a bare hostname must resolve to https,
    // not silently become http and fail with a cryptic "Cleartext HTTP traffic ... not
    // permitted" exception. An explicit http:// (e.g. a local dev server) is left as-is.
    private fun normalizeBaseUrl(input: String): String {
        val trimmed = input.trim().trimEnd('/')
        return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) trimmed else "https://$trimmed"
    }

    /** Announces a freshly set-up race to the server immediately, called once from Setup Race
     *  right after [RaceRepository.recordModeStart] has written its own local
     *  LOCATION+MODE_START marker pair (see TODO.md's phase 1: "the device file is written to
     *  the server ... as soon as setup is complete"). A plain [pushToServer] call is now
     *  sufficient — it used to need bypassing entirely (an explicit empty-record push) because
     *  its own staleness rule skips any race with no activity at all, which a brand-new race
     *  always was; now that the marker pair itself counts as real activity
     *  ([RaceRepository.observeLastActivityAtMillis] is raceId-scoped, not mode-scoped, so it
     *  sees these rows like any other), the race no longer gets skipped, and [pushToServer]'s own
     *  existing logic pushes them through exactly the way every real record's is. A no-op
     *  (silently swallowed, never thrown) when not logged in or when the push itself fails — the
     *  phone may be offline at setup time, in which case the ordinary [pushToServer] loop will
     *  pick this race up on its own once reachable, same as always. */
    suspend fun announceRaceSetup() {
        runCatching { pushToServer() }
    }

    /** The web app's adoption of [deviceName] (pushing under [raceLabel]) into a real race, per
     *  the server's adoption marker in this login's own folder — see [MuleSyncClient.getAdoption].
     *  Null when not adopted, not logged in, or unreachable (best effort, polled again later). */
    suspend fun adoptionFor(raceLabel: String, deviceName: String): String? {
        val baseUrl = settingsRepository.serverBaseUrl.first() ?: return null
        val token = settingsRepository.authToken.first() ?: return null
        return runCatching { syncClient.getAdoption(baseUrl, token, raceLabel, deviceName) }.getOrNull()
    }

    /** Writes the server's adoption marker on behalf of a web app that reached this device over
     *  Bluetooth but not the server — see [MuleSyncClient.postAdoption]. Best effort. */
    suspend fun writeAdoptionOnBehalf(fromRaceLabel: String, deviceName: String, targetRaceLabel: String) {
        val baseUrl = settingsRepository.serverBaseUrl.first() ?: return
        val token = settingsRepository.authToken.first() ?: return
        runCatching { syncClient.postAdoption(baseUrl, token, fromRaceLabel, deviceName, targetRaceLabel) }
            .onFailure { Log.w(TAG, "adoption write on behalf failed: $fromRaceLabel/$deviceName -> $targetRaceLabel", it) }
    }

    /** Server-side progress for [raceLabel] as a targeted-delivery payload body — used by a mule
     *  relaying an adoption to a Bluetooth-only peer (see MuleSyncEngine's own adoption poll). An
     *  empty payload (adoption only) when there's none yet or the server isn't reachable. [since] is
     *  the vector of a copy of this race already queued for that peer: the server then returns only
     *  pages past it (merged into the queued copy by [ProgressRepository.cacheTargetedProgress])
     *  instead of the whole log again on every poll, and null here means the server confirmed there's
     *  nothing newer — nothing to queue. Pages are fetched a server page at a time, advancing the
     *  vector, up to [ProgressTuning.SERVER_FETCH_MAX_ROUNDS]; what is not reached is fetched on a
     *  later poll, from the then-queued copy. */
    suspend fun progressPayloadFor(raceLabel: String, since: ProgressVector = emptyMap()): ProgressPayload? {
        val baseUrl = settingsRepository.serverBaseUrl.first() ?: return ProgressPayload()
        val token = settingsRepository.authToken.first() ?: return ProgressPayload()
        var pages = emptyList<ProgressPage>()
        var vector = since
        var more = false
        for (round in 0 until ProgressTuning.SERVER_FETCH_MAX_ROUNDS) {
            val response = runCatching { syncClient.getProgressPages(baseUrl, token, raceLabel, encodeVector(vector)) }.getOrNull() ?: break
            if (response.pages.isEmpty()) { more = false; break }
            pages = mergePages(pages, response.pages)
            vector = vector + response.pages.associate { it.author to it.upTo }
            more = response.more
            if (!more) break
        }
        return when {
            pages.isNotEmpty() -> ProgressPayload(pages = pages, more = more)
            since.isEmpty() -> ProgressPayload()   // nothing on the server yet: the adoption signal alone
            else -> null                            // nothing newer than what is already queued
        }
    }

    /** Setup Race's own online branch — races this owner has recent server-side progress for,
     *  within [maxAgeDays] (see [SettingsRepository.raceStaleAfterDays]), for the operator to
     *  pick from instead of typing a name manually. Merged with [availableRacesFromMule] — every
     *  race label this phone has directly pulled from a genuinely different device over BLE —
     *  so the picker still has something to offer with [SettingsRepository.serverSyncOff] set or
     *  the server plain unreachable: with sync off, a Mule phone is meant to be totally reliant
     *  on the BLE path for both directions of data (see [MuleSyncEngine.startProgressPollLoop]'s
     *  own matching gate on the push/poll side), so the server is never even contacted here in
     *  that case — [availableRacesFromMule] alone is returned, no network attempt at all. A
     *  server-side entry always wins over a same-label Mule one in the merge (see
     *  [mergeAvailableRaces]) since it alone carries a real raceName/date; a Mule-only entry
     *  carries just the bare label, which [AvailableRacesDialog] already renders fine (falls
     *  back to showing the label twice when raceName is blank). */
    suspend fun getAvailableRaces(maxAgeDays: Int): List<AvailableRace> {
        val muleRaces = availableRacesFromMule()
        if (settingsRepository.serverSyncOff.first()) return muleRaces
        val baseUrl = settingsRepository.serverBaseUrl.first() ?: return muleRaces
        var token = settingsRepository.authToken.first() ?: return muleRaces
        val serverRaces = try {
            syncClient.getAvailableRaces(baseUrl, token, maxAgeDays)
        } catch (e: ServerRequestException) {
            if (e.statusCode != 401 && e.statusCode != 403) {
                null
            } else {
                token = reauthenticate(baseUrl) ?: return muleRaces
                runCatching { syncClient.getAvailableRaces(baseUrl, token, maxAgeDays) }.getOrNull()
            }
        } catch (_: Exception) {
            null
        }
        if (serverRaces != null) announcedRaceRepository.recordServerRaces(serverRaces)
        return mergeAvailableRaces(serverRaces.orEmpty(), muleRaces)
    }

    /** Every race announcement this session has seen arrive, by source and when — see
     *  [AnnouncedRaceRepository.arrivals]. Newest first. */
    val raceAnnouncements: Flow<List<RaceAnnouncement>> = announcedRaceRepository.arrivals

    /** Asks the server for its race list purely so [raceAnnouncements] has the server's side to
     *  show — nothing else reads the result. [getAvailableRaces] already swallows every failure
     *  and skips the server entirely when sync is off or not logged in, so this is safe to fire
     *  and forget whenever a screen showing [raceAnnouncements] opens. */
    suspend fun refreshServerRaceAnnouncements() {
        getAvailableRaces(settingsRepository.raceStaleAfterDays.first())
    }

    /** Whatever the web app most recently announced, over the local WiFi bridge, as its own
     *  currently-loaded race(s) — see [AnnouncedRaceRepository]'s own doc. Carries a real
     *  raceName/raceDate (unlike a BLE-sourced guess ever could), so this is genuinely
     *  "identical in shape to the server's own list," not just a bare label — [getAvailableRaces]'
     *  own doc covers how it's merged with (or substituted for) the server's own list. This same
     *  [announced] value is also what [MuleSyncEngine] relays on over Bluetooth to every nearby
     *  peer it connects to (see [announcedRaces]/[deliverAnnouncedRaces] below) — a peer with no
     *  WiFi-bridge connection of its own still ends up with the same list, via its own identical
     *  [AnnouncedRaceRepository] instance, once that BLE write lands. */
    private suspend fun availableRacesFromMule(): List<AvailableRace> = announcedRaceRepository.announced.first()

    /** [availableRacesFromMule]'s own backing flow, exposed for [MuleSyncEngine] to read without
     *  needing a direct [AnnouncedRaceRepository] reference of its own. */
    val announcedRaces: Flow<List<AvailableRace>> = announcedRaceRepository.announced

    /** Hands [races] on to [advertisement] over BLE — [MuleSyncEngine]'s own broadcast-to-every-
     *  visible-peer counterpart to [deliverTargetedProgress] above, just un-targeted (every peer
     *  gets the same list) and small enough to need no chunking (see
     *  [MulePullClient.deliverAnnouncedRaces]'s own doc). */
    suspend fun deliverAnnouncedRaces(advertisement: AdvertisementDto, races: List<AvailableRace>) {
        pullClient.deliverAnnouncedRaces(advertisement, races)
    }

    /** [serverRaces] entries win over a same-[AvailableRace.raceLabel] entry from [muleRaces] —
     *  see [getAvailableRaces]' own doc for why a server-sourced entry is always the richer one. */
    private fun mergeAvailableRaces(serverRaces: List<AvailableRace>, muleRaces: List<AvailableRace>): List<AvailableRace> {
        val byLabel = LinkedHashMap<String, AvailableRace>()
        for (race in serverRaces) byLabel[race.raceLabel] = race
        for (race in muleRaces) byLabel.putIfAbsent(race.raceLabel, race)
        return byLabel.values.toList()
    }

    /** Pushes on to the server everything this device knows about for every race label it has
     *  any connection to — its own local races (built fresh from [RaceRepository]'s own
     *  [mobile.racemaster.entrylog.HistoryLineEntity] rows on every single attempt, no
     *  local mirror of them ever kept lying around — see [PulledRecordEntity]'s own doc for why
     *  that mirroring was removed after causing a real bug: a race deleted and recreated under
     *  the same label resent the old race's stale rows alongside the new one's) and whatever
     *  it's holding for genuinely different devices pulled over BLE (from [PulledRecordDao],
     *  which now only ever holds that). Race labels from both sources are unioned into one
     *  set — a label can have a local race, pulled-from-others rows, or (a Time phone and a
     *  Bibs phone sharing a label) both — and each gets exactly one status-check + push call,
     *  with self's own device-name key folded into the very same per-race `devices` map any
     *  pulled devices' rows already go into, so a mule holding both still only makes one HTTP
     *  round-trip per race label. This lands under `mobile/<user>/<race label>/` on the
     *  server — no target dataset to pick, just the pushing user's own folder. Before sending,
     *  checks the server's own [MuleSyncClient.getSyncStatus] for this race and filters each
     *  device's records (self included) against its own already-stored `lineNumber`, so only
     *  the genuine delta gets sent rather than resending everything every tick — safe because
     *  the server dedups by `lineNumber` as a backstop regardless, and because comparing
     *  directly against the server's own reported state (rather than trusting any local
     *  "already synced" flag) is exactly what lets this recover on its own if the server's
     *  copy is ever lost. Only marks a record synced once this same round's status check
     *  independently found the server already has it — never the ones just sent in this call,
     *  since `added` is a bare count with no per-record ack; those get confirmed (and marked)
     *  on a later call once a fresh status check actually reflects them, so a row that
     *  silently didn't land keeps getting retried instead of being falsely marked done.
     *  Returns how many were genuinely new on the server (summed `added` across every
     *  race-label group that needed a push), which is what's meaningful to show the operator —
     *  not the full send size. Skips any race-label group with no recent activity — a local
     *  race's own [RaceRepository.observeLastActivityAtMillis], a Mule-pulled source's own
     *  `pulledAtMillis`, or (a label with both) whichever is more recent — within
     *  [SettingsRepository.raceStaleAfterDays]; see that setting's own doc for why every
     *  sync attempt now always reconciles rather than skipping when nothing looks locally
     *  unsynced. A skipped group is simply left as it is; nothing about it is marked one way
     *  or the other. */
    suspend fun pushToServer(
        // Told (race label, records sent so far for it, records due for it) before a race's first
        // chunk and after each chunk, for the Mule screen's transfer line. No-op by default.
        onChunk: (raceLabel: String, sent: Int, total: Int) -> Unit = { _, _, _ -> },
        // True for an operator's own Force Sync: ask the server about every race now, whatever the
        // quiet-race rule below would have skipped.
        force: Boolean = false,
    ): Int {
        val baseUrl = requireNotNull(settingsRepository.serverBaseUrl.first()) { "Not logged in" }
        var token = requireNotNull(settingsRepository.authToken.first()) { "Not logged in" }

        val pulledRows = pulledRecordDao.getAll()
        val localRaces = raceRepository.observeAllRaces().first()
        if (pulledRows.isEmpty() && localRaces.isEmpty()) return 0

        val maxAgeDays = settingsRepository.raceStaleAfterDays.first()
        val myDeviceName = settingsRepository.getOrCreateDeviceName()

        val pulledByLabel = pulledRows.groupBy { it.sourceRaceLabel }
        // Newest race per label (observeAllRaces is newest-first) — a plain associateBy kept the
        // LAST, i.e. oldest, so a same-label race set up again never got pushed at all.
        val localRacesByLabel = localRaces.distinctBy { it.label }.associateBy { it.label }
        val raceLabels = pulledByLabel.keys + localRacesByLabel.keys

        var added = 0
        var contactedServer = false
        // Scoped to once per pushToServer() call (not once per race label) — see
        // reauthenticate's own doc for why a single stale/invalidated token should only ever
        // cost one extra login attempt here, not one per race label this pass happens to touch.
        var reauthAttempted = false
        for (raceLabel in raceLabels) {
            val pulledForRace = pulledByLabel[raceLabel].orEmpty()
            val localRace = localRacesByLabel[raceLabel]

            val pulledTouchedAtMillis = pulledForRace.maxOfOrNull { it.pulledAtMillis }
            val localTouchedAtMillis = localRace?.let { raceRepository.observeLastActivityAtMillis(it.id).first() }
            val touchedAtMillis = maxOfNullable(pulledTouchedAtMillis, localTouchedAtMillis) ?: continue
            if (isRaceStale(touchedAtMillis, maxAgeDays)) continue

            // Mobile data is metered in this fleet: asking the server what it holds (two GETs) costs the
            // same whether or not there is anything to send, and the loop calls this every few seconds.
            // So a race with every row already confirmed is only re-checked every
            // MuleTuning.SERVER_RECONCILE_BACKSTOP (which still notices a server that lost its copy), and
            // a race with anything unconfirmed (a new row, or one sent but not yet seen in a status
            // check) is checked straight away, as before.
            val checkedAt = System.currentTimeMillis()
            val hasUnconfirmed = pulledForRace.any { it.syncedAtMillis == null } ||
                (localRace != null && raceRepository.hasUnsyncedHistory(localRace.id))
            if (!serverCheckDue(force, hasUnconfirmed, lastServerCheckAtMillisByLabel[raceLabel], checkedAt)) continue
            lastServerCheckAtMillisByLabel[raceLabel] = checkedAt
            contactedServer = true

            val status = runCatching { syncClient.getSyncStatus(baseUrl, token, raceLabel) }.getOrDefault(emptyMap())
            // Which generation (NewRace) of each device's history the server holds — see
            // startingFreshDevices below. Empty (no generation-based decisions) on an older
            // server without the route or any failure; the line-cursor rule still applies.
            val generations = runCatching { syncClient.getGenerations(baseUrl, token, raceLabel) }.getOrDefault(emptyMap())

            // This device's own history, built fresh from the real HistoryLineEntity rows —
            // no locally-staged copy to fall out of sync with what actually happened. Fetched
            // from line 0 (this race's *entire* history), not from this race's own status entry — the
            // "confirmed" step below needs the full set to tell "not sent this round because
            // the server already had it" apart from "not sent because it doesn't exist yet",
            // exactly mirroring how pulledForRace (every row ever pulled, not just what's due)
            // already works for other devices below. Pre-filtering this to only the delta would
            // make every fetched record "due" by construction, so every one would always end up
            // in justSentUuids and confirmedSelfRecords would always be empty — self would
            // never be marked synced no matter how many pushes actually landed (confirmed in
            // the field: self stayed permanently red, and lastSyncedAtMillis stayed "never",
            // despite the server genuinely having the data).
            //
            val selfRows = if (localRace != null) raceRepository.getHistorySinceLineNumber(localRace.id, 0L) else emptyList()
            val selfRecords = selfRows.map { row -> row.toSyncRecord(localRace?.timeModeStartedAtMillis) }

            // Genuinely pulled from other devices — decoded from the inbox. A single row whose
            // payloadJson no longer matches SyncRecord's current shape (e.g. stored before a
            // wire field's type changed) must not take down every other race label's push for
            // the rest of this process's life — this now runs on every tick (see this
            // function's own doc), so one bad row left uncaught here would otherwise wedge
            // sync shut permanently instead of just leaving that one row stuck unsynced
            // (visible via the operator's own unsynced count) while everything else keeps
            // flowing. See decodeSyncRecord's own doc.
            val pulledByDevice = pulledForRace
                .mapNotNull { row -> decodeSyncRecord(row, json)?.let { row.deviceName to it } }
                .groupBy({ it.first }) { it.second }

            val byDevice = if (selfRecords.isEmpty()) {
                pulledByDevice
            } else {
                pulledByDevice + (myDeviceName to selfRecords)
            }
            // For this device's OWN race, a server `status` higher than our highest lineNumber is impossible to hold
            // legitimately (nobody knows more of our lines than we do), so it is stale data from a superseded race
            // that shared this label. (Not applied to relayed devices; see the loop below.) recordsDueForDevices then
            // bypasses the delta filter and sends everything, so a fresh race's NewRace marker reaches the server. The
            // same bypass applies when the server holds a DIFFERENT generation of a device's history (its NewRace
            // timestamp differs), since its line cursor then describes someone else's lines. Keyed off the server's
            // reported status, never off the local NewRace row's syncedAtMillis, which deadlocks. See
            // docs/mule-sync-field-lessons.md, "Stale server status after a race is superseded".
            val startingFreshDevices = buildSet {
                val selfMax = selfRows.maxOfOrNull { it.lineNumber } ?: 0L
                if ((status[myDeviceName] ?: 0L) > selfMax) add(myDeviceName)
                val selfGeneration = selfRows.filter { it.action == HistoryAction.NEW_RACE }.maxByOrNull { it.lineNumber }
                    ?.let { formatServerTimestamp(it.timestampMillis) }
                if (generationDiffers(generations, myDeviceName, selfGeneration)) add(myDeviceName)
                // Relayed devices: generation mismatch only. "The server holds more of this device's
                // lines than we do" is NOT a sign of a recreated race for a relayed device — it's
                // the normal state whenever the device also pushes itself (or another mule is
                // further along), and treating it as one resent this mule's whole held copy of
                // every such device on every tick (confirmed in the field: ~3,200 records every
                // ~5s). A genuinely recreated race shows up as a generation mismatch instead.
                for ((deviceName, rows) in pulledForRace.groupBy { it.deviceName }) {
                    val heldGeneration = rows.sortedByDescending { it.lineNumber }.firstNotNullOfOrNull { row ->
                        decodeSyncRecord(row, json)?.takeIf { it.action == "NewRace" }
                    }?.let { formatServerTimestamp(it.timestampMillis) }
                    if (generationDiffers(generations, deviceName, heldGeneration)) add(deviceName)
                }
            }
            // This device's own race is pushed straight from the source — see pushRecords' doc.
            val authoritative = if (selfRecords.isEmpty()) emptyList() else listOf(myDeviceName)
            val devicesToSend = recordsDueForDevices(byDevice, status, startingFreshDevices)
            if (devicesToSend.isNotEmpty()) {
                // See reauthenticate's own doc: a 401/403 here — this device's saved token no
                // longer being accepted, most often a server-side session reset rather than
                // anything wrong on the phone — gets exactly one automatic retry against a fresh
                // login using this phone's own last-saved credentials for this server, before
                // giving up and letting the original exception reach the operator as-is.
                //
                // Sent as bounded chunks, lowest line first (splitPushIntoChunks, and
                // MuleTuning.SERVER_PUSH_CHUNK_RECORDS for why): a connection that drops mid-request
                // makes TCP resend the whole request, so one unbounded push over a weak signal can fail
                // every time. A chunk that lands stays landed — the server merges by line number — so
                // if a later chunk throws, this tick's status check resumes after the last good one.
                // `added` is then lost with the exception, as it always was for a failed push.
                val refused = mutableSetOf<String>()
                val dueRecords = devicesToSend.values.sumOf { it.size }
                var sentRecords = 0
                onChunk(raceLabel, 0, dueRecords)
                for (chunk in splitPushIntoChunks(devicesToSend, MuleTuning.SERVER_PUSH_CHUNK_RECORDS)) {
                    // A device the server has already refused refuses its later chunks too.
                    val toSend = chunk.filterKeys { it !in refused }
                    if (toSend.isEmpty()) continue
                    val response = try {
                        syncClient.pushRecords(baseUrl, token, raceLabel, toSend, authoritative)
                    } catch (e: ServerRequestException) {
                        if (reauthAttempted || (e.statusCode != 401 && e.statusCode != 403)) throw e
                        reauthAttempted = true
                        token = reauthenticate(baseUrl) ?: throw e
                        syncClient.pushRecords(baseUrl, token, raceLabel, toSend, authoritative)
                    }
                    added += response.added
                    val chunkRecords = toSend.values.sumOf { it.size }
                    sentRecords += chunkRecords
                    // What the server kept as new against what was sent: the rest was already there.
                    bluetoothStateRepository.dataTransfers.record(DataChannel.SERVER, chunkRecords, response.added)
                    onChunk(raceLabel, sentRecords, dueRecords)
                    // A relayed copy the server refused as older than (or deleted since) what it
                    // holds — the source device deleted or recreated that race after this mule pulled
                    // it. Dropping it stops it being resent forever; this device's own race is never
                    // older than its own server copy, so it's never touched here.
                    for (deviceName in response.superseded) {
                        refused += deviceName
                        if (deviceName == myDeviceName) continue
                        pulledRecordDao.deleteForDeviceName(raceLabel, deviceName)
                    }
                }
            }

            // Only the rows this round's *status check* independently found the server already
            // has (excluded from devicesToSend above) are safe to mark synced here — not the
            // ones just sent. `response.added` is a bare count with no per-record ack, so a
            // record that didn't actually land (dropped mid-request, a server-side hiccup
            // silently swallowing just one row of a batch, ...) would otherwise get marked
            // synced anyway and never retried. Leaving just-sent rows unsynced means the
            // *next* auto-sync tick's fresh status check is what actually confirms them,
            // self-correcting instead of trusting this send blindly — previously a record
            // that silently failed to land stayed permanently stuck until something unrelated
            // (e.g. a stopwatch reset) created a new unsynced row and incidentally forced a
            // full re-check.
            // (deviceName, lineNumber) — a bare lineNumber isn't enough here since devicesToSend
            // spans every device due for this one race label at once (see its own doc); pairing
            // with the device name it actually came from is what SyncRecord's own dropped
            // recordUuid field used to give us for free.
            val justSent = devicesToSend.flatMap { (deviceName, records) -> records.map { deviceName to it.lineNumber } }.toSet()
            val now = System.currentTimeMillis()

            val confirmedPulledRows = pulledForRace.filter { (it.deviceName to it.lineNumber) !in justSent }
            if (confirmedPulledRows.isNotEmpty()) {
                // Same targetName as the self-originated LineSyncEntity tagging just below —
                // the only destination a pulled record is ever pushed to from here is this
                // server, so this is always accurate, and it's what lets Mule Source Detail
                // show "Synced to: X" exactly like a local race's own history instead of just
                // a bare color. Grouped by sourceDeviceId — pulledForRace can span more than one
                // genuinely different source device for this one race label (see this class's
                // own doc), and markSynced is itself scoped to a single source.
                val newlyConfirmed = confirmedPulledRows.any { it.syncedAtMillis == null }
                for ((sourceDeviceId, rows) in confirmedPulledRows.groupBy { it.sourceDeviceId }) {
                    pulledRecordDao.markSynced(sourceDeviceId, raceLabel, rows.map { it.lineNumber }, now, targetName = baseUrl)
                }
                // Rows that were unconfirmed a moment ago now are: the phones they came from are owed a
                // confirmation, so wake the revisit (see confirmationOwed). Only on a change; every push
                // re-marks the rows it already confirmed.
                if (newlyConfirmed) _confirmationOwed.tryEmit(Unit)
            }

            if (localRace != null) {
                val confirmedSelfRecords = selfRecords.filter { (myDeviceName to it.lineNumber) !in justSent }
                if (confirmedSelfRecords.isNotEmpty()) {
                    // Same "confirmed by the server's own status check, not merely attempted"
                    // rule as the pulled-from-others rows above — this is what makes a local
                    // race's own sync dot (RaceHistoryDetailViewModel's `synced`) honest about
                    // having actually reached the server, not just having been handed to a
                    // local inbox the way the old mirrored-copy design used to mark it.
                    val confirmedLineNumbers = confirmedSelfRecords.map { it.lineNumber }
                    raceRepository.markHistorySyncedByLineNumber(localRace.id, confirmedLineNumbers, now)
                    raceRepository.recordLineSyncs(localRace.id, confirmedLineNumbers, SERVER_TARGET_ID, targetName = baseUrl, isSink = true, syncedAtMillis = now)
                }
            }
        }
        // Only a call that actually asked the server proves the round trip works (see lastPushAttemptAtMillisFlow).
        if (contactedServer) lastPushAttemptAtMillisFlow.value = System.currentTimeMillis()
        return added
    }
}

// A single row whose payloadJson no longer matches SyncRecord's current shape (e.g. stored
// before a wire field's type changed) must not take down the rest of whatever's decoding it —
// dropped (and logged) rather than thrown, so one bad row leaves itself stuck rather than
// wedging a whole push or relay-serve attempt shut. Shared by pushToServer's own per-device
// decode and relayedRecordsSince, so this tolerance never has to be reimplemented (or drift) a
// second time. Pulled out as a top-level function (like recordsDueForDevices below) so it's
// directly testable without standing up MuleRepository's full dependency graph.
// Whether the server holds a generation of [deviceName]'s history different from [ours] (the
// NewRace timestamp about to be sent). Only a genuine, known mismatch counts — no server entry,
// or no NewRace on our side to compare, leaves the ordinary line-cursor rule in charge.
internal fun generationDiffers(serverGenerations: Map<String, String?>, deviceName: String, ours: String?): Boolean {
    if (ours == null || !serverGenerations.containsKey(deviceName)) return false
    return serverGenerations[deviceName] != ours
}

internal enum class PulledGeneration { FRESH, SAME, SUPERSEDED }

// How a freshly-pulled batch relates to what's already held for that source — the mule-side
// twin of racemaster's server/mobile.js classifyPush. Generations are ordered by their opening
// NewRace's timestamp (one device's own clock). FRESH replaces what's held, SAME merges into it,
// SUPERSEDED (older than held, or deltas with no NewRace against a deletion tombstone) is refused.
internal fun classifyPulledBatch(held: SyncRecord?, incoming: SyncRecord?): PulledGeneration = when {
    incoming == null -> if (held?.note == DELETED_RACE_NOTE) PulledGeneration.SUPERSEDED else PulledGeneration.SAME
    held == null -> PulledGeneration.FRESH
    held.lineNumber == incoming.lineNumber && held.timestampMillis == incoming.timestampMillis -> PulledGeneration.SAME
    incoming.timestampMillis < held.timestampMillis -> PulledGeneration.SUPERSEDED
    else -> PulledGeneration.FRESH
}

// The labels among [candidates] (rows for one device under other labels) holding this exact
// [newRace] marker — same lineNumber and timestamp, i.e. the same race relabeled by adoption
// rather than a genuinely different race that happens to start at the same line.
internal fun relabeledSourceLabels(candidates: List<PulledRecordEntity>, newRace: SyncRecord, json: Json): List<String> =
    candidates
        .filter { row ->
            row.lineNumber == newRace.lineNumber &&
                runCatching { json.decodeFromString<SyncRecord>(row.payloadJson) }.getOrNull()
                    ?.let { it.action == "NewRace" && it.timestampMillis == newRace.timestampMillis } == true
        }
        .map { it.sourceRaceLabel }
        .distinct()

internal fun decodeSyncRecord(row: PulledRecordEntity, json: Json): SyncRecord? =
    runCatching { json.decodeFromString<SyncRecord>(row.payloadJson) }
        .onFailure { Log.w(TAG, "Dropping unparseable pulled record ${row.sourceDeviceId}#${row.lineNumber} — stale wire format?", it) }
        .getOrNull()

// null-safe maxOf for two independently-nullable timestamps, where "one side has no signal at
// all" should defer entirely to the other rather than being treated as smaller/earlier — see
// RaceHistoryDetailViewModel's own identical private helper for the same reasoning.
private fun maxOfNullable(a: Long?, b: Long?): Long? = when {
    a == null -> b
    b == null -> a
    else -> maxOf(a, b)
}

// Per-device delta filtering: each device's records are compared against that same device's own
// already-stored max lineNumber (status[deviceName], 0 if the server has nothing for it yet) — no
// more Bibs/Time split, since the server no longer stores one either (lineLabel's B/T prefix
// already carries that distinction end to end). Pulled out as a pure function so this logic can
// be tested directly, without faking pushToServer's network round-trip.
//
// A device named in [startingFreshDevices] (see pushToServer's own doc for exactly how that's
// computed — `status[deviceName]` reporting a max the caller itself could never legitimately
// have produced, the signature of stale leftover data from a different, since-superseded race
// that used to share this exact label) is the one deliberate exception to the delta filter
// below: its own fresh race's lineNumbers (1, 2, 3…, including its own NewRace marker — see
// HistoryAction.NEW_RACE's own doc) may be lower than that stale max — filtering by it would
// silently drop the entire new race, marker included, and it would never reach the server at
// all. Sending that device's full record set unfiltered in that case is what actually
// guarantees delivery; the server's own merge logic (see server/routes/mobile.js) is what wipes
// its stale file on seeing the marker. The bypass is self-limiting: once that wipe-and-replace
// lands, the server's own next-reported status can no longer exceed the caller's real max, so
// the caller naturally stops naming this device on its own, with no confirmation-state
// bookkeeping needed.
internal fun recordsDueForDevices(
    byDevice: Map<String, List<SyncRecord>>,
    status: Map<String, Long>,
    startingFreshDevices: Set<String> = emptySet(),
): Map<String, List<SyncRecord>> =
    byDevice
        .mapValues { (deviceName, records) ->
            if (deviceName in startingFreshDevices) records
            else records.filter { it.lineNumber > (status[deviceName] ?: 0) }
        }
        .filterValues { it.isNotEmpty() }
