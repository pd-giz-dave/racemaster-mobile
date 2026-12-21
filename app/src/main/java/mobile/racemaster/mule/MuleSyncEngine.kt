package mobile.racemaster.mule

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import mobile.racemaster.bibsmode.BibsModeRepository
import mobile.racemaster.ble.AdvertisementDto
import mobile.racemaster.ble.BleTuning
import mobile.racemaster.closemode.CloseModeRepository
import mobile.racemaster.countmode.CountModeRepository
import mobile.racemaster.entrylog.HistoryMode
import mobile.racemaster.localserver.announcedRacesFingerprint
import mobile.racemaster.platformstatus.BleConnectionLog
import mobile.racemaster.platformstatus.BluetoothStateRepository
import mobile.racemaster.platformstatus.DataChannel
import mobile.racemaster.platformstatus.ConnectHealth
import mobile.racemaster.progress.ProgressVector
import mobile.racemaster.progress.ProgressRepository
import mobile.racemaster.progress.chunkEnvelope
import mobile.racemaster.progress.HeldProgress
import mobile.racemaster.progress.ProgressTuning
import mobile.racemaster.progress.mergePages
import mobile.racemaster.progress.pagesNotYetHeld
import mobile.racemaster.progress.parseVector
import mobile.racemaster.race.RaceRepository
import mobile.racemaster.settings.AppMode
import mobile.racemaster.settings.SettingsRepository
import mobile.racemaster.settings.toHistoryMode
import mobile.racemaster.timemode.TimeModeRepository
import mobile.racemaster.util.RestartableScope
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Owns this device's entire background sync job — started once, for the life of the process,
 * via [start] (called from [PeripheralSyncService.onCreate]), independent of whether the
 * operator is actually looking at the Mule Mode screen or even in Mule mode at all.
 *
 * Two roles live here, and only one of them is gated (see [startBluetoothStateLoop]'s own doc):
 * *scanning* for nearby peers and actively pulling from them only runs while
 * [SettingsRepository.muleSyncEnabled] is true on this phone — independent of, and freely
 * combinable with, whichever of Time/Bibs/CP/none this phone is itself recording (its
 * [SettingsRepository.appMode]). A phone with Mule syncing off is a pure BT source (advertising
 * and serving GATT reads only, via [PeripheralSyncService], unaffected by this class at all)
 * rather than also actively pulling from every other visible peer for no benefit — which used to
 * mean every phone in the field tripled total BLE connect volume for a typical one-Time/one-Bibs/
 * one-Mule setup, back when scanning/pulling ran unconditionally on every phone regardless of
 * mode. This device's own unsynced data still gets pushed straight to the server every tick
 * regardless of either flag (see [pushIfNeeded]) — that path never depended on scanning or
 * [discoveredFlow] at all.
 *
 * Mule syncing being independent of recording mode (rather than a 4th, mutually-exclusive
 * AppMode value the way it once was) is exactly what lets a single phone at, say, the finish
 * line both record its own Bibs race and relay a second, internet-less phone's data on to the
 * server — the field scenario a dedicated Mule-only phone couldn't itself also record. Earlier in
 * this app's history that dual-duty capability was deliberately removed (as "never actually used
 * in practice"), then reinstated once a real field setup needed exactly this. [muleSyncEnabled]
 * in [startBluetoothStateLoop] below is the one gate that capability lives behind — everything
 * else here (pulling, pushing, relay handling) is unaffected either way.
 *
 * [mobile.racemaster.mule.MuleModeViewModel] is a thin presentation-layer wrapper
 * around this — it renders these flows and forwards button taps to [forceSyncNow] etc., but
 * owns none of the actual scanning/pulling/pushing itself, so none of it stops when that
 * screen (or its ViewModel) goes away.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MuleSyncEngine(
    private val muleRepository: MuleRepository,
    private val bluetoothStateRepository: BluetoothStateRepository,
    private val raceRepository: RaceRepository,
    private val timeModeRepository: TimeModeRepository,
    private val bibsModeRepository: BibsModeRepository,
    private val countModeRepository: CountModeRepository,
    private val closeModeRepository: CloseModeRepository,
    private val settingsRepository: SettingsRepository,
    private val progressRepository: ProgressRepository,
    private val bleConnectionLog: BleConnectionLog,
) {
    // A background engine that talks to arbitrary other phones over BLE regardless of what
    // screen (if any) is currently showing must never let a stray uncaught exception take
    // down the whole app — the operator could be mid-race on Time or Bibs mode. Individual
    // call sites below still catch what they can anticipate; this is the last-resort net.
    private val lifecycle = RestartableScope("MuleSyncEngine", TAG)
    // Replaced by every stop() (a cancelled scope can't be launched into), so always read through
    // the property. See stop()'s own doc for why this needs to be restartable at all.
    private val engineScope get() = lifecycle.scope

    private val discoveredFlow = MutableStateFlow<Map<String, DiscoveredDevice>>(emptyMap())
    // Origins known only transitively, via some other Mule's relay manifest — kept separate
    // from discoveredFlow (rather than folded straight in) so discoveredFlow's own documented
    // guarantee that every entry carries a real AdvertisementDto (see requiredAdvertisement above)
    // stays true; MuleModeViewModel merges this in alongside discoveredFlow/selfDevice for
    // display, the same way it already folds selfDevice in. Refreshed every
    // pullAllVisibleDevices() tick: a relaying peer actually reconnected to that tick has its
    // rows replaced with whatever it reports right now (so an origin it no longer offers, or
    // that's dropped off discoveredFlow entirely, promptly disappears), while a peer skipped
    // this tick under shouldConnect's gate keeps its previously reported rows unchanged rather
    // than them flickering out just because that peer wasn't worth reconnecting to yet — see
    // [DiscoveredDevice.relayedViaDeviceKey] and pullAllVisibleDevices' own doc.
    private val relayFlow = MutableStateFlow<Map<String, DiscoveredDevice>>(emptyMap())
    private val statusMessageFlow = MutableStateFlow<String?>(null)
    // Distinct from statusMessageFlow (user-triggered action results): set when the
    // background auto-sync loop itself hits a failure, and cleared automatically as soon as
    // a later tick succeeds — so a transient "disconnect" during a brief reconnect doesn't
    // stick around forever once the connection recovers.
    private val autoWarningFlow = MutableStateFlow<String?>(null)
    // Set whenever the radio is off (checked both proactively before starting a scan and
    // reactively via the periodic re-check below), cleared the moment a scan actually starts
    // successfully — this is what stands between a disabled Bluetooth adapter and the crash
    // that used to follow (com.juul.kable.UnmetRequirementException, uncaught, from
    // startScan()'s collect).
    private val bluetoothWarningFlow = MutableStateFlow<String?>(null)
    // Pull-phase busy flag — see pullAllVisibleDevices/autoPullIfArmed/forceSyncNow. Kept
    // separate from pushBusyFlow below (see its own doc for why) now that pulling and pushing
    // run as two independent loops rather than one always waiting for the other.
    private val busyFlow = MutableStateFlow(false)
    @Volatile
    private var scanJob: Job? = null
    // When the currently-running scanJob actually started — see startBluetoothStateLoop's own
    // doc for why this exists: one continuous Kable scan session is left running unbounded for
    // as long as this phone stays in Mule mode with Bluetooth on, and a single real Mule session
    // was confirmed in the field (TODO.md's Sony-Mule reliability investigation, via
    // `adb shell dumpsys bluetooth_manager`) to still be running the *same* scan session 22
    // minutes in, having delivered 23,328 raw scan callbacks — every BLE advertisement in range
    // the whole time, unfiltered at the OS level (see MulePullClient.scanForDevices' own doc for
    // why it can't be filtered there instead). That timeline lines up with repeated
    // discoverServices() hangs (10s+ with zero callback) logged over the same window. 0L (never
    // started) until the first startScan() actually launches one.
    @Volatile
    private var scanStartedAtMillis: Long = 0L

    // GATT connects (first-sighting resolves and pullAllVisibleDevices' own periodic
    // re-checks alike) are bounded app-wide by MulePullClient.sharedConnectSemaphore now,
    // not by anything this engine owns itself — see that field's own doc. Before that existed,
    // this engine held its own independent permit pool, and every newly-sighted peer got its
    // own unthrottled connect the instant it was seen — fine for one or two peers, but several
    // phones sitting near each other (the common case: a Bibs, a Time, and a Mule phone all at
    // the finish line) all get sighted in the same scan burst, so their connects landed on the
    // radio simultaneously. Android BLE centrals only support a handful of concurrent GATT
    // links (chipset-dependent, often ~4-7) shared with this phone's own simultaneous
    // scanning/advertising/GATT-server roles, so that stampede saturated it, connects piled up
    // until MulePullClient's own connect timeout, and devices sat at "Discovering…"
    // indefinitely — confirmed in testing as "sometimes works" with 3 phones, "never resolves"
    // with 6. This engine's own former permit pool was separate from PeerSyncEngine's — up to
    // two concurrent connects (one from each engine, to two different peers) could still run at
    // once; sharing one pool in MulePullClient itself closes that.

    // Push-phase busy flag — see pushIfNeeded. A genuinely separate MutableStateFlow from
    // busyFlow above, not just a second reader of it: pulling (BLE, can legitimately run for up
    // to MuleTuning.OVERALL_TICK_TIMEOUT with several peers visible) and pushing (a plain HTTP round-trip
    // to the configured server) now run as two independent loops (startAutoSyncLoop/
    // startPushLoop) rather than push only ever happening after that tick's own pull finishes —
    // see startPushLoop's own doc for the real-world delay this used to cause. Sharing one flow
    // between two loops that can now genuinely overlap would have one loop's own try/finally
    // clear busyFlow while the other is still mid-operation, wrongly reporting "not busy".
    private val pushBusyFlow = MutableStateFlow(false)

    val discoveredDevices: StateFlow<Map<String, DiscoveredDevice>> = discoveredFlow.asStateFlow()
    val relayDevices: StateFlow<Map<String, DiscoveredDevice>> = relayFlow.asStateFlow()
    val statusMessage: StateFlow<String?> = statusMessageFlow.asStateFlow()
    val autoWarning: StateFlow<String?> = autoWarningFlow.asStateFlow()
    val bluetoothWarning: StateFlow<String?> = bluetoothWarningFlow.asStateFlow()
    // Forwarded rather than duplicated — PeripheralSyncService (this device's advertising
    // side) is the one that actually records failures/successes into it, since only it drives
    // startAdvertising(); this engine has no visibility into that itself, but MuleModeViewModel
    // already sources every other Mule Mode warning from here, so it's exposed here too rather
    // than adding a second repository reference to the ViewModel just for this one field.
    val advertisingWarning: StateFlow<String?> = bluetoothStateRepository.advertisingWarning
    // Forwarded the same way advertisingWarning just above is — this engine
    // is what actually records every attempt (see its own recordConnectAttempt call sites), but
    // the aggregation itself lives on bluetoothStateRepository since that's the one thing every
    // BLE-attempting part of this app (PeripheralSyncService included) already shares.
    val connectHealth: StateFlow<ConnectHealth> = bluetoothStateRepository.connectHealth
    // Busy while EITHER the pull phase or the push phase is in flight — now genuinely
    // independent operations (see pushBusyFlow's own doc), so this must combine both rather than
    // read just one. A plain Flow (not stateIn'd to engineScope) is enough: both underlying
    // MutableStateFlows already carry a synchronous initial value, so combine() itself emits
    // immediately just like a StateFlow would — and MuleModeViewModel's own uiState combine()
    // already treats this as one more plain Flow input alongside everything else there.
    val isBusy: Flow<Boolean> = combine(busyFlow, pushBusyFlow) { pulling, pushing -> pulling || pushing }

    // This device's own unsynced data, shaped as one more DiscoveredDevice (isSelf = true) so
    // it can be folded straight into the same list real BLE-discovered devices render in —
    // "self" is exactly as much a sync candidate as anything found over the radio. Always
    // shown, with an empty raceLabel and zero unsyncedCount while there's no active race —
    // same as any other device Mule can see that hasn't got a race defined either (see
    // MuleModeScreen.NearbyDevicesSection's "no race" label), never hidden entirely just
    // because this device itself has nothing recorded right now.
    val selfDevice: Flow<DiscoveredDevice> = settingsRepository.activeRaceId
        .flatMapLatest { raceId ->
            if (raceId == null) {
                muleRepository.deviceName.map { deviceName ->
                    DiscoveredDevice(
                        deviceKey = SELF_DEVICE_KEY,
                        advertisement = null,
                        deviceId = SELF_DEVICE_KEY,
                        deviceName = deviceName.orEmpty(),
                        raceLabel = "",
                        unsyncedCount = 0,
                        isSelf = true,
                    )
                }
            } else {
                // Every mode is an independently-scoped count (a HistoryLineEntity row has
                // exactly one mode), so summing them is safe here — unlike the BLE-pulled path
                // below, there's no risk of double-counting the same line under two different
                // reads. Combined in its own nested step first — kotlinx.coroutines' typed
                // `combine` overloads only go up to 5 flows, and this plus race/deviceName below
                // would be 6.
                val unsyncedCountFlow = combine(
                    timeModeRepository.observeUnsyncedCount(raceId),
                    bibsModeRepository.observeUnsyncedCount(raceId),
                    countModeRepository.observeUnsyncedCount(raceId),
                    closeModeRepository.observeUnsyncedCount(raceId),
                ) { a, b, c, d -> a + b + c + d }
                combine(
                    raceRepository.observeRace(raceId),
                    unsyncedCountFlow,
                    muleRepository.deviceName,
                ) { race, unsyncedCount, deviceName ->
                    DiscoveredDevice(
                        deviceKey = SELF_DEVICE_KEY,
                        advertisement = null,
                        deviceId = SELF_DEVICE_KEY,
                        deviceName = deviceName.orEmpty(),
                        raceLabel = race?.label.orEmpty(),
                        unsyncedCount = unsyncedCount,
                        isSelf = true,
                    )
                }
            }
        }

    /** Idempotent — starts the background scan/auto-sync/Bluetooth-state loops exactly once
     *  for the life of the process, however many times (or from wherever) this is called.
     *  Called from [PeripheralSyncService.onCreate], so this engine's sync keeps running
     *  regardless of which mode's screen the operator is actually looking at. */
    @Synchronized
    fun start() {
        if (!lifecycle.start()) return
        startScan()
        startAutoSyncLoop()
        startConfirmationKickCollector()
        startPushKickLoop()
        startPushLoop()
        startBluetoothStateLoop()
        startProgressPollLoop()
        startPingLoop()
    }

    /** Tears down every loop [start] set up — the central-side counterpart to
     *  [PeripheralSyncService]'s own advertising/GATT-server teardown in its `onDestroy()`,
     *  called from there so both radio roles actually stop together. Without this, this
     *  engine's scan/auto-sync/Bluetooth-state loops (all launched into [engineScope], which
     *  [start] never itself cancels) kept running for the rest of the process's life even once
     *  the service hosting them was destroyed — confirmed in the field as Bluetooth staying
     *  visibly active (still scanning, still connecting out to peers) after the operator
     *  confirmed Exit from the mode picker, since that path finishes the Activity but doesn't
     *  put the whole process down. Cancels [engineScope] itself (cheaper and more thorough than
     *  hunting down every individual loop's own Job — [startAutoSyncLoop]/[startBluetoothStateLoop]
     *  don't even keep theirs around) and replaces it with a fresh one so a later [start] — the
     *  service restarting because the operator relaunched the app — has somewhere live to
     *  relaunch into; launching more coroutines on an already-cancelled scope would otherwise
     *  fail immediately. */
    @Synchronized
    fun stop() {
        if (!lifecycle.stop()) return
        scanJob = null
        transferTracker.clearAll()
    }

    // Polls rather than registering a BluetoothAdapter.ACTION_STATE_CHANGED receiver — this
    // engine already polls for the auto-sync loop on a similar cadence, so one more simple
    // loop is more consistent with the rest of this file than a second, receiver-based
    // mechanism would be. Re-tries startScan() (a no-op if it's already running) on every
    // tick, which is what actually recovers scanning once the operator turns Bluetooth back
    // on — nothing else here would otherwise notice and restart it.
    //
    // Also the source/sink role gate: only a phone with Mule syncing turned on scans for and
    // actively connects out to other devices at all — a phone with it off stays purely a BT
    // *source* (advertising and serving GATT reads, via PeripheralSyncService, completely
    // unaffected by this — only the scanning/central role lives here), regardless of whether
    // it's also recording Time/Bibs/CP, rather than also running the full active-puller role for
    // no benefit. In a full n-to-n mesh every phone independently scanned, connected out to, and
    // pulled from every other visible peer — tripling total system-wide BLE connect volume for a
    // typical 3-phone field setup (one Time, one Bibs, one Mule) versus only the Mule phone
    // actively pulling, which is most of what made the connect stampede / contention issues
    // chased earlier this session as bad as they were. A phone only ever needs to actively pull
    // if it's the one responsible for
    // relaying data onward (to other mules, a Web-Bluetooth-connected browser, or the HTTP
    // server) — a pure source has nothing to gain from also scanning. pushToServer()/
    // pushIfNeeded() (this device's own data straight to the HTTP server whenever it
    // personally has internet+login) is entirely unaffected either way — it never reads
    // discoveredFlow, so a source phone keeps pushing its own data directly exactly as before.
    private fun startBluetoothStateLoop() {
        engineScope.launch {
            while (isActive) {
                val muleSyncEnabled = settingsRepository.muleSyncEnabled.first()
                if (muleRepository.bluetoothOff.first() || !muleSyncEnabled) {
                    // Either an explicit operator choice, or this phone simply isn't the
                    // active BT puller right now — tearing down the scan here (rather than
                    // leaving it running and just discarding results) is what stops this phone
                    // showing up as "still discovering" to itself and lets startScan() rebuild
                    // discoveredFlow from scratch the next time it becomes relevant again,
                    // same as turning Mule syncing back on already does. No warning either way — ease
                    // out of scanning is the intended, ordinary state for a source phone, not
                    // a problem to flag.
                    stopScan()
                    discoveredFlow.value = emptyMap()
                    bluetoothWarningFlow.value = null
                } else if (bluetoothStateRepository.isEnabled()) {
                    // A scan already running past BleTuning.SCAN_SESSION_REFRESH_INTERVAL is deliberately torn
                    // down and immediately restarted, not left alone — see scanStartedAtMillis'
                    // own doc for the field evidence behind this (a single unbroken scan session
                    // observed 22 minutes in, 23K+ callbacks, correlated with repeated
                    // discoverServices() hangs). discoveredFlow itself is left untouched across
                    // the restart (unlike the mode-exit branch above) — every already-resolved
                    // device keeps its accumulated state; only the underlying OS/Kable scan
                    // session itself is replaced with a fresh one.
                    if (scanJob?.isActive == true && System.currentTimeMillis() - scanStartedAtMillis >= BleTuning.SCAN_SESSION_REFRESH_INTERVAL.inWholeMilliseconds) {
                        Log.d(TAG, "restarting scan after ${BleTuning.SCAN_SESSION_REFRESH_INTERVAL.inWholeSeconds}s to avoid one unbounded scan session for the whole Mule session")
                        stopScan()
                    }
                    startScan()
                } else {
                    stopScan()
                    bluetoothWarningFlow.value = "Bluetooth is off — turn it on to discover nearby devices"
                }
                delay(BleTuning.RADIO_STATE_POLL_INTERVAL)
            }
        }
    }

    private fun startScan() {
        if (scanJob?.isActive == true) return
        // Checked proactively, not just caught below, so a disabled radio never even reaches
        // Kable's scanner — it throws (UnmetRequirementException) rather than just failing
        // quietly, which used to crash the whole app since nothing here caught it.
        if (!bluetoothStateRepository.isEnabled()) {
            bluetoothWarningFlow.value = "Bluetooth is off — turn it on to discover nearby devices"
            return
        }
        // The radio's confirmed on at this point, so any warning still showing is stale —
        // clear it now rather than waiting for the collect below to see a first advertisement,
        // which never happens (leaving a false "Bluetooth is off" stuck on screen) when
        // scanning is perfectly healthy but simply no peer device happens to be nearby.
        bluetoothWarningFlow.value = null
        scanStartedAtMillis = System.currentTimeMillis()
        scanJob = engineScope.launch {
            try {
                muleRepository.scanForDevices().collect { advertisement ->
                    val address = advertisement.address
                    val decoded = muleRepository.decodeAdvertisedIdentity(advertisement)
                    // Matched by identity (including a deviceId key it's since been merged
                    // into), not by map key directly — a device rescanned under the same
                    // address must keep its accumulated state (unsyncedCount, confirmedLineNumber,
                    // reachability history, ...), never get re-added from scratch. The
                    // shortDeviceId check alongside the address check is what keeps that true
                    // across a BLE address rotation too (see matchesShortDeviceId's own doc) —
                    // address alone used to miss that case entirely, both before a device's
                    // first resolve (an endless trail of "Discovering…" ghosts, one per
                    // rotation) and after (a resolved device's rotation spawning a duplicate
                    // ghost alongside its already-green row).
                    val existingKey = discoveredFlow.value.entries.firstOrNull { (_, existing) ->
                        existing.requiredAdvertisement.address == address ||
                            (decoded != null && matchesShortDeviceId(existing, decoded.shortDeviceId))
                    }?.key
                    if (existingKey != null) {
                        // Diagnostic: a *resolved* phone re-sighted under a different address is a
                        // random-address rotation (see matchesShortDeviceId's own doc) — logged so
                        // a connection log shows how often each phone's address changes, i.e.
                        // whether the "new address on nearly every visit" pattern in the connect
                        // log (each one paying a ~3s first-contact connect) is rotation or not.
                        // Only on an actual change, and only for a known deviceId, so it's rare
                        // enough to leave on.
                        val tracked = discoveredFlow.value.getValue(existingKey)
                        if (tracked.deviceId != null && tracked.requiredAdvertisement.address != address) {
                            bleConnectionLog.log(
                                "scan",
                                "address rotated: ${tracked.deviceName.ifBlank { tracked.deviceId }} " +
                                    "${tracked.requiredAdvertisement.address} -> $address",
                            )
                        }
                        // Already tracked — still refresh the stored advertisement itself
                        // (a fresh scan callback can carry an updated scan-response payload,
                        // e.g. this peer's lastLineNumber has since advanced) so shouldConnect
                        // below is always deciding off the latest advertised hint, not
                        // whatever this device's very first sighting happened to carry. Only
                        // the *first-ever* sighting (the else branch) triggers a real connect —
                        // deviceId/relayCount only ever come from an actual
                        // DeviceInfo read, never the scan-response payload.
                        val advertisedBefore = muleRepository.decodeAdvertisedIdentity(tracked.requiredAdvertisement)?.lastLineNumber
                        if (tracked.deviceId != null && decoded != null && advertisedBefore != null && decoded.lastLineNumber != advertisedBefore) {
                            advertChangedAtMillis[existingKey] = System.currentTimeMillis()
                            bleConnectionLog.log("scan", "advert changed: ${tracked.deviceName.ifBlank { tracked.deviceId }} line $advertisedBefore -> ${decoded.lastLineNumber}")
                        }
                        discoveredFlow.value = discoveredFlow.value +
                            (existingKey to discoveredFlow.value.getValue(existingKey).copy(advertisement = advertisement))
                        return@collect
                    }
                    discoveredFlow.value = discoveredFlow.value + (address to DiscoveredDevice(deviceKey = address, advertisement = advertisement))
                    launch { refreshDeviceInfo(address) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: SecurityException) {
                // BLUETOOTH_SCAN missing or revoked — distinct from the radio being off, and
                // "turn Bluetooth on" would be actively misleading here. Same retry-on-next-tick
                // behavior via startBluetoothStateLoop, in case it's granted later.
                bluetoothWarningFlow.value = "Bluetooth permission needed to discover nearby devices"
            } catch (_: Exception) {
                // Defensive backstop for the proactive check above — covers the radio being
                // switched off in the brief window between that check and actually starting
                // the scan, and any other way Kable's scanner can fail. The Bluetooth-state
                // loop (see startBluetoothStateLoop) is what retries once it's viable again.
                bluetoothWarningFlow.value = "Bluetooth is off — turn it on to discover nearby devices"
            }
        }
    }

    private fun stopScan() {
        scanJob?.cancel()
        scanJob = null
    }

    /** True when [existing] is the same physical phone [shortDeviceId] was just decoded from
     *  — either because [existing] is already resolved (compares against a fingerprint of its
     *  confirmed [DiscoveredDevice.deviceId], the authoritative value) or, pre-resolve, because
     *  its own last-stored advertisement happens to decode to the same fingerprint. This is
     *  what lets [startScan] recognize a phone across a BLE address rotation (Android's
     *  periodic random-address privacy feature) without a fresh GATT connect first — see
     *  [MuleGattProfile.shortDeviceId]'s own doc for why this fingerprint is stable where the
     *  address isn't, and startScan's own doc for the ghost-pileup this fixes. */
    private fun matchesShortDeviceId(existing: DiscoveredDevice, shortDeviceId: Long): Boolean {
        existing.deviceId?.let { return MuleGattProfile.shortDeviceId(it) == shortDeviceId }
        val existingDecoded = muleRepository.decodeAdvertisedIdentity(existing.requiredAdvertisement)
        return existingDecoded?.shortDeviceId == shortDeviceId
    }

    // Every phone running Mule Mode runs its own instance of this loop on the same AUTO_SYNC_INTERVAL. The
    // delay is re-randomised on every iteration, not once at startup: loops that start together (common
    // right before a race) would otherwise stay in phase for ever and keep landing their scan, advertise and
    // GATT activity on the same instant. See docs/mule-sync-field-lessons.md, "Loops that start together stay in step".
    private fun startAutoSyncLoop() {
        engineScope.launch {
            while (isActive) {
                val jitter = Random.nextDouble(-1.0, 1.0) * MuleTuning.AUTO_SYNC_JITTER_FRACTION
                // Woken early by a confirmation kick (see confirmationKick), which then also lets a peer owed
                // a confirmation be revisited without waiting out CONFIRMATION_RELAY_INTERVAL.
                val kicked = withTimeoutOrNull(AUTO_SYNC_INTERVAL * (1.0 + jitter)) { confirmationKick.receive(); true } ?: false
                if (kicked && busyFlow.value) {
                    // A pull is still running: try again shortly rather than lose the kick.
                    delay(500.milliseconds)
                    confirmationKick.trySend(Unit)
                    continue
                }
                autoPullIfArmed(confirmationKicked = kicked)
            }
        }
    }

    // Set when the web app's ack makes a confirmation owed to a phone (MuleRepository.confirmationOwed). Without
    // it that confirmation waited for the next visit, 30 s later in the field, to reach a leaf that had
    // long since handed over its data; with it the revisit follows the ack within seconds, on the link the
    // pull left open. Conflated: any number of acks before the next pass are one kick.
    private val confirmationKick = Channel<Unit>(Channel.CONFLATED)

    private fun startConfirmationKickCollector() {
        engineScope.launch { muleRepository.confirmationOwed.collect { confirmationKick.trySend(Unit) } }
    }

    // The address each peer was last dialed on and when that visit ended, so a confirmation kick can reuse
    // the link that visit left open instead of dialing the peer's rotated address from cold (~3.5 s connect
    // plus ~6 s first read, against ~0.3 s on the held link).
    private data class HeldLink(val advertisement: AdvertisementDto, val atMillis: Long)
    private val heldLinks = java.util.concurrent.ConcurrentHashMap<String, HeldLink>()

    // A link left open to a peer is more than a convenience for the revisit above: a phone with a central
    // connected to it does not refresh what it advertises, and the mule's visits are driven by that advert. The
    // field log showed the mule holding a leaf's link for 45 s of every minute, its stored view of the leaf ten
    // heartbeats stale, and every pull started by the 60 s backstop instead. So the link is kept only as long as
    // the revisit can use it: dropped as soon as a confirmation has been delivered over it, and otherwise once
    // CONFIRMATION_LINK_WINDOW has passed with nobody coming back for it.
    private fun releaseHeldLinkSoon(key: String, link: HeldLink) {
        engineScope.launch {
            delay(MuleTuning.CONFIRMATION_LINK_WINDOW)
            // A newer visit took (or replaced) the entry: it is in charge of the link now.
            if (heldLinks.remove(key, link)) releaseLink(link, "unused for ${MuleTuning.CONFIRMATION_LINK_WINDOW.inWholeSeconds}s")
        }
    }

    private suspend fun releaseLink(link: HeldLink, why: String) {
        runCatching { muleRepository.releaseHeldLink(link.advertisement.address) }
        bleConnectionLog.log("visit", "released link to ${link.advertisement.address} ($why)")
    }

    // When the scan last showed each peer's advertised line number change, to report how long a peer's news
    // waited before the visit it triggered (see the "visit" log line).
    private val advertChangedAtMillis = java.util.concurrent.ConcurrentHashMap<String, Long>()

    // This device's own push to the server, on its own loop and deliberately NOT chained after the pull
    // loop: with several peers visible a pull can run for tens of seconds, which left this device's own new
    // rows unconfirmed (red) for a full pull cycle or more. Pushing is a plain HTTP round trip with no BLE
    // contention, so it runs on the same jittered AUTO_SYNC_INTERVAL cadence, independently. See
    // docs/mule-sync-field-lessons.md, "Push must not wait for pull".
    private fun startPushLoop() {
        engineScope.launch {
            while (isActive) {
                val jitter = Random.nextDouble(-1.0, 1.0) * MuleTuning.AUTO_SYNC_JITTER_FRACTION
                delay(AUTO_SYNC_INTERVAL * (1.0 + jitter))
                pushIfNeeded(auto = true)
                // Finishes any race deleted here whose tombstone has now been acknowledged by
                // this push's status check or a Bluetooth ack — see
                // RaceRepository.purgeConfirmedDeletes. Runs whether or not this device is
                // logged in (a mule/web-app ack is enough).
                runCatching { raceRepository.purgeConfirmedDeletes() }
                    .onFailure { Log.w(TAG, "purgeConfirmedDeletes failed", it) }
            }
        }
    }

    // The HTTP twin of the racemaster web app's own BLE progress delivery (see
    // PeripheralSyncService's PROGRESS_CHARACTERISTIC_UUID handling) — this repo's own TODO.md:
    // "the race progress info should be grabbed regularly to update bib expectations." Much
    // coarser than AUTO_SYNC_INTERVAL (a direct server HTTP hit, not a BLE radio operation
    // sharing a budget with scanning/connecting) — see MuleTuning.PROGRESS_POLL_INTERVAL's own doc.
    // Silently does nothing on any tick where there's no active race, no configured server, or
    // no login yet, exactly the same "not an error, just nothing to do right now" posture
    // autoPullIfArmed's own gates already use elsewhere in this engine. Also silently skipped
    // whenever serverSyncOff is set — same gate pushIfNeeded already applies to the push side
    // (see its own doc) — a phone with server sync turned off must be totally reliant on the
    // Mule/BLE path for both directions of data, not just pushing; this loop (and the adoption
    // relay call it makes every tick regardless of race state) is the one background path that
    // used to keep hitting the server — a real HTTP round-trip, not just a local check — even
    // with sync switched off, confirmed in the field as still fetching progress.json.
    //
    // Also where server-side adoption lands (TODO.md "Concept gap"): the web app records "this
    // device, pushing under this arbitrary race name, is really race X" as a marker in the folder
    // the device pushes to. This device checks for its own before fetching progress (so the fetch
    // then uses the adopted label), and — for Bluetooth-only peers it relays, whose records it
    // pushes under its own login and so whose markers sit in its own folder — hands each adoption
    // on through the existing targeted-delivery path (deliverTargetedProgressIfPending).
    private fun startProgressPollLoop() {
        engineScope.launch {
            while (isActive) {
                delay(MuleTuning.PROGRESS_POLL_INTERVAL)
                if (muleRepository.serverSyncOff.first()) continue
                val baseUrl = settingsRepository.serverBaseUrl.first() ?: continue
                val token = settingsRepository.authToken.first() ?: continue
                relayPeerAdoptions()
                val raceId = settingsRepository.activeRaceId.first() ?: continue
                var race = raceRepository.getRace(raceId) ?: continue
                val adoptedLabel = muleRepository.adoptionFor(race.label, settingsRepository.getOrCreateDeviceName())
                if (adoptedLabel != null && adoptedLabel != race.label) {
                    runCatching { raceRepository.adoptRaceIdentity(raceId, adoptedLabel) }
                        .onSuccess { Log.i(TAG, "adopted race identity via server: raceId=$raceId ${race.label} -> $adoptedLabel") }
                        .onFailure { Log.w(TAG, "server adoption failed: raceId=$raceId -> $adoptedLabel", it) }
                    race = raceRepository.getRace(raceId) ?: continue
                }
                try {
                    val fetched = progressRepository.refreshFromServer(baseUrl, token, raceId, race.label) { applied ->
                        transferTracker.set(SERVER_FETCH_SLOT, MuleTransfer(TransferKind.SERVER_FETCH, race.label, applied))
                    }
                    bluetoothStateRepository.dataTransfers.record(DataChannel.SERVER, fetched.offered, fetched.applied)
                } finally {
                    transferTracker.clear(SERVER_FETCH_SLOT)
                }
            }
        }
    }

    /** The progress this device offers the peers it visits this tick: the active race's logs, loaded
     *  from disk if this process has not touched them yet (an app restart) — null if there is no
     *  active race or nothing is stored for it. */
    private suspend fun heldProgress(): HeldProgress? {
        progressRepository.current.value?.let { return it }
        val raceId = settingsRepository.activeRaceId.first() ?: return null
        val race = raceRepository.getRace(raceId) ?: return null
        return progressRepository.heldFor(raceId, race.label)
    }

    private suspend fun relayPeerAdoptions() {
        val peers = (discoveredFlow.value.values + relayFlow.value.values)
            .filter { !it.isSelf && it.deviceId != null && it.deviceName.isNotBlank() && it.raceLabel.isNotBlank() }
            .distinctBy { it.deviceId }
        for (peer in peers) {
            val target = muleRepository.adoptionFor(peer.raceLabel, peer.deviceName) ?: continue
            if (target == peer.raceLabel) continue
            val peerId = requireNotNull(peer.deviceId)
            // A copy of this race already queued for the peer (an earlier tick, not handed on yet)
            // means only the pages past it need fetching — see progressPayloadFor's own doc.
            val queued = progressRepository.pendingTargetedProgress(peerId, settingsRepository.raceStaleAfterDays.first())
                ?.takeIf { it.targetRaceLabel == target && it.pages.isNotEmpty() }
            val since = queued?.pages?.associate { it.author to it.upTo }.orEmpty()
            val payload = muleRepository.progressPayloadFor(target, since = since)
                ?.copy(targetRaceLabel = target) ?: continue
            progressRepository.cacheTargetedProgress(peerId, payload)
            Log.i(TAG, "server adoption queued for peer ${peer.deviceName}: ${peer.raceLabel} -> $target")
        }
    }

    // See HistoryAction.PING's own doc — a periodic heartbeat so the web app can tell a phone
    // with nothing else happening is still alive. Checked far more often than the configured
    // interval itself (MuleTuning.PING_CHECK_INTERVAL, not SettingsRepository.pingIntervalSeconds) so a
    // short configured interval still gets reasonable resolution. Keyed off RaceEntity.mode — the
    // one mode this race is CURRENTLY set up to record in (see RaceRepository.recordModeStart) —
    // rather than any mode's own started-at column: TODO.md's own "heartbeat should start as soon
    // as a race is setup irrespective of the selected mode starting" means this must fire the
    // moment Setup Race/Relocate writes a fresh LOCATION+MODE_START pair, before Start is ever
    // pressed. A race only ever records one mode at a time, so there's only ever one mode to
    // check here, not three — an older mode this race has since relocated away from correctly
    // gets no heartbeat of its own any more, the same way it gets no live screen either. No
    // active race, or a configured interval of 0 (disabled — see
    // SettingsRepository.pingIntervalSeconds' own doc), is silently skipped, the same "not an
    // error, just nothing to do right now" posture every other gate in this engine already uses.
    private fun startPingLoop() {
        engineScope.launch {
            while (isActive) {
                delay(MuleTuning.PING_CHECK_INTERVAL)
                val intervalSeconds = settingsRepository.pingIntervalSeconds.first()
                if (intervalSeconds <= 0) continue
                val raceId = settingsRepository.activeRaceId.first() ?: continue
                val race = raceRepository.getRace(raceId) ?: continue
                val mode = race.mode?.let { runCatching { AppMode.valueOf(it) }.getOrNull() } ?: continue
                pingIfQuiet(raceId, mode.toHistoryMode(race.location), intervalSeconds, System.currentTimeMillis())
            }
        }
    }

    private suspend fun pingIfQuiet(raceId: Long, mode: HistoryMode, intervalSeconds: Int, now: Long) {
        // lastActivityAtMillis is never null once the race is set up — recordModeStart's own
        // LOCATION/MODE_START rows already count as activity, which is exactly what lets this
        // fire before Start is ever pressed.
        val lastActivity = raceRepository.lastActivityAtMillis(raceId, mode) ?: return
        if (now - lastActivity >= intervalSeconds.seconds.inWholeMilliseconds) {
            raceRepository.recordPing(raceId, mode, now, intervalSeconds)
        }
    }

    // Keys with a first-sighting resolve in flight or queued — see refreshDeviceInfo.
    private val resolvingKeys: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val firstSightingGate = kotlinx.coroutines.sync.Mutex()

    // One peer's whole visit — the DeviceInfo read AND everything that follows on the link it leaves
    // open (race/progress handoffs, the pull, the acks) — runs under this, first-sighting resolves
    // and periodic visits alike. The connect slot is only held per connection, and this phone keeps
    // just one idle link open: a read hands the slot back the moment it returns, so without this
    // another peer's dial could take it in that gap, evict the link, and the first peer's follow-ups
    // then dialed an address it had just abandoned — ~5s of "Disconnect detected" each, plus however
    // long they queued for the slot first. Seen on a Mule start with two count phones in range:
    // 7 such dials cost 36s of connect time in six minutes. Serialising visits costs nothing in
    // throughput (there is one connect slot anyway); it just keeps each peer's calls together.
    private val visitGate = kotlinx.coroutines.sync.Mutex()

    // What is transferring right now, for the Mule screen: one slot per peer visit (its phases replace
    // each other) plus one each for the server push and the server fetch, which run on their own loops
    // and so show up alongside a Bluetooth visit rather than waiting for it. See TransferTracker.
    private val transferTracker = TransferTracker()

    // Records stored by Bluetooth pulls so far, so a forced sync can tell whether its pull left
    // anything new to push.
    private val pulledRecordsCounter = java.util.concurrent.atomic.AtomicInteger(0)
    val transfers: StateFlow<List<MuleTransfer>> = transferTracker.active

    // One Bluetooth visit runs at a time (visitGate), so its transfer line has one fixed slot.
    private val peerSlot = "peer"

    // What the transfer line calls the phone being visited. A phone seen for the first time has only a
    // BLE address until its DeviceInfo is read, and an address says nothing to the operator, so the
    // visit starts out as "a nearby phone" and takes the phone's name as soon as it has been read.
    // (The connect-attempt statistics still key on the address: see recordingAttempt.)
    @Volatile private var visitingName: String = UNNAMED_PEER

    private fun nameVisit(name: String) {
        visitingName = name.ifBlank { UNNAMED_PEER }
    }

    private fun showPeerTransfer(kind: TransferKind, done: Long = 0, total: Long? = null, peer: String = visitingName) {
        transferTracker.set(
            peerSlot,
            MuleTransfer(kind, peer, done.coerceIn(0, Int.MAX_VALUE.toLong()).toInt(), total?.coerceIn(0, Int.MAX_VALUE.toLong())?.toInt()),
        )
    }

    /** One peer's visit under [visitGate], with its transfer slot cleared however it ends. */
    private suspend fun visitPeer(knownName: String, body: suspend () -> Unit) {
        visitGate.withLock {
            nameVisit(knownName)
            showPeerTransfer(TransferKind.VISIT)
            try {
                body()
            } finally {
                transferTracker.clear(peerSlot)
            }
        }
    }

    /** Removes [key]'s unresolved entry from the list when another entry has already resolved the
     *  same phone (see [isSupersededByResolved]). True if it was removed. */
    private fun dropIfSupersededByResolved(key: String, device: DiscoveredDevice): Boolean {
        val shortId = muleRepository.decodeAdvertisedIdentity(device.requiredAdvertisement)?.shortDeviceId
        if (!isSupersededByResolved(discoveredFlow.value, key, shortId)) return false
        bleConnectionLog.log("scan", "dropping duplicate unresolved entry for an already-resolved phone: key=$key")
        discoveredFlow.value = discoveredFlow.value - key
        return true
    }

    // Only used for a newly-discovered device's first resolve (see startScan()) — the
    // periodic loop no longer needs a separate universal refresh pass, since
    // pullAllVisibleDevices() (called every tick from autoPullIfArmed) already
    // re-reads every currently-tracked device's info as a side effect regardless of
    // whether it ends up pulling anything, so a second full pass here would just double the
    // BLE traffic (and doubled contention) for no benefit.
    private suspend fun refreshDeviceInfo(key: String) {
        // Marked for the whole of this call, queueing included, so the periodic loop leaves the
        // entry alone: a periodic visit racing a first-sighting connect for the same key is the same
        // dial twice (seen at start-up: both logged within 1.3s, each holding the one connect slot).
        resolvingKeys.add(key)
        try {
            // Several peers can all be first-sighted within the same scan burst (the common
            // "several phones already sitting near each other" case) — each spawns its own
            // independent launch{} in startScan(), so without this jitter they'd all queue on
            // MulePullClient's shared connect bound in the same instant and release in lockstep
            // every time a permit frees, rather than spreading naturally across
            // MuleTuning.FIRST_SIGHTING_JITTER's window.
            delay(Random.nextLong(MuleTuning.FIRST_SIGHTING_JITTER.inWholeMilliseconds))
            // One first-sighting resolve at a time. There's only one connect slot anyway, so this
            // costs nothing — and it means each one re-checks, after waiting its turn, whether the
            // phone behind it has been resolved by an earlier one (see resolveFirstSighting).
            firstSightingGate.withLock { visitPeer(discoveredFlow.value[key]?.deviceName.orEmpty()) { resolveFirstSighting(key) } }
        } finally {
            resolvingKeys.remove(key)
        }
    }

    private suspend fun resolveFirstSighting(key: String) {
        val device = discoveredFlow.value[key] ?: return
        // A phone that advertised under a second address before the first resolve finished gets a
        // second unresolved entry; once the first has resolved, dialing the second just spends the
        // connect slot (and ~3s, or a 5-16s timeout if that address has rotated) rediscovering a
        // phone already known. Drop it instead.
        if (dropIfSupersededByResolved(key, device)) return
        // Whatever progress this Mule is currently holding (BLE delivery or direct server
        // fetch), offered to this peer too — see MuleRepository.readDeviceInfo's own
        // progressToDeliver doc. Actual delivery only happens if this peer's
        // own freshly-read race matches, and then only the pages past its reported vector — resolving
        // this snapshot once, up front, rather than re-reading the flow after the connect below,
        // keeps what gets offered consistent with whatever this whole call was decided against.
        val heldProgress = heldProgress()
        // Falls back to the raw key (a BLE address, pre-resolve) when there's no name yet —
        // see BluetoothStateRepository.recordConnectAttempt's own doc for what this identifies.
        val peerLabel = device.deviceName.ifBlank { key }
        // muleRepository.readDeviceInfo below now gates its own concurrent-connect bound
        // inside MulePullClient — see sharedConnectSemaphore's own doc — shared app-wide with
        // pullAllVisibleDevices' own connects and PeerSyncEngine's, so nothing needs to be
        // acquired at this call site itself. Temporary/diagnostic logging around this connect —
        // see MulePullClient.scanForDevices' own doc for the matching raw-scan-level logging;
        // together these two spots make a silently-swallowed runCatching failure (previously
        // invisible from outside the app) distinguishable from a device that never scans in at
        // all.
        Log.d(TAG, "first-sighting connect attempt: key=$key")
        val result = runCatching {
            muleRepository.readDeviceInfo(
                device.requiredAdvertisement,
                progressToDeliver = heldProgress,
                onProgressSending = { sent, total -> showPeerTransfer(TransferKind.SEND_PROGRESS, sent.toLong(), total.toLong()) },
                freshAdvertisement = { discoveredFlow.value[key]?.advertisement },
            )
        }
            .recordingAttempt(peerLabel)
            .onFailure { Log.w(TAG, "first-sighting connect failed: key=$key", it) }
        val info = result.getOrNull()
        if (info == null) {
            markUnreachable(key, device, result.exceptionOrNull())
            return
        }
        Log.d(TAG, "first-sighting connect succeeded: key=$key deviceId=${info.deviceId} deviceName=${info.deviceName}")
        nameVisit(info.deviceName)
        val since = muleRepository.lastPulledLineNumber(info.deviceId, info.raceLabel)
        // A first sighting only reads DeviceInfo — it pulls nothing. So what it can vouch for is the
        // cursor, not the peer's whole log: see confirmedLineAfterFirstSighting for why.
        mergeDeviceInfo(key, device, info, since, confirmedLineNumber = confirmedLineAfterFirstSighting(info.lastLineNumber, since))
        deliverTargetedProgressIfPending(device.requiredAdvertisement, info.deviceId, peerLabel, peerHeld(info.deviceId, info.raceLabel))
        deliverAnnouncedRacesIfAny(device.requiredAdvertisement, peerLabel, info.annKey)
    }

    // Phase 3: if this device is holding a targeted-relay progress payload (see
    // ProgressRepository's own doc) for [targetDeviceId] — either because [advertisement]
    // genuinely IS that device (a direct hop) or because it's separately proven, via its own
    // relay manifest, to be able to reach it (a further hop — see pullAllVisibleDevices' own
    // relay-forward call site) — hands it off now, over a connection this device was already
    // making to [advertisement] for this tick's own DeviceInfo/relay-manifest work anyway. This
    // device never needs to know the full chain to the true origin, only whether the peer it's
    // about to talk to is either the target itself or proven a step closer to it — see TODO.md's
    // phase-3 "mule-to-mule chains" doc for the recursive design this participates in. Evicts on
    // success only — see ProgressRepository.evictTargetedProgress's own doc for why a failed
    // handoff deliberately leaves the cache entry alone instead (simply retried next tick, same
    // self-correcting posture as every other best-effort delivery in this file).
    private suspend fun deliverTargetedProgressIfPending(
        advertisement: AdvertisementDto,
        targetDeviceId: String,
        peerLabel: String,
        // What the target is known to hold: its own report when this device read it just now, or what
        // the relay in front of it last read. Pages it already has are dropped, not carried across
        // Bluetooth again (null: nothing known, send everything).
        targetHolds: ProgressVector? = null,
    ) {
        val maxAgeDays = settingsRepository.raceStaleAfterDays.first()
        val held = progressRepository.pendingTargetedProgress(targetDeviceId, maxAgeDays) ?: return
        val pending = if (targetHolds == null) held else held.copy(pages = pagesNotYetHeld(held.pages, targetHolds))
        if (targetHolds != null && pending.pages.isEmpty() && held.pages.isNotEmpty()) {
            progressRepository.evictTargetedProgress(targetDeviceId)
            Log.d(TAG, "targeted progress already held: targetDeviceId=$targetDeviceId via=$peerLabel dropped=${held.pages.sumOf { it.records.size }} records")
            return
        }
        // The held envelope may carry a whole log (a late joiner); a Bluetooth write carries one small
        // page, so it goes out in pieces. Only the pieces actually written are dropped from the inbox:
        // a link that dies half way costs the piece in flight, and the rest stay queued for the next
        // visit — see MulePullClient.deliverTargetedProgress.
        val pieces = chunkEnvelope(pending, ProgressTuning.BLE_PAGE_RECORDS)
        // Records written after each piece, for the transfer line (one visit writes at most
        // MAX_PAGES_PER_VISIT pieces, see MulePullClient.deliverTargetedProgress).
        val recordsAfterPiece = pieces.take(ProgressTuning.MAX_PAGES_PER_VISIT)
            .runningFold(0L) { acc, piece -> acc + piece.pages.sumOf { it.records.size } }
        showPeerTransfer(TransferKind.RELAY_PROGRESS, 0, recordsAfterPiece.last())
        val result = runCatching {
            muleRepository.deliverTargetedProgress(advertisement, targetDeviceId, pieces) { n ->
                showPeerTransfer(TransferKind.RELAY_PROGRESS, recordsAfterPiece[n], recordsAfterPiece.last())
            }
        }
        showPeerTransfer(TransferKind.VISIT)
        result
            .onSuccess { delivered ->
                val rest = pieces.drop(delivered)
                muleRepository.recordPeerProgressDelivered(targetDeviceId, pieces.take(delivered).flatMap { it.pages })
                if (rest.isEmpty()) {
                    progressRepository.evictTargetedProgress(targetDeviceId)
                } else {
                    progressRepository.replaceTargetedProgress(
                        targetDeviceId,
                        pending.copy(pages = rest.fold(emptyList()) { acc, piece -> mergePages(acc, piece.pages) }, more = false),
                    )
                }
                Log.d(TAG, "targeted progress handed off: targetDeviceId=$targetDeviceId via=$peerLabel pieces=$delivered/${pieces.size}")
            }
            .onFailure { Log.w(TAG, "targeted progress handoff failed: targetDeviceId=$targetDeviceId via=$peerLabel", it) }
    }

    // What is remembered of the peer's progress cursor, as of its last DeviceInfo read here (and any
    // hand-off since). Null until it has been read: a restart empties it.
    private fun peerHeld(deviceId: String, raceLabel: String): ProgressVector? =
        muleRepository.peerProgressVector(deviceId, raceLabel)?.let { parseVector(it) }

    /** Broadcasts whatever this device's own [MuleRepository.announcedRaces] currently holds
     *  (the web app's own currently-loaded race(s), relayed from its WiFi-bridge connection — see
     *  [mobile.racemaster.localserver.AnnouncedRaceRepository]'s own doc) to [advertisement]
     *  — the un-targeted counterpart to [deliverTargetedProgressIfPending] just above: every
     *  peer this phone connects to gets the same list, not just one specific target. A no-op
     *  when there's nothing announced yet, same "not an error, just nothing to do right now"
     *  posture every other gate in this engine already uses. Best-effort — a failed handoff
     *  simply retries on this peer's own next reconnect, same as every other delivery here.
     *
     *  Only when the peer does not already hold this list: [peerKey] is the fingerprint it reported in
     *  the DeviceInfo just read, so a peer that is up to date costs no write, and one that restarted
     *  (reporting "") or runs an older build (also "") is sent it. */
    private suspend fun deliverAnnouncedRacesIfAny(advertisement: AdvertisementDto, peerLabel: String, peerKey: String) {
        val races = muleRepository.announcedRaces.first()
        if (races.isEmpty()) return
        if (announcedRacesFingerprint(races) == peerKey) return
        runCatching { muleRepository.deliverAnnouncedRaces(advertisement, races) }
            .onSuccess { Log.d(TAG, "announced races handed off to peer=$peerLabel") }
            .onFailure { Log.w(TAG, "announced races handoff failed: peer=$peerLabel", it) }
    }

    /** "Forget" a device — purges any live entry for it from [discoveredFlow]/[relayFlow]
     *  right now (rather than waiting out [markUnreachable]'s own drop threshold, which for a
     *  device that's *never* resolved can still take up to [MuleTuning.UNRESOLVED_DROP_THRESHOLD] — see
     *  its own doc for why that's already shorter than a resolved device's, but still not
     *  instant), and deletes its persisted [MuleRepository.knownDevices] roster entry and the
     *  relayed copies it holds for it (so it stops counting as carried — see
     *  [MuleRepository.forgetKnownDevice]). [key] is
     *  whichever identity [mobile.racemaster.mule.MuleModeScreen] had on hand for that row: a resolved device's own
     *  `deviceId` (works for both a still-visible direct entry, since [mergeDeviceInfo] always
     *  keys a resolved entry by its deviceId, and a relay-only entry, matched by
     *  [DiscoveredDevice.deviceId] below rather than its composite `relay:` map key), or an
     *  unresolved ghost's raw BLE address (its only identity — [DiscoveredDevice.deviceId] is
     *  null for those). [MuleRepository.forgetKnownDevice] is always safe to call either way —
     *  see its own doc.
     *
     *  Deliberately not a permanent block/ignore-list: this only clears *current* state. A
     *  direct device is still advertising, so the next [startScan] callback re-discovers it
     *  from scratch (back to "Discovering…") rather than it staying gone — same "reset, not
     *  block" facility already established for Setup Server's "No Server" and Race Details'
     *  "Clear race". */
    fun forgetDevice(key: String) {
        discoveredFlow.value = discoveredFlow.value.filterValues { it.deviceKey != key && it.deviceId != key }
        relayFlow.value = relayFlow.value.filterValues { it.deviceId != key }
        engineScope.launch { muleRepository.forgetKnownDevice(key) }
    }

    /** Folds a freshly-read [DeviceInfo] into [discoveredFlow], keyed by the stable
     *  `deviceId` rather than [oldKey] (a BLE address) — merging into any entry already
     *  tracked under that deviceId instead of creating a duplicate, and overwriting (not
     *  accumulating — see [DiscoveredDevice]'s own doc for why) its outstanding-line count
     *  with this fresh one (info.lastLineNumber minus [lastPulledLineNumber], the delta
     *  already computed by the caller). A successful read is by definition proof of
     *  reachability, so it always clears [DiscoveredDevice.unreachable] and
     *  [DiscoveredDevice.consecutiveFailures], and bumps [DiscoveredDevice.lastReachableAtMillis]
     *  to now. Also upserts [MuleRepository.knownDevices]' persisted roster entry for it —
     *  every successful resolve is exactly the moment this device's name is actually known,
     *  regardless of how long it then stays live in [discoveredFlow] for. */
    private suspend fun mergeDeviceInfo(
        oldKey: String,
        device: DiscoveredDevice,
        info: DeviceInfo,
        lastPulledLineNumber: Long,
        confirmedLineNumber: Long = info.lastLineNumber,
    ) {
        val newKey = info.deviceId
        // What this peer holds of its race's progress right now — offered to a web app that can only
        // reach the peer through this Mule (see RelayManifestEntry.progressVector).
        muleRepository.recordPeerProgressVector(info.deviceId, info.raceLabel, info.progressVector)
        val current = discoveredFlow.value
        val base = current[newKey] ?: device
        val outstanding = (info.lastLineNumber - lastPulledLineNumber).coerceAtLeast(0).toInt()
        val now = System.currentTimeMillis()
        val merged = base.copy(
            deviceKey = newKey,
            // The stored entry's advertisement, not [device]'s: [device] is the snapshot this
            // visit started from, and the scan may have stored a rotated address since — see
            // pullAllVisibleDevices' own matching note. Writing the snapshot back here used to
            // clobber it, so the *next* visit dialed the dead address again.
            advertisement = (current[oldKey] ?: current[newKey])?.advertisement ?: device.advertisement,
            deviceId = newKey,
            deviceName = info.deviceName,
            raceLabel = info.raceLabel,
            unsyncedCount = outstanding,
            lastReachableAtMillis = now,
            consecutiveFailures = 0,
            unreachable = false,
            lastFailureReason = null,
            confirmedLineNumber = confirmedLineNumber,
            lastRealReadAtMillis = now,
        )
        discoveredFlow.value = (current - oldKey - newKey) + (newKey to merged)
        muleRepository.recordDeviceSeen(newKey, info.deviceName)
    }

    /** Records a device that just failed to answer a read. If it's been unreachable
     *  continuously since before its drop threshold ago, drops it from the list entirely.
     *  Otherwise bumps [DiscoveredDevice.consecutiveFailures] and only actually flips
     *  [DiscoveredDevice.unreachable] (turning the list entry red) once that streak reaches
     *  [MuleTuning.UNREACHABLE_FAILURE_THRESHOLD] — see [DiscoveredDevice]'s doc for why a single missed
     *  read shouldn't flip the color on its own.
     *
     *  A device that's never once completed a [DeviceInfo] read (still keyed by its raw BLE
     *  address, [DiscoveredDevice.deviceId] null — see [DiscoveredDevice]'s "Discovering…"
     *  state) gets a much shorter drop grace period than one that's genuinely gone quiet after
     *  being seen properly. That distinction matters because Android periodically rotates a
     *  device's random BLE advertising address for privacy (often every ~15 minutes, and can
     *  be more frequent) — every rotation makes [startScan] treat it as a brand new address
     *  it's never met before, so a device this phone simply can't complete a GATT read
     *  against (out of practical range, mid-connection to someone else, momentarily
     *  overwhelmed by too many concurrent scan hits) piles up an endless trail of
     *  never-resolving "Discovering…" ghosts, one per rotation, if left at the same one-hour
     *  grace period as a properly-known device — confirmed in the field as "lots of stalled
     *  ##:##:## — Discovering… lines" that only cleared by leaving and re-entering Mule
     *  Mode (which just recreates discoveredFlow from empty). A device that *has* resolved
     *  at least once keeps the full hour, so it isn't lost from the list just because the
     *  operator stepped out of range briefly. [cause] is whatever [MulePullClient.readDeviceInfo]
     *  actually threw this time — classified via [describeConnectFailure] and stored on the
     *  surviving entry so its row can show *why*, not just that it failed (see
     *  [DiscoveredDevice.lastFailureReason]'s own doc). */
    private fun markUnreachable(key: String, device: DiscoveredDevice, cause: Throwable? = null) {
        val now = System.currentTimeMillis()
        val dropThreshold = if (device.deviceId == null) MuleTuning.UNRESOLVED_DROP_THRESHOLD else MuleTuning.UNREACHABLE_DROP_THRESHOLD
        if (now - device.lastReachableAtMillis >= dropThreshold.inWholeMilliseconds) {
            // Temporary/diagnostic — see refreshDeviceInfo/pullAllVisibleDevices' own matching
            // log lines. A device stuck at "Discovering…" that keeps getting re-added by a
            // fresh scan callback (see startScan's own doc on BLE address rotation) shows up
            // here as repeated drops under the *same* deviceKey only if the address itself
            // didn't rotate — a genuinely new key each time means this line alone won't catch
            // it, but the raw-scan logging in MulePullClient will.
            Log.d(TAG, "dropping (unresolved=${device.deviceId == null}): key=$key deviceName=${device.deviceName}")
            discoveredFlow.value = discoveredFlow.value - key
            return
        }
        // Built from the stored entry (see mergeDeviceInfo's note) so a failed visit doesn't
        // overwrite a fresher advertisement the scan stored while it was in flight — and, when
        // there is no stored entry any more, leaves the map alone (see [withFailedVisit]).
        discoveredFlow.value = withFailedVisit(
            discoveredFlow.value, key, cause?.let(::describeConnectFailure),
        )
    }

    // Pull-only now — see startPushLoop's own doc for why push was split out into its own,
    // independent loop rather than always running as this function's own last step.
    private suspend fun autoPullIfArmed(confirmationKicked: Boolean = false) {
        if (busyFlow.value) return
        // Deliberately *not* gated on bluetoothOff or login here — pulling from another device
        // over BLE is a purely local operation into Mule's own inbox, and every such device
        // visible should end up captured there (and colored green once caught up) regardless
        // of whether *this* phone is logged in to push anywhere yet (in which case
        // discoveredFlow is simply empty and this loop does nothing). Login/server-sync gates
        // live on the push loop instead (pushIfNeeded() already no-ops quietly if it isn't
        // configured). This device's own "self" status (see selfDevice) is a different story
        // now: since pushToServer builds and confirms self's own data directly against the
        // server rather than staging it into a local inbox first, self's own green/red
        // genuinely does depend on being logged in and reachable — an honest change from the
        // old design, where self could show green the instant it was merely handed off
        // locally, before ever actually reaching the server.
        if (muleRepository.autoSyncStopped.first()) return

        // try/finally, not a bare set-true/set-false either side of the call: MulePullClient's
        // own BleTuning.NATIVE_CONNECT_TIMEOUT/MuleTuning.PULL_TIMEOUT already bound how long a single stuck device can
        // hang pullAllVisibleDevices for, but this is the backstop that guarantees busyFlow
        // still gets cleared even if something unexpected still throws (or a future change
        // reintroduces an unbounded suspend somewhere in that call chain) — without it, every
        // future tick's `if (busyFlow.value) return` guard above would wedge shut forever,
        // exactly the "stuck" symptom this whole timeout pass fixes.
        busyFlow.value = true
        val tickFailure = try {
            // A last-resort ceiling on top of MulePullClient's own per-operation timeouts —
            // this engine's while(isActive) { delay(...); autoPullIfArmed() } loop (see
            // startAutoSyncLoop) is one coroutine, so if this call ever failed to return (any
            // unbounded suspend anywhere in its call chain, present or future), every future
            // pull tick would wedge forever, with nothing left to recover it. Deliberately
            // generous: with several peers queued behind MulePullClient's shared connect
            // permit pool, a legitimate tick can take a while without that being a bug — which is exactly
            // why push no longer waits behind this (see startPushLoop's own doc).
            try {
                withTimeout(MuleTuning.OVERALL_TICK_TIMEOUT) { pullAllVisibleDevices(confirmationKicked = confirmationKicked) }
            } catch (e: TimeoutCancellationException) {
                "Auto-sync timed out this cycle — will retry"
            }
        } finally {
            busyFlow.value = false
        }
        // Self-clearing: a tick with no failures (including one where everything is already
        // synced and there was nothing to attempt) wipes out any earlier stale warning,
        // instead of it sticking around after the connection has actually recovered.
        autoWarningFlow.value = tickFailure
    }

    // Shared by both the own-race leg and the relay leg below: a decrease here is impossible
    // under normal monotonic operation — the only way a source's own reported lastLineNumber can
    // be lower than what's already been pulled from it is if its race identity was reset out
    // from under us (a local race deleted and recreated under the same label — see
    // HistoryAction.NEW_RACE's own doc). Treat it as an unambiguous "pull from scratch" signal:
    // continuing to request "since <our now-stale, too-high cursor>" would return nothing and
    // silently miss the new race — including its own NewRace marker — forever.
    private fun effectiveSince(lastLineNumber: Long, since: Long): Long = if (lastLineNumber < since) 0L else since

    // Every BLE connect attempt in this file against a given peer (the own-race read/pull, a
    // relayed origin's pull, a relay-manifest fetch — all against the same physical peer, even
    // when the data fetched is attributed to a different origin) needs recording the same way —
    // see BluetoothStateRepository.recordConnectAttempt's own doc for what this identifies.
    private fun <T> Result<T>.recordingAttempt(peerLabel: String): Result<T> =
        also { bluetoothStateRepository.recordConnectAttempt(it.isSuccess, peerLabel) }

    /** Pulls from every currently-visible BLE device — no attach step, no per-role limit, no
     *  race-label matching: anything Mule can see, it pulls from. This device's own data is
     *  never "pulled" at all (see [MuleRepository.pushToServer]'s own doc) — pushIfNeeded's own
     *  push call reads it fresh straight from the source, so there's nothing self-specific to
     *  do here. Folds fresh [DeviceInfo] into [discoveredFlow] as it goes so the
     *  nearby-devices list's red/green status stays current even on ticks that don't end up
     *  pulling anything. A device that simply couldn't be reached this tick doesn't set the
     *  returned failure message — that's tracked per-device instead (see [markUnreachable] /
     *  [DiscoveredDevice.consecutiveFailures], shown as a "(missed N)"/"(unreachable)" suffix
     *  on that device's own row — a single shared banner naming only the last unreachable
     *  device of however many was misleading when more than one had actually dropped out).
     *
     *  Beyond each visible peer's own race, this also walks its relay manifest (fetched via
     *  [MuleRepository.pullRelayManifest] whenever [DeviceInfo.relayCount] says there's one —
     *  see [RelayManifestEntry]'s own doc for why that's a separate pull rather than a
     *  [DeviceInfo] field) — whatever *that* peer is separately holding for other, genuinely
     *  different origin
     *  devices — and pulls those the exact same way, just tagged with [PullRequest.originDeviceId]
     *  instead of implicit (see [MuleRepository.pullFrom]'s own doc). The resume cursor for a
     *  relay entry is looked up by its true origin id/race label
     *  ([MuleRepository.lastPulledLineNumber]), never by which peer is currently offering it —
     *  that's the entire loop-prevention mechanism this feature relies on: once this device
     *  already holds an origin's data up to line N, it will never re-request anything below N
     *  from *any* neighbor, direct or relayed, so redundant transfer (and any risk of data
     *  bouncing indefinitely around a multi-mule mesh) is bounded to at most one wasted
     *  "nothing new" round-trip per redundant path, with no hop-count/TTL/visited-device-list
     *  needed. The one required guard is skipping an entry whose origin is *this* device itself
     *  — never re-pull my own data handed back to me by a mule that happened to relay it.
     *  Relay-derived rows land in [relayFlow], rebuilt fresh every tick (see its own doc) rather
     *  than folded into [discoveredFlow] — see [DiscoveredDevice.relayedViaDeviceName]'s doc for
     *  why that separation matters. [dedupRelayRows] drops a relay row the moment its origin
     *  becomes directly BLE-visible, so the same source never doubles up in the list.
     *
     *  Returns a failure message from the last device whose *pull itself* failed (having
     *  already proven reachable via a successful DeviceInfo read) this tick, or null if every
     *  attempt succeeded (including "nothing to pull").
     *
     *  Deliberately does NOT do a real GATT connect+[DeviceInfo] read for every visible device
     *  on every single tick anymore — that unconditional "connect to everyone every
     *  [AUTO_SYNC_INTERVAL]" load is what this whole redesign exists to eliminate (see
     *  [shouldConnect]'s own doc). [force] (from [forceSyncNow]) bypasses that gate entirely,
     *  unconditionally re-checking every visible device right now — exactly matching this
     *  function's pre-existing behavior and [forceSyncNow]'s own "do it right now" contract. */
    private suspend fun pullAllVisibleDevices(force: Boolean = false, confirmationKicked: Boolean = false): String? {
        var tickFailure: String? = null
        val myDeviceId = muleRepository.myDeviceId()
        // Resolved once for the whole tick (not per-device) — see refreshDeviceInfo's own
        // matching doc for why a snapshot up front, rather than re-reading the flow per device,
        // keeps what's offered to every peer this tick consistent with each other.
        val heldProgress = heldProgress()
        // Seeded from last tick's relay rows (see the loop below and its final assembly) —
        // under the new connect-gating, most peers are skipped on most ticks, so relayFlow can
        // no longer be rebuilt purely from whatever this one tick happens to touch (that used
        // to be safe when every peer was connected every tick). A skipped peer's previously
        // reported relay rows are carried forward unchanged; only a peer actually reconnected
        // this tick has its rows replaced with what it reports right now.
        val relayRows = relayFlow.value.filterValues { it.relayedViaDeviceKey in discoveredFlow.value.keys }.toMutableMap()
        val now = System.currentTimeMillis()
        for ((key, _) in discoveredFlow.value.toList()) {
            // Re-read the stored entry here rather than trusting the tick-start snapshot: earlier
            // devices in this same tick can take many seconds each (a connect plus settle delays),
            // and in that time startScan may have stored a newer advertisement for this one — a
            // phone's random address rotates (typically on every disconnect), after which the
            // snapshot's address no longer exists and dialing it fails after ~5s with
            // "Disconnect detected", three times per attempt. Confirmed in a field connection log:
            // "address rotated: mighty-bunting 42:56… -> 7E:02…" followed by dials to 42:56… again.
            // An entry that has gone from the map since the tick started was resolved or dropped in
            // the meantime (a first-sighting connect finishing under its real deviceId removes the
            // address key it started from): visiting the stale snapshot would "discover" a phone
            // already resolved, dialing an address that's usually dead by now.
            val device = discoveredFlow.value[key] ?: continue
            // Its first-sighting resolve is already on the way (or queued) — see refreshDeviceInfo.
            if (key in resolvingKeys) continue
            if (dropIfSupersededByResolved(key, device)) continue
            val decoded = muleRepository.decodeAdvertisedIdentity(device.requiredAdvertisement)
            // Cheap (a local DAO query, no BLE op) — checked ahead of shouldConnect so a
            // pending confirmation can force a reconnect on its own, rather than only ever
            // getting relayed back once some other condition (most likely the 60s
            // MuleTuning.VERIFY_INTERVAL backstop) happens to trigger one anyway. Without this, a device
            // whose advertised counter has nothing left to advance (everything it has is
            // already pulled) could sit fully synced-to-Mule but stuck at "orange" for up to a
            // full MuleTuning.VERIFY_INTERVAL before ever finding out its data reached a real sink.
            val pendingConfirmation = device.deviceId != null &&
                muleRepository.hasSinkConfirmationToRelay(device.deviceId, device.raceLabel)
            val reason = connectReason(
                device, decoded, now, MuleTuning.VERIFY_INTERVAL.inWholeMilliseconds, force,
                pendingConfirmation,
                // A kick means the confirmation is owed right now (the ack just arrived), so no interval.
                if (confirmationKicked) 0L else MuleTuning.CONFIRMATION_RELAY_INTERVAL.inWholeMilliseconds,
            ) ?: continue
            // Concurrent connects app-wide (across this engine and PeerSyncEngine) are now
            // bounded inside MulePullClient itself (see its sharedConnectSemaphore doc) — every
            // muleRepository call below routes through one of its gated primitives, so nothing
            // extra needs to be acquired at this call site.
            visitPeer(device.deviceName) {
                // This peer is being freshly checked this tick — drop whatever relay rows it
                // contributed last time so they don't linger alongside (or diverge from) what it's
                // about to report now; replaced below if it still has any to offer.
                relayRows.entries.removeAll { it.value.relayedViaDeviceKey == key }
                // Every connect attempt below is against this same physical peer (device), even
                // the ones fetching a *relayed* origin's data — see
                // BluetoothStateRepository.recordConnectAttempt's own doc for what this
                // identifies and why it matters that it's this peer, not whichever origin the
                // data happens to be attributed to.
                val peerLabel = device.deviceName.ifBlank { key }
                // Temporary/diagnostic — see refreshDeviceInfo's own matching log lines.
                Log.d(TAG, "periodic connect attempt: key=$key deviceId=${device.deviceId}")
                // device.deviceId/raceLabel (already known — this device has resolved at least
                // once before) let this same connection also deliver any sink confirmation
                // already owed to it, if there is one — see MuleRepository.readDeviceInfo's own
                // doc for why that's now the only reliable way to deliver one: a *separate*
                // reconnect just for the confirmation, moments after this same read's own
                // connect, failed 100% of the time against a real device (always right at
                // BleTuning.NATIVE_CONNECT_TIMEOUT), even though this read's own connect kept succeeding fast and
                // reliably moments earlier. A genuine sink confirmation must reach the operator
                // watching that source regardless of which specific connection carried it.
                // Where readDeviceInfo really connected (see its onDialed doc): every follow-up dial below
                // goes there, not to a snapshot address the peer may have already abandoned.
                // A confirmation kick reuses the link the last visit left open (see HeldLink) when it is
                // recent enough; anything else dials the peer's current address.
                // Taken out of the map for the duration of the visit, so a pending release timer for it cannot cut
                // the link while this visit is using it.
                val previousLink = heldLinks.remove(key)
                val held = if (reason == ConnectReason.CONFIRMATION_DUE && confirmationKicked) {
                    previousLink?.takeIf { System.currentTimeMillis() - it.atMillis <= MuleTuning.CONFIRMATION_LINK_WINDOW.inWholeMilliseconds }
                } else {
                    null
                }
                // A link this visit is not going to reuse (a normal visit dials the peer's current address) is dropped now.
                if (held == null && previousLink != null) releaseLink(previousLink, "visit started on a newer address")
                val visitAdvertisement = held?.advertisement ?: device.requiredAdvertisement
                val visitNow = System.currentTimeMillis()
                bleConnectionLog.log(
                    "visit",
                    "$peerLabel: reason=${reason.label} advertised=${decoded?.lastLineNumber} confirmed=${device.confirmedLineNumber} " +
                        "sinceLastRead=${(visitNow - device.lastRealReadAtMillis) / 1000}s " +
                        "advertChangedAgo=${advertChangedAtMillis.remove(key)?.let { "${(visitNow - it) / 1000}s" } ?: "-"} " +
                        "kick=$confirmationKicked heldLink=${held?.let { "${(visitNow - it.atMillis) / 1000}s old" } ?: "no"}",
                )
                var dialed = visitAdvertisement
                var pulledHere = false
                val periodicResult = runCatching {
                    muleRepository.readDeviceInfo(
                        visitAdvertisement, device.deviceId, device.raceLabel,
                        progressToDeliver = heldProgress,
                        // The read itself can succeed (this device stays green/reachable) even
                        // while its piggybacked sink-confirmation ack keeps failing underneath —
                        // see MulePullClient.readDeviceInfoOnce's own doc for why that's
                        // deliberately non-fatal. Routed into this function's own tickFailure
                        // (same channel as a failed pull below, not autoWarningFlow directly —
                        // autoPullIfArmed unconditionally overwrites autoWarningFlow with
                        // this function's return value right after it returns, so setting the
                        // flow itself from in here would just get clobbered) so a still-broken
                        // confirmation relay — TODO.md's Sony-Mule report — isn't silently
                        // invisible on screen the way it was before this existed.
                        onAckFailure = { reason -> tickFailure = "Confirmation relay to $peerLabel failed: $reason" },
                        // Same reasoning, for a still-broken progress relay.
                        onProgressDeliveryFailure = { reason -> tickFailure = "Progress relay to $peerLabel failed: $reason" },
                        onProgressSending = { sent, total -> showPeerTransfer(TransferKind.SEND_PROGRESS, sent.toLong(), total.toLong()) },
                        freshAdvertisement = { discoveredFlow.value[key]?.advertisement },
                        onDialed = { dialed = it },
                        reuseWindow = if (held != null) MuleTuning.CONFIRMATION_LINK_WINDOW else MuleTuning.SPENT_ADDRESS_REUSE_WINDOW,
                    )
                }
                    .recordingAttempt(peerLabel)
                    .onFailure { Log.w(TAG, "periodic connect failed: key=$key deviceId=${device.deviceId}", it) }
                val freshInfo = periodicResult.getOrNull()
                freshInfo?.let { nameVisit(it.deviceName) }
                showPeerTransfer(TransferKind.VISIT)
                if (freshInfo == null) {
                    markUnreachable(key, device, periodicResult.exceptionOrNull())
                    return@visitPeer
                }
                val since = muleRepository.lastPulledLineNumber(freshInfo.deviceId, freshInfo.raceLabel)
                // See effectiveSince's own doc for what a reset here means and why. Computed
                // again here (not just derived from effectiveSince's result) purely so the
                // pull-decision log line below can report it.
                val raceLikelyReset = freshInfo.lastLineNumber < since
                val effectiveSince = effectiveSince(freshInfo.lastLineNumber, since)
                mergeDeviceInfo(key, device, freshInfo, effectiveSince)
                deliverTargetedProgressIfPending(dialed, freshInfo.deviceId, peerLabel, peerHeld(freshInfo.deviceId, freshInfo.raceLabel))
                deliverAnnouncedRacesIfAny(dialed, peerLabel, freshInfo.annKey)
                val hasNewData = freshInfo.lastLineNumber - effectiveSince > 0
                Log.d(TAG, "pull decision: key=$key deviceId=${freshInfo.deviceId} lastLineNumber=${freshInfo.lastLineNumber} since=$effectiveSince raceLikelyReset=$raceLikelyReset hasNewData=$hasNewData")
                bleConnectionLog.log("visit", "$peerLabel: pull decision since=$effectiveSince last=${freshInfo.lastLineNumber} hasNewData=$hasNewData relayCount=${freshInfo.relayCount}")
                if (hasNewData) {
                    val result = runCatching {
                        pullInPages(
                            firstSince = effectiveSince,
                            sourceLastLineNumber = freshInfo.lastLineNumber,
                            currentSince = { muleRepository.lastPulledLineNumber(freshInfo.deviceId, freshInfo.raceLabel) },
                        ) { since, maxRecords ->
                            showPeerTransfer(TransferKind.PULL, since - effectiveSince, freshInfo.lastLineNumber - effectiveSince)
                            muleRepository.pullFrom(
                                dialed,
                                freshInfo.raceLabel,
                                freshInfo.deviceId,
                                freshInfo.deviceName,
                                since,
                                maxRecords = maxRecords,
                            ).also { got -> bleConnectionLog.log("pull", "page: $peerLabel since=$since got=$got of last=${freshInfo.lastLineNumber}") }
                        }
                    }.recordingAttempt(peerLabel)
                    showPeerTransfer(TransferKind.VISIT)
                    result.getOrNull()?.let { if (it > 0) { pulledRecordsCounter.addAndGet(it); pushKick.trySend(Unit); pulledHere = true } }
                    bluetoothStateRepository.recordTransferOutcome(result.isSuccess, freshInfo.deviceId)
                    result.onFailure {
                        tickFailure = "Auto-pull failed: ${it.message}"
                        bleConnectionLog.log("visit", "$peerLabel: pull failed since=$effectiveSince last=${freshInfo.lastLineNumber}: ${it.javaClass.simpleName}: ${it.message}")
                    }
                    result.onSuccess {
                        // Reflects the drop in outstanding lines immediately rather than waiting for
                        // the next periodic refresh, up to AUTO_SYNC_INTERVAL later.
                        runCatching {
                            muleRepository.readDeviceInfo(
                                dialed,
                                progressToDeliver = heldProgress,
                                onProgressSending = { sent, total -> showPeerTransfer(TransferKind.SEND_PROGRESS, sent.toLong(), total.toLong()) },
                                freshAdvertisement = { discoveredFlow.value[key]?.advertisement },
                            )
                        }
                            .recordingAttempt(peerLabel)
                            .getOrNull()?.let {
                                val newSince = muleRepository.lastPulledLineNumber(it.deviceId, it.raceLabel)
                                mergeDeviceInfo(key, device, it, newSince)
                            }
                    }
                }

                // A separate, chunked pull rather than something freshInfo already carries — see
                // RelayManifestEntry's own doc for why DeviceInfo only ever reports a relayCount.
                // Only bothered with when that count says there's something to fetch, so a leaf
                // Time/Bibs/CP phone (always relayCount == 0) never pays this extra round trip.
                val relayEntries = if (freshInfo.relayCount > 0) {
                    runCatching { muleRepository.pullRelayManifest(dialed) }
                        .recordingAttempt(peerLabel)
                        .getOrElse { emptyList() }
                } else {
                    emptyList()
                }

                // Phase 3 relay-forward: [relayEntries] just proved this peer can reach each of
                // these origins (it's already relaying their records) — for any one of them this
                // device happens to be holding a targeted progress payload for, hand it off here
                // too, tagged for that origin, letting the peer either deliver it directly (if
                // the origin turns out to be itself) or cache-and-forward it again the exact same
                // way. Deliberately uses the raw relayEntries, not relevantRelayEntries below
                // (which excludes this device's own id — irrelevant here, since nothing would
                // ever cache a targeted entry addressed to this device's own id under this path;
                // case-1 direct delivery just above already covers that).
                for (entry in relayEntries) {
                    deliverTargetedProgressIfPending(dialed, entry.originDeviceId, peerLabel, entry.progressVector?.let { parseVector(it) })
                }

                for (entry in relevantRelayEntries(myDeviceId, relayEntries)) {
                    val relayKey = "relay:${entry.originDeviceId}:${entry.originRaceLabel}"
                    val relaySince = muleRepository.lastPulledLineNumber(entry.originDeviceId, entry.originRaceLabel)
                    // Never the "pull from scratch" reset that effectiveSince gives a direct read. A relay
                    // reporting less than this device already holds of the origin is simply behind (it
                    // copies the origin on its own schedule), not evidence that the origin's race was
                    // reset: only the origin itself can say that. Treating it as a reset re-pulled the
                    // origin's log from line 0 through the relay, and the batch's NewRace marker then
                    // wiped every row already held (see storePulledRecords), over and over.
                    val effectiveRelaySince = relaySince
                    val outstanding = (entry.lastLineNumber - effectiveRelaySince).coerceAtLeast(0).toInt()
                    relayRows[relayKey] = DiscoveredDevice(
                        deviceKey = relayKey,
                        advertisement = null,
                        deviceId = entry.originDeviceId,
                        deviceName = entry.originDeviceName,
                        raceLabel = entry.originRaceLabel,
                        unsyncedCount = outstanding,
                        relayedViaDeviceName = freshInfo.deviceName,
                        relayedViaDeviceKey = key,
                    )
                    val relayHasPendingConfirmation = muleRepository.hasSinkConfirmationToRelay(entry.originDeviceId, entry.originRaceLabel)
                    if (entry.lastLineNumber - effectiveRelaySince <= 0 && !relayHasPendingConfirmation) continue
                    val relayResult = runCatching {
                        pullInPages(
                            firstSince = effectiveRelaySince,
                            sourceLastLineNumber = entry.lastLineNumber,
                            currentSince = { muleRepository.lastPulledLineNumber(entry.originDeviceId, entry.originRaceLabel) },
                        ) { since, maxRecords ->
                            // With nothing outstanding this pull exists only to deliver an owed
                            // confirmation: say so rather than "0 of 0 records".
                            if (entry.lastLineNumber > effectiveRelaySince) {
                                showPeerTransfer(
                                    TransferKind.PULL, since - effectiveRelaySince, entry.lastLineNumber - effectiveRelaySince,
                                    peer = "${entry.originDeviceName} (via $visitingName)",
                                )
                            } else {
                                showPeerTransfer(TransferKind.CONFIRM, peer = "${entry.originDeviceName} (via $visitingName)")
                            }
                            muleRepository.pullFrom(
                                dialed,
                                sourceRaceLabel = entry.originRaceLabel,
                                sourceDeviceId = entry.originDeviceId,
                                sourceDeviceName = entry.originDeviceName,
                                sinceLineNumber = since,
                                requestOriginDeviceId = entry.originDeviceId,
                                requestOriginRaceLabel = entry.originRaceLabel,
                                maxRecords = maxRecords,
                            )
                        }
                    }.recordingAttempt(peerLabel)
                    showPeerTransfer(TransferKind.VISIT)
                    relayResult.getOrNull()?.let { if (it > 0) { pulledRecordsCounter.addAndGet(it); pushKick.trySend(Unit) } }
                    bluetoothStateRepository.recordTransferOutcome(relayResult.isSuccess, freshInfo.deviceId)
                    relayResult.onFailure {
                        tickFailure = "Auto-pull failed: ${it.message}"
                        bleConnectionLog.log("visit", "$peerLabel: relay pull of ${entry.originDeviceName} failed: ${it.javaClass.simpleName}: ${it.message}")
                    }
                    relayResult.onSuccess {
                        val newSince = muleRepository.lastPulledLineNumber(entry.originDeviceId, entry.originRaceLabel)
                        val newOutstanding = (entry.lastLineNumber - newSince).coerceAtLeast(0).toInt()
                        relayRows[relayKey] = relayRows.getValue(relayKey).copy(unsyncedCount = newOutstanding)
                    }
                }
                // Just pulled something from this peer: if a sink is about to confirm it, wait for that here, on the
                // open link, and hand the confirmation back now (see MuleTuning.SINK_CONFIRMATION_WAIT).
                var confirmedInVisit = false
                if (pulledHere && muleRepository.sinkLikelyToConfirm()) {
                    val waitStarted = System.currentTimeMillis()
                    val deadline = waitStarted + MuleTuning.SINK_CONFIRMATION_WAIT.inWholeMilliseconds
                    while (System.currentTimeMillis() < deadline && !muleRepository.hasSinkConfirmationToRelay(freshInfo.deviceId, freshInfo.raceLabel)) {
                        delay(200.milliseconds)
                    }
                    if (muleRepository.hasSinkConfirmationToRelay(freshInfo.deviceId, freshInfo.raceLabel)) {
                        showPeerTransfer(TransferKind.CONFIRM)
                        confirmedInVisit = runCatching {
                            muleRepository.readDeviceInfo(
                                dialed, freshInfo.deviceId, freshInfo.raceLabel,
                                onAckFailure = { reason -> tickFailure = "Confirmation relay to $peerLabel failed: $reason" },
                                onDialed = { dialed = it },
                                reuseWindow = MuleTuning.CONFIRMATION_LINK_WINDOW,
                            )
                        }.recordingAttempt(peerLabel).isSuccess
                        showPeerTransfer(TransferKind.VISIT)
                    }
                    bleConnectionLog.log(
                        "visit",
                        "$peerLabel: waited ${(System.currentTimeMillis() - waitStarted) / 1000.0}s for a sink, confirmation ${if (confirmedInVisit) "delivered in this visit" else "not yet owed"}",
                    )
                }
                val link = HeldLink(dialed, System.currentTimeMillis())
                if (confirmedInVisit || (reason == ConnectReason.CONFIRMATION_DUE && confirmationKicked)) {
                    // The confirmation has gone over this link: nothing left to hold it for.
                    releaseLink(link, "confirmation delivered")
                } else {
                    heldLinks[key] = link
                    releaseHeldLinkSoon(key, link)
                }
            }
        }
        val directDeviceIds = discoveredFlow.value.values.mapNotNull { it.deviceId }.toSet()
        relayFlow.value = dedupRelayRows(directDeviceIds, relayRows)
        return tickFailure
    }

    /** Immediate one-off pull-from-everything-visible + push, regardless of the stopped
     *  flag — doesn't itself resume auto-sync, it's just "do it right now". `pushIfNeeded`
     *  (called with auto=false below) always sets `statusMessageFlow` itself to the real
     *  outcome ("Pushed N records", "Push failed: ...", "Nothing to push", etc.) — don't
     *  stomp on that with a blanket "success" message afterwards, or a genuine push failure
     *  becomes invisible to the operator. */
    fun forceSyncNow() {
        engineScope.launch {
            // No bluetoothOff/serverSyncOff guard here — same reasoning as
            // autoPullIfArmed: this degrades gracefully (pullAllVisibleDevices' BLE loop
            // is naturally a no-op with an empty discoveredFlow, and pushIfNeeded checks
            // serverSyncOff itself), rather than needing to know about every combination here.
            //
            // try/finally — see autoPullIfArmed's own doc for why: without it, a stuck
            // device (bounded now, but still worth the backstop) would leave this button
            // permanently disabled (isBusy never clears) rather than just this one tick failing.
            //
            // The push runs alongside the Bluetooth pull, not after it: they use different radios
            // (HTTP over WiFi/mobile data vs BLE), so neither has to wait for the other — a long pull
            // used to hold the push back, and a slow push the "done" message. What the pull stores is
            // pushed by a second pass once it ends, but only if it stored anything.
            coroutineScope {
                val push = launch { pushIfNeeded(auto = false) }
                val pulledBefore = pulledRecordsCounter.get()
                busyFlow.value = true
                try {
                    pullAllVisibleDevices(force = true)
                } finally {
                    busyFlow.value = false
                }
                push.join()
                if (pulledRecordsCounter.get() != pulledBefore) pushIfNeeded(auto = false)
            }
            autoWarningFlow.value = null
        }
    }

    // Deliberately no local-only unsyncedCount shortcut here (there used to be one, skipping
    // the network round-trip on an auto tick whenever every local row already *looked*
    // synced) — pushToServer() itself always re-checks the server's actual stored state (see
    // its own doc) and only marks a row synced once that fresh check confirms it, which is
    // exactly what catches a server-side file that's gone missing (deleted, corrupted, a
    // restored-from-backup server, ...): a row this device already believes is synced would
    // otherwise never get re-sent, since the local unsyncedCount gate would keep skipping the
    // one check that could ever notice the server no longer has it. So every sync attempt,
    // automatic or manual, always runs the real reconciliation once logged in — this is a
    // deliberate trade of a bit of extra network chatter (a status check per distinct race
    // label this device has ever held, every ~10s) for self-healing against server data loss
    // without needing an operator to notice and hit Force Sync.
    private suspend fun pushIfNeeded(auto: Boolean): Int = pushMutex.withLock {
        if (muleRepository.serverSyncOff.first()) {
            if (!auto) statusMessageFlow.value = "Can't push while server sync is off"
            return@withLock 0
        }
        if (!muleRepository.isLoggedIn.first()) {
            if (!auto) statusMessageFlow.value = "Push failed: not logged in"
            return@withLock 0
        }
        // try/finally, same reasoning as the pull-phase callers above — pushBusyFlow (not
        // busyFlow), see its own doc for why the two are separate now.
        pushBusyFlow.value = true
        val result = try {
            runCatching {
                muleRepository.pushToServer(force = !auto, onChunk = { raceLabel, sent, total ->
                    transferTracker.set(
                        SERVER_PUSH_SLOT,
                        MuleTransfer(TransferKind.SERVER_PUSH, raceLabel, sent, total),
                    )
                })
            }
        } finally {
            pushBusyFlow.value = false
            transferTracker.clear(SERVER_PUSH_SLOT)
        }
        pushResultMessage(auto, result)?.let { statusMessageFlow.value = it }
        result.getOrNull() ?: 0
    }

    // One push at a time: the timer loop, a manual Force Sync and the push kick below can all arrive together,
    // and two overlapping pushes would each send what the other is still sending.
    private val pushMutex = kotlinx.coroutines.sync.Mutex()

    // Set when a pull has just stored new records, so they reach the server now rather than on the push loop's
    // next tick (up to AUTO_SYNC_INTERVAL later). Conflated: pulls landing while a push runs are one more push.
    private val pushKick = Channel<Unit>(Channel.CONFLATED)

    // Rows a push sends are only marked confirmed by the NEXT push, whose status check shows the server holds them
    // (see MuleRepository.pushToServer's doc: `added` is a bare count). Waiting for the timer for that second push
    // doubled the delay before the leaf could be told; when a push added anything, the confirming one follows
    // straight away. Its confirmation then wakes the revisit to the leaf (MuleRepository.confirmationOwed).
    private fun startPushKickLoop() {
        engineScope.launch {
            for (ignored in pushKick) {
                val added = pushIfNeeded(auto = true)
                if (added > 0) pushIfNeeded(auto = true)
            }
        }
    }

    fun dismissStatusMessage() {
        statusMessageFlow.value = null
    }

    companion object {
        private const val TAG = "MuleSyncEngine"
        // Centralised in MuleGattProfile so every puller on this protocol (this engine's own
        // auto-sync loop included) shares one cadence rather than each hardcoding its own copy —
        // see MuleGattProfile.RECOMMENDED_POLL_INTERVAL_MS's own doc. This is the *reported*
        // value — never jittered itself; see startAutoSyncLoop's own doc for why the actual delay used internally below
        // is a randomized variant of this, not this constant directly.
        private val AUTO_SYNC_INTERVAL = MuleGattProfile.RECOMMENDED_POLL_INTERVAL_MS.milliseconds

        // Never a real BLE address (those are always MAC-formatted), so this can't collide
        // with a genuinely discovered device's deviceKey/deviceId.
        private const val SELF_DEVICE_KEY = "self"

        /** What a transfer line calls a phone whose name has not been read yet. */
        private const val UNNAMED_PEER = "a nearby phone"
        private const val SERVER_PUSH_SLOT = "server-push"
        private const val SERVER_FETCH_SLOT = "server-fetch"
    }
}
