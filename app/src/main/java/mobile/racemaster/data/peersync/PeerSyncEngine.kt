package mobile.racemaster.data.peersync

import android.util.Log
import mobile.racemaster.data.ble.AdvertisementDto
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import mobile.racemaster.data.db.entity.HistoryMode
import mobile.racemaster.data.mule.BleConnectionLog
import mobile.racemaster.data.mule.BluetoothStateRepository
import mobile.racemaster.data.mule.MuleGattProfile
import mobile.racemaster.data.mule.MuleRepository
import mobile.racemaster.data.mule.SyncRecord
import mobile.racemaster.data.mule.collectScanResiliently
import mobile.racemaster.data.mule.toSyncRecord
import mobile.racemaster.data.repository.CountModeRepository
import mobile.racemaster.data.repository.RaceRepository
import mobile.racemaster.data.settings.SettingsRepository
import mobile.racemaster.data.settings.toHistoryMode

/**
 * Fast same-mode peer sync: lets several phones running the *same* mode for the *same* race (e.g.
 * several Count phones covering a start pen, several Bibs/Finish phones at the finish) converge on
 * shared state fast while nearby. Restricted, mesh-wide, to exactly one bidirectional pair at a
 * time (TODO.md: "restrict peers to 2... one as central one as peripheral... the rest not in the
 * loop") — never a per-device fan-out: with 2+ same-group peers in range of each other, every one
 * of them shows a picker (see [peerChoices]/[setPeerSelected]), and only once two of them have
 * explicitly, mutually picked each other (see [resolvePairingOutcome]) does that one pair start
 * syncing; whichever other phones aren't part of it are told so (see [excludedNotice]) rather than
 * silently sitting idle. For the one confirmed pair, the two devices deterministically negotiate
 * which one dials (see [ownShortDeviceId]'s own call site in [startPullLoop]) so there is ever
 * only one BLE connection for it, carrying a bidirectional, ack-less (sequence-numbered,
 * gap-detected-and-resent rather than redone-from-scratch — see [MuleGattProfile.PeerHello]/
 * [MuleGattProfile.PeerSince]/[MuleGattProfile.ResendRequest]) exchange of both sides' new history
 * rows, merged into [PeerSyncRepository] on whichever side receives them.
 *
 * Deliberately its own standalone engine, not a part of
 * [mobile.racemaster.data.mule.MuleSyncEngine] — an earlier version of this feature was built as
 * an extension of Mule Mode's own scan/pull machinery, which meant it only ever ran while this
 * device also had Mule syncing enabled (a separate, Mule-relay-specific setting most Count/Bibs
 * stations have no reason to turn on) and quietly stopped the moment Mule's own engine stopped
 * (e.g. the operator hitting Exit). Neither is remotely what "two Count phones at the pen should
 * notice each other" needs. This engine instead:
 *
 * - Uses [MuleRepository.scanForDevices] directly for discovery — the same shared scan session
 *   Mule Mode/BeaconScanEngine already use (see that function's own doc for why it's one shared
 *   native scan, not a second independent one), but subscribed to on its own, with no dependency
 *   on [mobile.racemaster.data.mule.MuleSyncEngine]'s own discoveredFlow/connect bookkeeping.
 * - Exchanges a selected peer's rows via [MuleRepository.exchangePeerData], never
 *   [MuleRepository.pullFrom]/[MuleRepository.pull] — that pair always stages whatever it
 *   receives into this device's own relay-to-server inbox, which would wrongly turn every Count
 *   phone into a server relay for its peers' data (see [MuleRepository.exchangePeerData]'s own
 *   doc).
 * - Is started/stopped as its own independent sibling of [mobile.racemaster.data.mule.MuleSyncEngine]
 *   from [mobile.racemaster.data.mule.PeripheralSyncService] (see that class's own `onCreate`),
 *   so it keeps running in the background for the whole process's life exactly as that engine
 *   does, without the two having any dependency on each other at all.
 *
 * This independence is also why it lives in its own `data.peersync` package rather than
 * `data.mule`: Mule Mode's own transport is due to change (TODO.md's "Mule mode tweak" — a local
 * HTTP server replacing its own BLE relay machinery), and this feature has nothing to do with that
 * change — it only needs the two phones' own GATT connection, which keeps existing regardless.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PeerSyncEngine(
    private val muleRepository: MuleRepository,
    private val raceRepository: RaceRepository,
    private val settingsRepository: SettingsRepository,
    private val peerGroupDetector: PeerGroupDetector,
    private val peerSyncRepository: PeerSyncRepository,
    private val bluetoothStateRepository: BluetoothStateRepository,
    private val bleConnectionLog: BleConnectionLog,
    // Only needed for the Part 3 push direction's own countStatusOnly query (mirrors
    // PeripheralSyncService.computeCountStatusEventsPayload's identical use) — every other
    // dependency here predates that and is unchanged.
    private val countModeRepository: CountModeRepository,
) {
    // Same reasoning as MuleSyncEngine's own identically-named field: a background engine that
    // talks to arbitrary other phones over BLE must never let a stray uncaught exception take
    // down the whole app.
    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e(TAG, "Uncaught exception in PeerSyncEngine — swallowed to avoid crashing the app", throwable)
    }
    private var engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)

    private data class NearbyPeer(val advertisement: AdvertisementDto, val decoded: MuleGattProfile.AdvertisedIdentity, val lastSeenAtMillis: Long)

    // raceId/raceStartedAtMillis are fetched once here (reusing computeOwnContextFlow's own
    // observeRace call) rather than separately per peer per tick in pullFromPeerIfNeeded's own
    // Part 3 push-direction query — both are needed there (raceId to query
    // raceRepository/countModeRepository against, raceStartedAtMillis for toSyncRecord).
    private data class OwnContext(val raceId: Long?, val groupKey: String?, val mode: HistoryMode?, val raceStartedAtMillis: Long?)

    private val nearbyPeersFlow = MutableStateFlow<Map<String, NearbyPeer>>(emptyMap())
    private val ownContextFlow = MutableStateFlow(OwnContext(null, null, null, null))

    private val hasSameGroupPeerNearbyFlow = MutableStateFlow(false)
    val hasSameGroupPeerNearby: StateFlow<Boolean> = hasSameGroupPeerNearbyFlow.asStateFlow()

    // This device's own last-requested LOW_LATENCY scan state — see startDetectionLoop's own
    // `wantsLowLatencyScanning` doc; tracked separately from hasSameGroupPeerNearbyFlow since the
    // two conditions (nearby vs. active) differ now.
    @Volatile
    private var lowLatencyScanRequested = false

    // The last "pick inputs" line logged by the detection loop — see where it's built.
    private var lastLoggedPickInputs: String? = null

    // How long this device's own CURRENT pick has been completely absent from nearbyIds — null
    // whenever it isn't missing at all (seen this very tick, or there's no pick to begin with).
    // See recomputeOwnPick's own doc for why this exists: a scanner that's genuinely still
    // nearby can still report a tick with zero matching peers at all (confirmed live — see
    // PICK_MISSING_GRACE_PERIOD's own doc), and without this, that single tick would otherwise
    // immediately wipe an already-confirmed pick/pairing, flickering the operator-facing "Paired
    // with..." status (see RaceProgressSummary.pairedPeerNames' own doc) even while the
    // underlying confirmed-pair sync (which tracks its target via the separate, sticky
    // lastKnownPartnerIdFlow instead) keeps working the whole time.
    @Volatile
    private var pickMissingSinceMillis: Long? = null

    // Same-group peers' own full device names (e.g. "swift-puffin"), for on-screen display
    // (CountModeScreen/EntryModeHeaderInfo). Sorted/distinct purely for stable, de-duplicated
    // display — nothing here depends on ordering.
    private val nearbyPeerNamesFlow = MutableStateFlow<List<String>>(emptyList())
    val nearbyPeerNames: StateFlow<List<String>> = nearbyPeerNamesFlow.asStateFlow()

    /** One nearby same-group peer, as offered to the operator whenever more than one of them is
     *  nearby at once and no confirmed pair has settled yet — see [peerChoices]'s own doc. */
    data class SelectablePeer(val shortDeviceId: Long, val name: String, val isSelected: Boolean)

    // This device's own explicit (or, with exactly one nearby, auto-) pick — see
    // setPeerSelected/recomputeOwnPick. Only this device's HALF of the handshake: the actual
    // synced-with partner additionally requires that peer to report the identical pick back (see
    // resolvePairingOutcome) — TODO.md's "restrict peers to 2"/"one as central one as
    // peripheral... the rest not in the loop" is a MESH-WIDE constraint (exactly one bidirectional
    // pair may exist among any set of mutually-visible same-group phones), not a per-device
    // fan-out cap, so one side's own pick alone is never enough to start syncing. Keyed by
    // AdvertisedIdentity.shortDeviceId — same reasoning as fullDeviceNamesFlow/peerBackoffState's
    // own key choice, stable across a peer's advertised BLE address rotating.
    private val ownPickFlow = MutableStateFlow<Long?>(null)

    // Whether some mode screen is actually the one driving this device's peer-sync
    // participation right now — see setActive's own doc. Defaults FALSE, not true: confirmed
    // live as a real bug with the previous true default — a phone sitting on Mode Picker, having
    // never opened Count/Bibs Mode at all this app session (so neither setActive(true) nor
    // setActive(false) has ever run), still has a persisted settingsRepository.activeRaceId/
    // appMode from a race set up earlier — plenty for buildScanResponseData to compute a
    // matching, real group identity from — and a `true` default meant it got treated as "a
    // screen IS actively driving this" despite no screen ever having opened, so it kept
    // advertising as a normal pairing candidate to every other nearby phone. Defaulting false
    // means a phone genuinely has to open a mode screen (which calls setActive(true) as the very
    // first thing it does) before it's ever treated as actively participating.
    // Public so PeripheralSyncService's own advertised-identity computation can react to it too
    // (see screenActive's own doc below) — setActive alone only ever stopped THIS device's own
    // auto-pick; it never changed what this device broadcasts, so a phone that exited its mode
    // screen via Home/Back (settingsRepository.appMode/activeRaceId deliberately left untouched,
    // resumable) kept advertising the identical group identity and so kept showing up as a
    // pairing CANDIDATE in every other nearby device's own picker — confirmed live as a real bug,
    // not just a theoretical one.
    private val screenActiveFlow = MutableStateFlow(false)
    val screenActive: StateFlow<Boolean> = screenActiveFlow.asStateFlow()

    // This device's own current pick, broadcast via the advertised identity's own pickHint field
    // (see MuleGattProfile.pickHint's own doc) — the mechanism that lets every other nearby peer
    // learn this device's pick with no connect of its own needed. Exposed both as a plain getter
    // (PeripheralSyncService reads this synchronously when building each scan-response payload)
    // and as a StateFlow (so it can also trigger a prompt advertising refresh the moment it
    // changes — see PeripheralSyncService.observeOwnPick's own doc for why this can't just wait
    // for some other signal to happen to refresh it too).
    val ownPickedPeerId: Long? get() = ownPickFlow.value
    val ownPick: StateFlow<Long?> = ownPickFlow.asStateFlow()

    // The two-sided, confirmed result of comparing picks — see PairingOutcome's own doc. Every
    // nearby peer's own pick is read straight off its broadcast advertisement every detection
    // tick (see pickHint's own doc) — no separately-maintained flow needed for it any more.
    private val pairingOutcomeFlow = MutableStateFlow<PairingOutcome>(PairingOutcome.Undecided)

    // This device's own confirmed sync partner, once resolved — the only thing startPullLoop
    // actually acts on (never the raw, one-sided ownPickFlow above, which the other side hasn't
    // necessarily reciprocated yet). Also exposed publicly so PeripheralSyncService can tell
    // "genuinely mid-connect, steady-state Paired" apart from "still Undecided/negotiating" — see
    // its own recomputeSuppression doc for why that distinction, not merely active+nearby, is
    // what should actually protect this device's BLE address from churning.
    private val confirmedPartnerIdFlow = MutableStateFlow<Long?>(null)
    val confirmedPartnerId: StateFlow<Long?> = confirmedPartnerIdFlow.asStateFlow()

    // Sticky across a pairing being lost (NOT cleared just because resolvePairingOutcome has
    // already stopped reporting Paired) — see partnerLastSeenAtMillis's own doc for why this
    // needs to outlive the pairing itself. Overwritten the moment a DIFFERENT partner is
    // confirmed; cleared only by setActive(false)/stop() (a genuine new episode).
    private val lastKnownPartnerIdFlow = MutableStateFlow<Long?>(null)

    // The last time this device actually received a BLE advertisement from
    // lastKnownPartnerIdFlow's own peer — updated every detection tick straight from
    // nearbyPeersFlow's own NearbyPeer.lastSeenAtMillis, deliberately NOT gated behind
    // nearbyPeersFlow's own pruning (PEER_PRESENCE_TIMEOUT/PRUNE_INTERVAL, up to ~20s —
    // generous on purpose, for MESH-reshuffling stability, see those constants' own docs). A
    // consumer that needs a much FASTER "is my partner actually still around" signal (TODO.md's
    // "walked away from the pen" presumption, confirmed live as too slow when built against
    // selectedPeerNames/the mesh's own pairing-outcome transition instead) can measure staleness
    // directly off this raw timestamp — it already reflects the true last-sighting instant,
    // frozen the moment advertisements actually stop arriving, with no extra latency layered on
    // top by this engine. Stays at its last known value (not reset to null) once that peer's own
    // nearbyPeersFlow entry is eventually pruned — by then several times this feature's own
    // detection threshold has already passed, so the frozen value is exactly what's wanted; only
    // a genuinely fresh sighting (or setActive(false)/stop()/a new partner) ever changes it again.
    private val partnerLastSeenAtMillisFlow = MutableStateFlow<Long?>(null)
    val partnerLastSeenAtMillis: StateFlow<Long?> = partnerLastSeenAtMillisFlow.asStateFlow()

    // The subset of nearbyPeerNames this device is actually syncing with (at most one, now that
    // a pair is mesh-wide rather than a per-device fan-out) — what every mode screen's
    // "Nearby: ..." line displays in place of the raw nearbyPeerNames, so a merely-visible-but-
    // not-yet-confirmed peer isn't shown as though it were already converging.
    private val selectedPeerNamesFlow = MutableStateFlow<List<String>>(emptyList())
    val selectedPeerNames: StateFlow<List<String>> = selectedPeerNamesFlow.asStateFlow()

    // Non-empty only while genuinely undecided (more than one same-group peer nearby, no
    // confirmed pair resolved yet) — the inline picker UI (RaceProgressSummary/
    // EntryModeHeaderInfo) only ever renders then, exactly the "shown only when there's an
    // actual choice" behavior confirmed via this feature's own AskUserQuestion earlier in its
    // design. Lets every operator in a 3+-phone group see and explicitly agree on the same one
    // pair; see excludedNotice for what a phone that isn't part of it sees instead.
    private val peerChoicesFlow = MutableStateFlow<List<SelectablePeer>>(emptyList())
    val peerChoices: StateFlow<List<SelectablePeer>> = peerChoicesFlow.asStateFlow()

    /** Shown once this device has confirmed (via [resolvePairingOutcome]) that some OTHER mutual
     *  pair has formed among the nearby same-group peers, excluding it — see TODO.md's "the
     *  dropped ones should detect they've been dropped and exit count mode". Carries the two
     *  paired devices' own display names purely for that message. This engine has no navigation
     *  of its own to perform — the screen's own dismiss action on this notice is expected to be
     *  the exact same stopMode()+onHome() the existing "Stop Mode" dialog already uses (confirmed
     *  via this feature's own AskUserQuestion), which naturally clears this device's own
     *  OwnContext and lets this flow settle back to null on its own. */
    data class ExcludedNotice(val pairedName1: String, val pairedName2: String)
    private val excludedNoticeFlow = MutableStateFlow<ExcludedNotice?>(null)
    val excludedNotice: StateFlow<ExcludedNotice?> = excludedNoticeFlow.asStateFlow()

    /** Sets (or clears) this device's own pick — always replaces whatever was previously picked,
     *  since exactly one pick (or none) is ever meaningful now; see [ownPickFlow]'s own doc for
     *  why this alone doesn't yet start any syncing. Only meaningful while [peerChoices] is
     *  non-empty — with one or zero nearby, [startDetectionLoop]'s own auto-pick (see
     *  [recomputeOwnPick]) already settles it and there's nothing for the operator to toggle. */
    fun setPeerSelected(shortDeviceId: Long, selected: Boolean) {
        ownPickFlow.value = if (selected) shortDeviceId else null
    }

    /** Lets a mode screen's own ViewModel mark whether it's actually the one currently driving
     *  peer sync for this device — TODO.md's "one of the pair exiting the count mode screen must
     *  implicitly un-pair itself". Setting false immediately releases this device's own pick (so
     *  a still-nearby former partner stops being resynced with) and, via [screenActiveFlow],
     *  prevents [startDetectionLoop]'s own auto-pick from silently reclaiming it the very next
     *  tick — merely clearing [ownPickFlow] alone wouldn't be enough, since [recomputeOwnPick]
     *  would just re-pick the same still-nearby peer again if it's the only one around. Setting
     *  true (e.g. a mode screen's own `init {}`) re-enables normal auto-pick/picker behavior from
     *  a clean slate, same as a first encounter. */
    fun setActive(active: Boolean) {
        screenActiveFlow.value = active
        if (!active) {
            ownPickFlow.value = null
            // A genuinely new episode starts the next time this is set true (a fresh init{}) —
            // don't let a stale partner/timestamp from the mode just exited leak into whatever
            // comes next.
            lastKnownPartnerIdFlow.value = null
            partnerLastSeenAtMillisFlow.value = null
        }
    }

    // A peer's full device name, learned two ways — keyed by AdvertisedIdentity.shortDeviceId
    // rather than nearbyPeersFlow's own volatile BLE-address key, so it survives that address
    // rotating (see shortDeviceId's own doc) and stays matchable against whatever's currently in
    // nearbyPeersFlow. The advertised identity's own deviceName is abbreviated (see
    // MuleGattProfile.abbreviateDeviceName's own doc) to fit the scan-response budget —
    // "mighty-bunting" arrives as "myb" — so nearbyPeerNamesFlow below prefers a full name from
    // here once one's actually been learned, falling back to the abbreviated advertised one until
    // then. Learned either (a) on this device's own CENTRAL side, from the peer's DeviceInfo read
    // at the top of pullFromPeerIfNeeded, or (b) on this device's own PERIPHERAL side, via
    // recordFullDeviceName below — the only way a peripheral ever learns anything about who just
    // connected to it, since BLE's own central/peripheral asymmetry means it can never dial out
    // and read the other side's DeviceInfo itself (see recordFullDeviceName's own doc for the
    // PeerHello write that actually carries this).
    private val fullDeviceNamesFlow = MutableStateFlow<Map<Long, String>>(emptyMap())

    /** Learns one peer's full device name from the PERIPHERAL side of a confirmed pair's own
     *  connection — called by [mobile.racemaster.data.mule.PeripheralSyncService] the moment it
     *  decodes an inbound [mobile.racemaster.data.mule.PeerHello] write, regardless of whether
     *  that connection's own push payload turns out to carry any new records (the common
     *  steady-state case, confirmed live: "found=0" on nearly every cycle once both sides are
     *  already caught up) — merging the name only when [mobile.racemaster.data.mule.PeripheralSyncService.mergePeerPushPayload]
     *  also has new records to merge left the PERIPHERAL side of a pair permanently stuck showing
     *  the abbreviated advertised name ("zyb") instead of the real one ("zingy-brook"), since that
     *  path almost never actually runs. A `PeerHello` write only ever arrives over an already
     *  fully-established GATT connection in the first place, so successfully reaching here is
     *  itself already proof the connection is live and working — no separate ping/pong needed on
     *  top of it. No-op if [deviceName] is blank (nothing learned yet, or a malformed hello). */
    fun recordFullDeviceName(shortDeviceId: Long, deviceName: String) {
        if (deviceName.isBlank()) return
        fullDeviceNamesFlow.update { it + (shortDeviceId to deviceName) }
    }

    // This device's own same-group peer connects are bounded app-wide by
    // MulePullClient.sharedConnectSemaphore now, not by anything this engine owns itself —
    // shared with MuleSyncEngine's connects too, since both ultimately contend for the same
    // physical radio. This engine used to hold its own, separate Semaphore(1) here; up to two
    // concurrent connects (one from each engine, to two different peers) could run at once as a
    // result — sharing one pool in MulePullClient itself closes that.

    // Per-peer cooldown after a failed readDeviceInfo — see pullFromPeerIfNeeded's own doc (the
    // readDeviceInfo failure branch) for the real, confirmed-in-the-field collision this exists
    // to break up: two phones' independent ~1s pull loops connecting to EACH OTHER at virtually
    // the same instant. Keyed by AdvertisedIdentity.shortDeviceId — same reasoning as
    // fullDeviceNamesFlow's own key choice, stable across this peer's advertised BLE address
    // rotating between ticks. A flat random window only has to get unlucky once in a row to
    // collide again — binary exponential backoff (consecutiveFailures doubling the window each
    // repeat failure, reset to 0 by any success) is the standard answer to exactly this kind of
    // shared-medium collision (the same idea Ethernet's own CSMA/CD backoff is built on): two
    // peers that keep colliding fan their retry times apart geometrically instead of re-drawing
    // from the same fixed range every time.
    private val peerBackoffState = java.util.concurrent.ConcurrentHashMap<Long, PeerBackoffState>()

    private data class PeerBackoffState(val backoffUntilMillis: Long, val consecutiveFailures: Int)

    @Volatile
    private var started = false

    /** Idempotent — starts this engine's discovery/pull loops exactly once for the life of the
     *  process, however many times this is called. Called from
     *  [mobile.racemaster.data.mule.PeripheralSyncService.onCreate], alongside (not nested inside)
     *  that same call's own `muleSyncEngine.start()` — see this class's own doc for why these are
     *  deliberately independent siblings. */
    @Synchronized
    fun start() {
        if (started) return
        started = true
        startDiscoveryLoop()
        startDetectionLoop()
        startPullLoop()
    }

    /** Tears down every loop [start] set up — see [mobile.racemaster.data.mule.MuleSyncEngine.stop]'s
     *  own doc for why this needs to be restartable (a later [start] relaunches into a fresh
     *  scope) rather than a one-way shutdown. */
    @Synchronized
    fun stop() {
        if (!started) return
        started = false
        engineScope.cancel()
        engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)
        discoveryScanJob = null
        nearbyPeersFlow.value = emptyMap()
        hasSameGroupPeerNearbyFlow.value = false
        if (lowLatencyScanRequested) muleRepository.setLowLatencyScanning(LOW_LATENCY_OWNER, false)
        lowLatencyScanRequested = false
        pickMissingSinceMillis = null
        nearbyPeerNamesFlow.value = emptyList()
        fullDeviceNamesFlow.value = emptyMap()
        peerBackoffState.clear()
        val linksToRelease = heldLinkByPeer.values.toList()
        heldLinkByPeer.clear()
        if (linksToRelease.isNotEmpty()) {
            // engineScope was just cancelled, so this runs on its own short-lived scope.
            CoroutineScope(Dispatchers.IO + exceptionHandler).launch {
                for (link in linksToRelease) runCatching { muleRepository.releaseHeldLink(link.advertisement.address) }
            }
        }
        ownPickFlow.value = null
        screenActiveFlow.value = false
        pairingOutcomeFlow.value = PairingOutcome.Undecided
        confirmedPartnerIdFlow.value = null
        lastKnownPartnerIdFlow.value = null
        partnerLastSeenAtMillisFlow.value = null
        selectedPeerNamesFlow.value = emptyList()
        peerChoicesFlow.value = emptyList()
        excludedNoticeFlow.value = null
    }

    // The actual discovery scan subscription — see startDiscoveryLoop's own doc for what it
    // does. Split out into its own cancellable job (rather than a bare unconditional loop
    // launched straight from startDiscoveryLoop, as this used to be) so startBluetoothOffGateLoop
    // below can start/stop it in response to SettingsRepository.bluetoothOff, same as
    // MuleSyncEngine.startScan/stopScan already do for that engine's own scan.
    private var discoveryScanJob: Job? = null

    private fun startDiscoveryScan() {
        if (discoveryScanJob?.isActive == true) return
        discoveryScanJob = engineScope.launch {
            collectScanResiliently("peer-discovery-scan", bleConnectionLog, retryDelay = DISCOVERY_RETRY_DELAY, source = { muleRepository.scanForDevices() }) { advertisement ->
                val decoded = muleRepository.decodeAdvertisedIdentity(advertisement) ?: return@collectScanResiliently
                val key = advertisement.address
                nearbyPeersFlow.update { it + (key to NearbyPeer(advertisement, decoded, System.currentTimeMillis())) }
            }
        }
    }

    private fun stopDiscoveryScan() {
        discoveryScanJob?.cancel()
        discoveryScanJob = null
    }

    // Discovery — a decoded advertised identity from any nearby RaceMaster phone (filtered to
    // MuleGattProfile.SERVICE_UUID by scanForDevices itself), tracked purely from scan callbacks,
    // no GATT connect involved. Retries on failure rather than giving up for the rest of this
    // engine's life, unlike collectAdvertisements-style one-shot consumers elsewhere in this app
    // that are fine just stopping once their own short-lived ViewModel goes away — this engine is
    // meant to run for the whole process's life.
    private fun startDiscoveryLoop() {
        startBluetoothOffGateLoop()
        // A peer that's gone out of range (or stopped advertising a race/mode) must eventually
        // drop out of nearbyPeersFlow on its own — nothing else here ever removes an entry.
        engineScope.launch {
            while (isActive) {
                delay(PRUNE_INTERVAL)
                val cutoff = System.currentTimeMillis() - PEER_PRESENCE_TIMEOUT.inWholeMilliseconds
                nearbyPeersFlow.update { peers -> peers.filterValues { it.lastSeenAtMillis >= cutoff } }
            }
        }
    }

    // SettingsRepository.bluetoothOff's own doc already states its intended contract: "no
    // scanning, no advertising, not answerable by any other Mule over BLE" — e.g. so
    // BeaconProgrammerViewModel can set this true while programming a beacon and have every
    // other BLE actor in the app genuinely go quiet while it does. PeripheralSyncService and
    // MuleSyncEngine already honored it; this engine didn't check it at all until now, so
    // setting it true only ever stopped two of the app's three/four BLE actors — this closes
    // that gap by gating this engine's own discovery scan subscription on the exact same flag,
    // rather than introducing a second, parallel kill switch. Stopping the scan subscription
    // (not just discarding its results) is what actually lets MulePullClient's shared
    // sharedAdvertisements flow tear down the real native scan session once nothing is left
    // subscribed to it (see that flow's own WhileSubscribed doc) — simply clearing
    // nearbyPeersFlow without unsubscribing would leave the radio listening regardless.
    // startPullLoop needs no separate change for this: once nearbyPeersFlow is cleared below,
    // its own existing `if (peers.isEmpty()) continue` already guarantees zero connects.
    //
    // Also gates on bluetoothStateRepository.isEnabled() (the OS radio itself, not this app's
    // own bluetoothOff toggle) — confirmed in the field as a real crash, not just a missed
    // scan: MulePullClient.scanForDevices' underlying Kable scan throws
    // UnmetRequirementException synchronously on first subscription if the OS radio is off
    // (e.g. a fresh phone whose Bluetooth has never been turned on), and that throw happens
    // inside MulePullClient's own scanScope — a different coroutine scope than this engine's,
    // so neither this loop's surrounding try/catch nor engineScope's own exceptionHandler ever
    // sees it; it reaches scanScope with no handler installed and takes the whole process down.
    // MuleSyncEngine.startScan already guarded its own subscription the same way for the same
    // reason — this engine and BeaconScanEngine were the two gaps that let a first-ever
    // subscription happen while the radio was genuinely off.
    private fun startBluetoothOffGateLoop() {
        engineScope.launch {
            while (isActive) {
                if (settingsRepository.bluetoothOff.first() || !bluetoothStateRepository.isEnabled()) {
                    stopDiscoveryScan()
                    nearbyPeersFlow.value = emptyMap()
                    hasSameGroupPeerNearbyFlow.value = false
                    nearbyPeerNamesFlow.value = emptyList()
                    fullDeviceNamesFlow.value = emptyMap()
                } else {
                    startDiscoveryScan()
                }
                delay(BLUETOOTH_OFF_CHECK_INTERVAL)
            }
        }
    }

    // Recomputes hasSameGroupPeerNearbyFlow and this device's own LOW_LATENCY scan switch every
    // time either this device's own convergence group changes (a race/mode switch, or the
    // operator's own kill switch — SettingsRepository.peerSyncOff) or the nearby-peer map changes
    // (a new sighting, a refreshed advertisement, or one aging out via the pruning loop above).
    private data class DetectionTick(
        val context: OwnContext,
        val peers: Map<String, NearbyPeer>,
        val fullNames: Map<Long, String>,
        val ownPick: Long?,
        val active: Boolean,
    )

    private fun startDetectionLoop() {
        engineScope.launch {
            combine(
                combine(computeOwnContextFlow(), nearbyPeersFlow, fullDeviceNamesFlow, ownPickFlow) { context, peers, fullNames, ownPick ->
                    DetectionTick(context, peers, fullNames, ownPick, active = true)
                },
                screenActiveFlow,
            ) { tick, active -> tick.copy(active = active) }
                .collect { (context, peers, fullNames, ownPick, active) ->
                    ownContextFlow.value = context
                    val decodedByKey = peers.mapValues { (_, peer) -> peer.decoded }
                    val matchingKeys = peerGroupDetector.sameGroupPeerKeys(context.groupKey, decodedByKey)
                    val nearby = matchingKeys.isNotEmpty()
                    if (hasSameGroupPeerNearbyFlow.value != nearby) {
                        Log.i(TAG, "same-group peer nearby: $nearby (ownGroupKey=${context.groupKey})")
                        hasSameGroupPeerNearbyFlow.value = nearby
                    }
                    // Also switches to LOW_LATENCY scanning the moment a mode screen actively
                    // wants to find a peer at all, not only once `nearby` above has actually gone
                    // true, to speed up first-detection itself rather than only post-match
                    // tracking. A live session chasing a real "not detecting nearby peers" report
                    // mistakenly attributed to this and reverted it, then confirmed on-device (via
                    // ble-connection-log.txt — see bleConnectionLog.log's own doc) that pairing
                    // actually completes fine with this widened trigger; the real fault that day
                    // was a stuck BLE/software state from a long-running process, not this.
                    val wantsLowLatencyScanning = nearby || active
                    if (lowLatencyScanRequested != wantsLowLatencyScanning) {
                        lowLatencyScanRequested = wantsLowLatencyScanning
                        muleRepository.setLowLatencyScanning(LOW_LATENCY_OWNER, wantsLowLatencyScanning)
                    }
                    // Part 1 — exactly one mesh-wide, mutually-agreed pair, never a per-device
                    // fan-out: one matching peer per shortDeviceId (matchingKeys can hold several
                    // BLE-address keys for the same logical peer across an address rotation —
                    // collapsing to shortDeviceId first is what makes recomputeOwnPick/
                    // resolvePairingOutcome's own id-based logic meaningful).
                    val matchingPeerByShortId = matchingKeys.mapNotNull { key -> peers[key]?.decoded }.associateBy { it.shortDeviceId }
                    val nearbyIds = matchingPeerByShortId.keys
                    val now = System.currentTimeMillis()
                    val pickMissingDurationMillis = if (ownPick != null && ownPick !in nearbyIds) {
                        now - (pickMissingSinceMillis ?: now.also { pickMissingSinceMillis = it })
                    } else {
                        pickMissingSinceMillis = null
                        0L
                    }
                    val newOwnPick = recomputeOwnPick(ownPick, nearbyIds, active, pickMissingDurationMillis)
                    if (newOwnPick != ownPick) {
                        ownPickFlow.value = newOwnPick
                        // Whatever this was tracking (the now-superseded previous pick) is moot
                        // the moment the pick itself changes, whether to a fresh candidate or to
                        // null outright (the grace period just expired) — either way there's a
                        // new/no pick to evaluate fresh on the next tick.
                        pickMissingSinceMillis = null
                    }
                    // Every nearby same-group peer's own broadcast pick — see pickHint's own doc
                    // for why this is a hash, not the real id, and resolvePairingOutcome's own doc
                    // for how it's matched. Derived fresh from `peers` every tick (already filtered
                    // to currently-nearby matches above), so — unlike the old GATT-read-populated
                    // peerPicksFlow this replaces — there's nothing here to separately prune: a
                    // peer no longer nearby simply isn't in matchingPeerByShortId at all anymore.
                    val peerPickHints = matchingPeerByShortId.mapValues { (_, decoded) -> decoded.pickHint }
                    fun nameFor(id: Long): String {
                        val decoded = matchingPeerByShortId[id]
                        return (decoded?.let { fullNames[it.shortDeviceId] ?: it.deviceName }).takeUnless { it.isNullOrBlank() } ?: id.toString()
                    }
                    // What this tick is deciding from: every matching advertisement (address, id tail,
                    // pick hint), not just the one per peer `peerPickHints` keeps. Logged only when it
                    // changes — added chasing a phone that sat on "Nearby:" for minutes while its
                    // partner had paired with it in seconds, with both advertising each other's pick.
                    val pickInputs = "ownPick=$newOwnPick nearbyIds=${nearbyIds.size} matching=[" +
                        matchingKeys.joinToString { key ->
                            peers[key]?.decoded?.let { "${key.takeLast(5)} id=${it.shortDeviceId.toString(16).takeLast(4)} hint=${it.pickHint}" } ?: "${key.takeLast(5)} ?"
                        } + "]"
                    if (pickInputs != lastLoggedPickInputs) {
                        lastLoggedPickInputs = pickInputs
                        bleConnectionLog.log("peer-sync", "pick inputs: $pickInputs")
                    }
                    val outcome = resolvePairingOutcome(ownShortDeviceId(), newOwnPick, peerPickHints)
                    // Behind the same Setup Options "Bluetooth logging" toggle every other routine
                    // BLE trace line in this file already uses (see bleConnectionLog.log's own
                    // doc) — confirms whether this device's own pairingOutcome is actually
                    // settling and staying Paired, or flapping back to Undecided/Excluded tick to
                    // tick — confirmed useful chasing a live "paired but not converging" report,
                    // kept for next time rather than ripped out.
                    if (outcome != pairingOutcomeFlow.value) {
                        bleConnectionLog.log("peer-sync", "pairing outcome changed: ${pairingOutcomeFlow.value} -> $outcome (ownPick=$newOwnPick peerPickHints=$peerPickHints)")
                    }
                    pairingOutcomeFlow.value = outcome
                    confirmedPartnerIdFlow.value = (outcome as? PairingOutcome.Paired)?.partnerId
                    // See partnerLastSeenAtMillis's own doc — tracks the CURRENT (or, once lost,
                    // most recently held) partner's raw last-advertisement timestamp directly off
                    // `peers`, every tick, independent of nearbyPeersFlow's own much slower
                    // pruning. Only overwritten by an actual fresh sighting — a tick where that
                    // peer simply isn't in `peers` right now (a transient scan gap, or it's
                    // already been pruned) deliberately leaves the previous value in place rather
                    // than reverting to null.
                    (outcome as? PairingOutcome.Paired)?.partnerId?.let { lastKnownPartnerIdFlow.value = it }
                    lastKnownPartnerIdFlow.value?.let { partnerId ->
                        // The newest sighting across every address this partner has used, not the
                        // first entry's: after an address rotation the old entry lingers (until the
                        // presence timeout prunes it) with a stale timestamp while the new one is
                        // being refreshed every few seconds. Taking the stale one made a healthy
                        // partner look unseen, which the scan-recovery loop acted on every minute.
                        peers.values.filter { it.decoded.shortDeviceId == partnerId }
                            .maxOfOrNull { it.lastSeenAtMillis }?.let {
                                partnerLastSeenAtMillisFlow.value = it
                            }
                    }
                    excludedNoticeFlow.value = (outcome as? PairingOutcome.Excluded)?.let { ExcludedNotice(nameFor(it.pairedA), nameFor(it.pairedB)) }
                    selectedPeerNamesFlow.value = (outcome as? PairingOutcome.Paired)?.let { listOf(nameFor(it.partnerId)) } ?: emptyList()
                    peerChoicesFlow.value = if (nearbyIds.size > 1 && outcome is PairingOutcome.Undecided) {
                        nearbyIds.map { id -> SelectablePeer(id, nameFor(id), id == newOwnPick) }.sortedBy { it.name }
                    } else {
                        emptyList()
                    }
                    // Deliberately set LAST, after every pairing-outcome-derived flow above
                    // (excludedNoticeFlow/selectedPeerNamesFlow/peerChoicesFlow) — confirmed live
                    // as a real double-dialog bug otherwise: a MutableStateFlow notifies its
                    // collectors the instant .value is set, so a consumer awakened by THIS flow
                    // (e.g. CountModeViewModel's own crowd-check, watching for 2+ nearby peers)
                    // could resume and act before this SAME tick had gotten around to also
                    // setting excludedNoticeFlow a few statements later — seeing a "2 peers
                    // nearby" snapshot that doesn't yet reflect this tick's own, already-computed
                    // verdict on why. Setting this one last means every other flow a consumer
                    // might cross-check against is already current for this tick by the time
                    // anyone reacts to a nearbyPeerNames change.
                    nearbyPeerNamesFlow.value = matchingKeys
                        .mapNotNull { key ->
                            val decoded = peers[key]?.decoded ?: return@mapNotNull null
                            (fullNames[decoded.shortDeviceId] ?: decoded.deviceName).takeIf { it.isNotBlank() }
                        }
                        .distinct()
                        .sorted()
                }
        }
    }

    // This device's own current convergence group (key + mode) — see PeerGroupDetector.ownGroupKey's
    // own doc for why that function takes plain values rather than this engine's own
    // raceRepository/settingsRepository directly. Both null while there's no active race, no mode
    // chosen (nothing to converge on yet), or SettingsRepository.peerSyncOff is on — this is the
    // feature's one kill switch, gating every downstream effect (detection, the LOW_LATENCY
    // switch, and the pull loop below) from this one place.
    private fun computeOwnContextFlow(): Flow<OwnContext> =
        combine(
            settingsRepository.activeRaceId,
            settingsRepository.appMode,
            settingsRepository.peerSyncOff,
        ) { raceId, mode, peerSyncOff -> Triple(raceId, mode, peerSyncOff) }
            .distinctUntilChanged()
            .flatMapLatest { (raceId, mode, peerSyncOff) ->
                if (raceId == null || mode == null || peerSyncOff) {
                    flowOf(OwnContext(null, null, null, null))
                } else {
                    raceRepository.observeRace(raceId).map { race ->
                        // groupKey uses the plain (bucket-#2) mapping — Pen/Close both resolve to
                        // HistoryMode.BIBS, same as any other Bibs location, with location itself
                        // (not this mode) already doing the partitioning via
                        // PeerSyncRepository.groupKey. OwnContext.mode below is the separate,
                        // location-aware (bucket-#1) mapping countStatusOnly/mergeRecords need,
                        // so a Pen-located race still drives Count Mode's own pull/cache path —
                        // see AppMode.toHistoryMode's two overloads for why these must differ.
                        val groupKey = race?.let { peerGroupDetector.ownGroupKey(it.label, it.location, mode.toHistoryMode()) }
                        val dataMode = mode.toHistoryMode(race?.location.orEmpty())
                        OwnContext(raceId, groupKey, dataMode, race?.timeModeStartedAtMillis)
                    }
                }
            }

    // The actual convergence: for every currently-nearby same-group peer, connects and pulls
    // whatever rows it holds past this device's own last-merged cursor for it. Ticks fast
    // (PULL_INTERVAL) but is cheap to skip (no radio op) on a tick with no same-group peer nearby
    // — mirrors MuleSyncEngine's own FAST_SYNC_INTERVAL reasoning, just scoped to this engine's own
    // much narrower job rather than shared with Mule's general-purpose relay tick.
    //
    // The per-tick delay below adds a small random PULL_JITTER on top of the fixed PULL_INTERVAL.
    // Added while chasing a field-confirmed status=133 (Android's generic GATT error) pattern
    // between two real phones, on the theory that two devices' independent ~1s loops could stay
    // phase-locked and keep colliding by connecting to each other at the same moment. Kept
    // (harmless either way — it's a single small jitter added once per *tick*, not per
    // connection, so unlike the reconnect-cooldown idea PULL_JITTER_RANGE_MS's own doc already
    // flags as tried-and-reverted, it can't compound across the several connections one tick can
    // already make), but it turned out NOT to be the real cause of that status=133 pattern: see
    // PeripheralSyncService.refreshAdvertisedIdentity's own doc for the actual root cause
    // (that device's own advertised BLE address getting rotated out from under this engine by an
    // unrelated feature) and the fix that addresses it directly.
    // This device's own shortDeviceId — cached after first computation (settingsRepository's own
    // getOrCreateDeviceId is a one-time-generated, thereafter-stable value for the life of the
    // install, so there's nothing to invalidate). Used only for Part 2's role negotiation below.
    @Volatile
    private var cachedOwnShortDeviceId: Long? = null

    private suspend fun ownShortDeviceId(): Long =
        cachedOwnShortDeviceId ?: MuleGattProfile.shortDeviceId(settingsRepository.getOrCreateDeviceId()).also { cachedOwnShortDeviceId = it }

    // The address each peer was last successfully connected to — see startPullLoop's peer selection.
    // The link this device holds open to each peer it exchanges with: the address it dialed (which
    // the peer no longer advertises — it re-advertises under a new one as soon as the connection
    // completes, so this is never in nearbyPeersFlow after the first few seconds) and when it was
    // last used. See PARTNER_LINK_REUSE_WINDOW.
    private data class HeldLink(val advertisement: AdvertisementDto, val lastUsedAtMillis: Long)
    private val heldLinkByPeer = java.util.concurrent.ConcurrentHashMap<Long, HeldLink>()

    /** Closes links that have sat unused for longer than [PARTNER_LINK_REUSE_WINDOW] (the pairing
     *  ended, the screen was left, the partner walked off), so none outlives its usefulness. */
    private suspend fun releaseIdleLinks() {
        val idleBefore = System.currentTimeMillis() - PARTNER_LINK_REUSE_WINDOW.inWholeMilliseconds
        for ((peerId, link) in heldLinkByPeer) {
            if (link.lastUsedAtMillis < idleBefore && heldLinkByPeer.remove(peerId, link)) {
                runCatching { muleRepository.releaseHeldLink(link.advertisement.address) }
            }
        }
    }

    private fun startPullLoop() {
        engineScope.launch {
            while (isActive) {
                delay(PULL_INTERVAL + Random.nextLong(PULL_JITTER_RANGE_MS).milliseconds)
                releaseIdleLinks()
                val context = ownContextFlow.value
                val groupKey = context.groupKey
                val mode = context.mode
                val raceId = context.raceId
                if (groupKey == null || mode == null || raceId == null) continue
                // Part 1: only this device's own CONFIRMED (mutually-agreed — see
                // resolvePairingOutcome) partner is ever connected to, never a raw, one-sided
                // pick that peer hasn't reciprocated, and never more than the single mesh-wide
                // pair TODO.md's "restrict peers to 2" actually means (see ownPickFlow's own
                // doc) — so there is at most one peer to consider here now, not a list.
                val partnerId = confirmedPartnerIdFlow.value ?: continue
                // nearbyPeersFlow is keyed by BLE address, so a peer that rotated its address has an
                // entry per address it's used. Start from the one this engine last connected to, not
                // the most recently SCANNED: the peer re-advertises under a new address after every
                // connection, yet our link to the old one is still held and reuses in ~3ms, where the
                // newest address costs a fresh ~3s connect every cycle (confirmed live). The connect
                // layer already moves off that address by itself once it's gone stale or just failed
                // (MulePullClient.isSpent), so this only needs to hand it the right starting point —
                // falling back to the most recently seen when there is no usable last-dialed one.
                val candidates = nearbyPeersFlow.value.values
                    .filter { peerGroupDetector.groupKeyOf(it.decoded) == groupKey && it.decoded.shortDeviceId == partnerId }
                // A partner that is no longer being seen at all (walked off, switched off) is not
                // dialed, held link or not — the held link only decides WHICH address to use for a
                // partner that is still here.
                val newest = candidates.maxByOrNull { it.lastSeenAtMillis } ?: continue
                val held = heldLinkByPeer[partnerId]
                val peer = if (held != null) newest.copy(advertisement = held.advertisement) else newest
                // Part 2: central/peripheral role negotiation — this device only ever dials its
                // confirmed partner if it's central for it (lower shortDeviceId wins), eliminating
                // the mutual-dial collision this engine's whole backoff mechanism below was
                // otherwise only ever mitigating the symptom of. If this device is NOT central
                // for it, no outbound attempt is made at all; it's expected to dial in instead,
                // where PeripheralSyncService's own PEER_HELLO/PEER_PUSH_DATA handlers take over —
                // see this class's own doc for why that's an accepted assumption (both sides of a
                // real pair always run the same build in this fleet).
                val ownId = ownShortDeviceId()
                if (ownId >= peer.decoded.shortDeviceId) continue
                // Skip a peer still in its post-collision cooldown — see peerBackoffState's own
                // doc and pullFromPeerIfNeeded's readDeviceInfo failure branch for why this
                // exists and where it's set. Residual (non-mutual-dial) contention only now — see
                // Part 2's own doc above — but still a reasonable backstop.
                if ((peerBackoffState[peer.decoded.shortDeviceId]?.backoffUntilMillis ?: 0L) > System.currentTimeMillis()) continue
                runCatching {
                    withTimeout(PULL_PEER_TIMEOUT) { pullFromPeerIfNeeded(peer, groupKey, mode, raceId, context.raceStartedAtMillis) }
                }.onFailure { Log.w(TAG, "peer-sync pull tick failed: shortDeviceId=${peer.decoded.shortDeviceId}", it) }
            }
        }
    }

    private suspend fun pullFromPeerIfNeeded(peer: NearbyPeer, groupKey: String, mode: HistoryMode, raceId: Long, raceStartedAtMillis: Long?) {
        // The address readDeviceInfo actually connected to — see its onDialed doc. The exchange
        // below must dial this one, not peer.advertisement, which may be an address the peer has
        // since abandoned.
        var dialed = peer.advertisement
        val info = runCatching { muleRepository.readDeviceInfo(
            peer.advertisement,
            onDialed = { dialed = it },
            reuseWindow = PARTNER_LINK_REUSE_WINDOW,
            // nearbyPeersFlow is keyed by BLE address, so a rotated address shows up as a second
            // entry for the same peer — a retry should dial whichever was seen most recently.
            freshAdvertisement = {
                nearbyPeersFlow.value.values
                    .filter { it.decoded.shortDeviceId == peer.decoded.shortDeviceId }
                    .maxByOrNull { it.lastSeenAtMillis }?.advertisement
            },
        ) }
            .onFailure { e ->
                Log.w(TAG, "peer-sync readDeviceInfo failed", e)
                // A failed read ends the connection (see MulePullClient.withConnection).
                heldLinkByPeer.remove(peer.decoded.shortDeviceId)
                // Confirmed in the field, 1:1 against real two/three-phone sessions: Android's
                // own BLE stack logs (gatt_api.cc) show every single status=133 central-connect
                // failure this engine saw lining up, to the millisecond, with that same remote
                // address simultaneously landing on THIS device's own GATT server
                // (onServerConnectionState status=0) — i.e. that peer's own pull loop was
                // connecting to us at the exact same instant we were connecting to it. A
                // controller can't establish both directions of a link between the same two
                // devices at once; one side wins, the other gets this failure. With every
                // engine's own pull loop running on an uncoordinated ~1s+jitter cadence and no
                // visibility into the other device's schedule, two phones polling each other
                // this fast collide often — more so with a third phone in the mesh, since there
                // are now three such pairs instead of one. A randomized cooldown, applied
                // independently by each side of a colliding pair, is what actually breaks the
                // lockstep: it doesn't need clock sync between phones (a same-instant slot
                // assignment would), just makes it unlikely both sides retry at a close enough
                // time to collide again right away. Doubles with each consecutive failure against
                // this same peer (see PeerBackoffState's own doc) rather than re-drawing from the
                // same fixed window every time, so a pair that's unlucky enough to collide more
                // than once fans its retries apart geometrically instead of staying just as likely
                // to collide a third time as it was to collide a second.
                val priorFailures = peerBackoffState[peer.decoded.shortDeviceId]?.consecutiveFailures ?: 0
                val failures = (priorFailures + 1).coerceAtMost(MAX_BACKOFF_DOUBLINGS)
                val rangeMs = (COLLISION_BACKOFF_BASE_MS shl failures).coerceAtMost(COLLISION_BACKOFF_MAX_MS)
                val backoffMs = Random.nextLong(rangeMs)
                val backoffNow = System.currentTimeMillis()
                peerBackoffState[peer.decoded.shortDeviceId] = PeerBackoffState(backoffNow + backoffMs, failures)
                // A peer that went away without ever succeeding again would otherwise keep its entry
                // for the life of the engine; its cooldown is long over, so its failure count no
                // longer says anything useful.
                peerBackoffState.entries.removeIf { backoffNow - it.value.backoffUntilMillis > BACKOFF_STATE_TTL_MS }
                bleConnectionLog.warn(
                    "peer-collision",
                    "readDeviceInfo failed: shortDeviceId=${peer.decoded.shortDeviceId} consecutiveFailures=$failures " +
                        "backoffMs=$backoffMs error=$e",
                )
            }
            .getOrNull() ?: return
        heldLinkByPeer[peer.decoded.shortDeviceId] = HeldLink(dialed, System.currentTimeMillis())
        // A successful connect resets this peer's backoff — exponential backoff only makes sense
        // relative to a *run* of consecutive failures; carrying a doubled window over into an
        // otherwise-healthy link would just add needless latency to every future pull.
        if (peerBackoffState.remove(peer.decoded.shortDeviceId) != null) {
            bleConnectionLog.log("peer-collision", "recovered: shortDeviceId=${peer.decoded.shortDeviceId}")
        }
        // Captures the peer's own full device name regardless of whether there's anything new to
        // pull below — see fullDeviceNamesFlow's own doc for why display prefers this over the
        // advertised identity's truncated one.
        if (info.deviceName.isNotBlank()) {
            fullDeviceNamesFlow.update { it + (peer.decoded.shortDeviceId to info.deviceName) }
        }
        // Part 3: one bidirectional, ack-less (gap-detected/resent at the chunk level, not
        // redone-from-scratch) exchange over this one connection, replacing both today's
        // page-at-a-time pull loop AND the separate dial this peer used to make back toward this
        // device for its own data — Part 2's role negotiation already guarantees this device is
        // the dialer for this peer, so that mirror-image connection never happens at all now; the
        // peripheral's own PEER_PUSH_DATA_CHARACTERISTIC_UUID write handler
        // (PeripheralSyncService.mergePeerPushPayload) is what lets this device's own new records
        // still reach it over this same connection, with no second dial needed.
        //
        // Count Mode alone pulls/pushes through the countStatusOnly cursor pair
        // (lastMergedCountStatusLineNumber/DeviceInfo.lastCountStatusLineNumber), instead of the
        // general lastMergedLineNumber/DeviceInfo.lastLineNumber pair every other mode (today,
        // just Bibs) still uses — see PullRequest.countStatusOnly's own doc for why: confirmed
        // live that the general path transfers every routine Ping/etc. line alongside the real
        // seen/ejected events, and a plain MAX(lineNumber) cursor with no action filter can get
        // stuck past a real, still-unmerged COUNT_EJECTED row the moment any later, irrelevant
        // row's lineNumber gets merged first.
        val countStatusOnly = mode == HistoryMode.COUNT
        val myLastLineNumber = peerSyncRepository.lastMergedLineNumber(info.deviceId)
        val myLastCountStatusLineNumber = peerSyncRepository.lastMergedCountStatusLineNumber(info.deviceId)
        // Always true now — no longer gated on whether THIS peer's own local data looks newer.
        // The peripheral's own pull-direction payload (PeripheralSyncService.computePeerPullPayload)
        // can carry records it merged from a THIRD device even when its own local data hasn't
        // changed at all (confirmed live as a real gap: two phones' own Count Mode "seen/ejected"
        // lists staying out of sync after a three-way pairing handoff, because this cursor
        // comparison only ever looked at the peer's own directly-authored history, never what it
        // might be relaying) — the old scalar-only comparison had no way to predict that case, so
        // skipping the subscribe here would silently drop whatever the peripheral still sent.
        val expectPeerPullData = true
        val ownDeviceId = settingsRepository.getOrCreateDeviceId()
        val sinceByOrigin = peerSyncRepository.knownOriginCursors(groupKey, mode, info.deviceId, countStatusOnly = false)
        val sinceCountStatusByOrigin = peerSyncRepository.knownOriginCursors(groupKey, mode, info.deviceId, countStatusOnly = true)
        // See PeerHello.syncedSinceMillis — what lets the peer refresh the sync state of rows we
        // already hold from it, not just send new ones.
        val mySyncedSinceMillis = peerSyncRepository.maxSyncedAtMillis(groupKey, mode, info.deviceId)
        // Behind the Bluetooth logging toggle, same as pairingOutcomeFlow's own new trace line
        // above — pins down exactly what cursor comparison this device made, so a successful but
        // no-op exchange is distinguishable from one that never ran at all (exchangePeerData's
        // own success path previously logged nothing at all).
        bleConnectionLog.log(
            "peer-sync",
            "exchange starting: shortDeviceId=${peer.decoded.shortDeviceId} deviceId=${info.deviceId} " +
                "countStatusOnly=$countStatusOnly myLastLineNumber=$myLastLineNumber peerLastLineNumber=${info.lastLineNumber} " +
                "myLastCountStatusLineNumber=$myLastCountStatusLineNumber peerLastCountStatusLineNumber=${info.lastCountStatusLineNumber} " +
                "relayableOrigins=${sinceByOrigin.keys + sinceCountStatusByOrigin.keys}",
        )
        var myRecordsCount = -1
        var peerRecordsCount = -1
        runCatching {
            muleRepository.exchangePeerData(
                dialed,
                countStatusOnly = countStatusOnly,
                expectPeerPullData = expectPeerPullData,
                myLastLineNumber = myLastLineNumber,
                myLastCountStatusLineNumber = myLastCountStatusLineNumber,
                sinceByOrigin = sinceByOrigin,
                sinceCountStatusByOrigin = sinceCountStatusByOrigin,
                mySyncedSinceMillis = mySyncedSinceMillis,
                myRecordsSince = { since, peerSince ->
                    val localRecords = if (countStatusOnly) {
                        countModeRepository.countStatusEventsSince(raceId, since, maxRecords = null, syncedSinceMillis = peerSince.syncedSinceMillis)
                            .map { it.toSyncRecord(raceStartedAtMillis) }
                    } else {
                        raceRepository.getHistorySinceLineNumber(raceId, since).map { it.toSyncRecord(raceStartedAtMillis) }
                    }
                    val relayed = peerSyncRepository.relayedRecordsSince(
                        groupKey, mode, excludeOriginDeviceId = info.deviceId, countStatusOnly = countStatusOnly,
                        sinceByOrigin = if (countStatusOnly) peerSince.sinceCountStatusByOrigin else peerSince.sinceByOrigin,
                    )
                    val records = localRecords + relayed
                    myRecordsCount = records.size
                    bleConnectionLog.log(
                        "peer-sync",
                        "push myRecordsSince: since=$since countStatusOnly=$countStatusOnly found=${records.size} " +
                            "(local=${localRecords.size} relayed=${relayed.size})",
                    )
                    records
                },
                onPeerRecordsReceived = { records ->
                    peerRecordsCount = records.size
                    peerSyncRepository.mergeRecords(groupKey, mode, info.deviceId, info.deviceName, ownDeviceId, records)
                },
            )
        }.onSuccess {
            heldLinkByPeer[peer.decoded.shortDeviceId] = HeldLink(dialed, System.currentTimeMillis())
            bleConnectionLog.log("peer-sync", "exchange ok: shortDeviceId=${peer.decoded.shortDeviceId} pushed=$myRecordsCount pulled=$peerRecordsCount")
        }.onFailure {
            // A failed exchange ends the connection too, so there is no link left to reuse.
            heldLinkByPeer.remove(peer.decoded.shortDeviceId)
            bleConnectionLog.log("peer-sync", "exchange failed: shortDeviceId=${peer.decoded.shortDeviceId} address=${dialed.address} error=$it")
            Log.w(TAG, "peer-sync exchange failed: deviceId=${info.deviceId}", it)
        }
    }

    companion object {
        private const val TAG = "PeerSyncEngine"

        // This engine's name in MuleRepository.setLowLatencyScanning's registry of who wants the
        // scan at full duty.
        private const val LOW_LATENCY_OWNER = "peer-sync"
        private val DISCOVERY_RETRY_DELAY = 10.seconds
        // Matches MuleSyncEngine's own BLUETOOTH_CHECK_INTERVAL — see startBluetoothOffGateLoop's
        // own doc for what this polls.
        private val BLUETOOTH_OFF_CHECK_INTERVAL = 3_000.milliseconds
        private val PRUNE_INTERVAL = 5.seconds
        // A peer not re-sighted within this long is dropped from the nearby set — generous
        // relative to Mule's own advertise interval so a single missed scan window doesn't
        // flicker a genuinely-still-nearby peer in and out.
        // How long after its cooldown ended a peer's failure count is kept — see peerBackoffState.
        private const val BACKOFF_STATE_TTL_MS = 10 * 60_000L

        // How long this device keeps reusing the link it holds to its partner, measured from the last
        // time it was used. A phone's advertising address changes after every connection it takes
        // (an Android stack behaviour: the connectable advertising set is re-enabled under a fresh
        // private address once a connection completes), so connecting and disconnecting for every
        // exchange changed the partner's address every exchange, ~240 times an hour — and every
        // other phone dialing it (the Mule) was left dialing an address that no longer existed.
        // Holding one link open and exchanging over it takes the partner's address changes down to
        // one per (re)connection. Exchanges run every few seconds, so a link idle for this long
        // means the partner is gone or the pairing ended: it is closed, and the next exchange
        // dials whatever address the partner is advertising then.
        private val PARTNER_LINK_REUSE_WINDOW = 30.seconds

        private val PEER_PRESENCE_TIMEOUT = 15.seconds
        private val PULL_INTERVAL = 1.seconds
        // See startPullLoop's own doc. Upper bound (exclusive) for the random per-tick jitter
        // added on top of PULL_INTERVAL, in milliseconds — comparable in size to PULL_INTERVAL
        // itself, generous enough to actually desynchronize two colliding devices' phases within
        // a handful of ticks, nowhere near large enough to risk the kind of compounding the
        // reverted reconnect-cooldown idea hit (that one was 10 SECONDS, per connection).
        private const val PULL_JITTER_RANGE_MS = 750L

        // peerBackoffState's own cooldown window after a readDeviceInfo failure — see that
        // field's own doc and pullFromPeerIfNeeded's readDeviceInfo failure branch for the
        // simultaneous-mutual-connect collision this exists to break up. Deliberately much wider
        // than PULL_JITTER_RANGE_MS above (which only desynchronizes *steady-state* phase, not a
        // just-collided pair) and randomized independently per device rather than derived from
        // wall-clock time, so it needs no clock synchronization between phones to work: each side
        // of a colliding pair draws its own random cooldown, so the odds both land close enough
        // to collide again right away drop fast with range size, without betting on both phones'
        // clocks agreeing on what "the same instant" even means. BASE is the window after the
        // *first* failure (consecutiveFailures=1 -> shl 1 -> 2x base); MAX_BACKOFF_DOUBLINGS
        // caps how many times it can double (at 6, the window tops out at base*64=160s, already
        // well past COLLISION_BACKOFF_MAX_MS below, so that cap is really what bounds it in
        // practice — the doubling cap just stops the left-shift itself from growing unbounded).
        private const val COLLISION_BACKOFF_BASE_MS = 2_500L
        private const val COLLISION_BACKOFF_MAX_MS = 30_000L
        private const val MAX_BACKOFF_DOUBLINGS = 6

        // Confirmed in the field as a real, previously-misdiagnosed-as-hardware-flakiness bug:
        // this used to be PULL_TICK_TIMEOUT (20s), wrapped around the *entire* for-loop over every
        // nearby peer in one shared withTimeout — fine with exactly one nearby peer (which is all
        // two-phone testing ever exercised), but readDeviceInfo's own documented worst case alone
        // (MulePullClient.READ_DEVICE_INFO_ATTEMPTS=3 retries, each up to CONNECT_TIMEOUT=10s,
        // plus its own settle delays and inter-attempt READ_DEVICE_INFO_RETRY_DELAY) already runs
        // to ~30+ seconds for a SINGLE struggling peer — more than the old budget by itself. With
        // a second nearby peer (this app's first real 3-phone field test), the first peer's own
        // retries routinely ate the entire shared 20s, and whatever connect was in flight for
        // whichever peer the clock ran out on got cancelled mid-handshake by withTimeout —
        // confirmed directly against swift-puffin's own raw Bluetooth stack log
        // (gatt_api.cc's GATT_CancelConnect firing within milliseconds to ~2s of a fresh
        // GATT_Connect/allocated gatt_if, far too fast to be a real link-layer failure), which
        // then surfaced several layers up as NotConnectedException/TimeoutCancellationException
        // and read as BLE hardware flakiness. Sized the same generous way
        // MuleSyncEngine.OVERALL_TICK_TIMEOUT (90s) already is for one device's own full
        // connect+retry+pull sequence: readDeviceInfo's own ~30s worst case, plus the ordinary
        // delta pull's or Count Mode's snapshot pull's own pull() call (MulePullClient.
        // PULL_TIMEOUT=15s) — comfortably covers both for one peer without truncating a
        // connection that's still making real progress.
        private val PULL_PEER_TIMEOUT = 60.seconds
    }
}

// How long recomputeOwnPick tolerates previousPick being completely absent from nearbyIds (every
// candidate, not just that one) before actually clearing it — see that function's own doc.
// Deliberately well beyond PeerSyncEngine's own PEER_PRESENCE_TIMEOUT/PRUNE_INTERVAL (15s/5s —
// how long nearbyPeersFlow itself keeps a peer before pruning it): by the time nearbyIds is
// observed EMPTY at all, that ~20s has already fully elapsed, so this is additional tolerance on
// top of it, not instead of it. Confirmed live: an already-confirmed pair's own central side
// (busy with its own ~1-2s GATT reconnect cycle to that exact partner) had a single detection
// tick with zero matching peers despite the pairing/sync being perfectly healthy throughout —
// without this, that one tick alone would have cleared the pick and dropped the operator-facing
// "Paired with..." status (see RaceProgressSummary.pairedPeerNames' own doc) right back to
// "Nearby:"/blank, even though nothing was actually wrong.
private val PICK_MISSING_GRACE_PERIOD = 30.seconds

/** Part 1's pure "zero-touch for the trivial case" auto-pick, used by
 *  [PeerSyncEngine.startDetectionLoop]: keeps [previousPick] if it's still among [nearbyIds];
 *  otherwise auto-picks the sole nearby peer when there's exactly one (the entire "two phones in
 *  range of each other" case — no operator action needed), or clears to null whenever there's a
 *  genuine choice to make (more than one nearby) or nobody nearby at all. A top-level function,
 *  not a method, so it's directly testable with no [PeerSyncEngine] instance needed — same
 *  convention [mobile.racemaster.data.mule.BleConnectionLog]'s own `trimOldestHalf` already
 *  sets.
 *
 *  [active] false (see [PeerSyncEngine.setActive]) always returns null regardless of
 *  [previousPick]/[nearbyIds] — a mode screen that's just exited must not have this auto-pick
 *  silently reclaim the same still-nearby ex-partner on the very next tick.
 *
 *  [missingDurationMillis] is how long [previousPick] has been completely absent from
 *  [nearbyIds] (0 if it isn't missing at all right now, the default for every caller that doesn't
 *  track this — i.e. every existing test). Below [PICK_MISSING_GRACE_PERIOD] (see its own doc),
 *  [previousPick] is kept exactly as if it were still present — this only ever matters when
 *  [nearbyIds] is otherwise EMPTY; a different, unambiguous single candidate already elsewhere in
 *  [nearbyIds] still immediately takes over regardless (see
 *  "aPickThatLeftRangeFallsBackToAutoPickWhenExactlyOneRemains" — that's responding to actual
 *  positive evidence of someone else, not a blank scan, so grace doesn't apply there). */
internal fun recomputeOwnPick(previousPick: Long?, nearbyIds: Set<Long>, active: Boolean, missingDurationMillis: Long = 0L): Long? {
    if (!active) return null
    if (previousPick != null && previousPick in nearbyIds) return previousPick
    if (nearbyIds.isEmpty() && previousPick != null && missingDurationMillis < PICK_MISSING_GRACE_PERIOD.inWholeMilliseconds) {
        return previousPick
    }
    return nearbyIds.singleOrNull()
}

/** The two-sided result of comparing every nearby same-group peer's own reported pick against
 *  this device's own — see [resolvePairingOutcome]. */
internal sealed class PairingOutcome {
    object Undecided : PairingOutcome()
    data class Paired(val partnerId: Long) : PairingOutcome()
    data class Excluded(val pairedA: Long, val pairedB: Long) : PairingOutcome()
}

/** Resolves whether a confirmed, MUTUAL pair exists among [selfId] (with its own [selfPick]) and
 *  every nearby peer's own broadcast pick-hint in [peerPickHints] (see
 *  [MuleGattProfile.AdvertisedIdentity.pickHint]'s own doc — a truncated hash, not the real id,
 *  since that's all the scan-response budget allows; matched here by hashing every known
 *  candidate id with [MuleGattProfile.pickHint] and comparing). TODO.md's "restrict peers to 2"
 *  means exactly one bidirectional pair may exist mesh-wide among any set of mutually-visible
 *  same-group phones, with everyone else excluded — so a one-sided pick alone (this device's or
 *  anyone else's) is never enough; both sides of a pair must report picking each other. Returns
 *  [PairingOutcome.Paired] with [selfId]'s own partner if [selfId] is part of such a pair,
 *  [PairingOutcome.Excluded] naming whichever OTHER mutual pair has already formed if one has
 *  (so the UI can tell the operator exactly why this device was left out — TODO.md's "the
 *  dropped ones should detect they've been dropped"), or [PairingOutcome.Undecided] if no mutual
 *  pair exists anywhere yet. A top-level, pure function for the same testability reasons
 *  [recomputeOwnPick] documents. */
internal fun resolvePairingOutcome(selfId: Long, selfPick: Long?, peerPickHints: Map<Long, Short>): PairingOutcome {
    val candidateIds = peerPickHints.keys + selfId
    // Who did `id` pick? For selfId this is answered directly from selfPick — a real id we
    // already know with certainty, never a hash — rather than by hashing every candidate and
    // searching for a match: that search can only ever succeed if the picked peer HAPPENS to
    // still be a currently-decoded candidate (a key in peerPickHints) at this exact instant,
    // which isn't actually what "did I pick them" means — confirmed live as a real bug (this
    // device's own sticky pick, from PeerSyncEngine.recomputeOwnPick, going unrecognized as a
    // pick at all the moment a single detection tick missed that peer's advertisement, even
    // though the engine's own state still very much remembers having picked them). For anyone
    // else, their pick really is only ever known as a hash (that's all the broadcast carries —
    // see pickHint's own doc), so the hash search is the only option there.
    fun pickedBy(id: Long): Long? {
        if (id == selfId) return selfPick
        val hint = peerPickHints[id]?.takeIf { it != 0.toShort() } ?: return null
        return candidateIds.firstOrNull { candidate -> candidate != id && MuleGattProfile.pickHint(candidate) == hint }
    }
    val mutualPairs = candidateIds
        .mapNotNull { id ->
            val partner = pickedBy(id) ?: return@mapNotNull null
            if (pickedBy(partner) == id) setOf(id, partner) else null
        }
        .distinct()
    val ownPair = mutualPairs.firstOrNull { selfId in it }
    if (ownPair != null) return PairingOutcome.Paired((ownPair - selfId).first())
    val otherPair = mutualPairs.firstOrNull() ?: return PairingOutcome.Undecided
    val (a, b) = otherPair.toList()
    return PairingOutcome.Excluded(a, b)
}
