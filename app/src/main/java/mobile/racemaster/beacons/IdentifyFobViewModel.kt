package mobile.racemaster.beacons

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import mobile.racemaster.clocksync.AppClock
import mobile.racemaster.di.appContainer
import mobile.racemaster.mule.MuleRepository
import mobile.racemaster.mule.collectScanResiliently
import mobile.racemaster.platformstatus.BleConnectionLog
import mobile.racemaster.settings.SettingsRepository
import java.util.concurrent.ConcurrentHashMap

/** [beaconsInRange] is nearest-first; empty when nothing is currently within
 *  [SettingsRepository.beaconIdentifyDistanceMeters]. See [IdentifyFobScreen]'s own doc. */
data class IdentifyFobUiState(val beaconsInRange: List<DetectedRaceBeacon> = emptyList())

/** Registration-desk read-only utility — per docs/beacon-detection-plan.md §5/TODO.md point 3,
 *  bib-to-beacon pairing happens server-side at registration, not on the phone; this screen's
 *  only job is letting registration staff read a specific physical beacon's own
 *  [DetectedRaceBeacon.beaconNumber] off itself, to check it's working and its number matches
 *  the label stuck on it.
 *
 *  Reuses [MuleRepository.scanForAdvertisements] (the unfiltered fan-out of the one shared Kable
 *  scan — see that function's own doc) rather than opening a second native scan registration,
 *  the same "share, don't duplicate" reasoning MulePullClient's own class-doc gives for why a
 *  second scanner risks real radio contention on cheap/old chipsets.
 *
 *  [collectAdvertisements] retries on failure the same way [CloseModeViewModel]'s/
 *  [CountModeViewModel]'s own identical collectors do — this screen stays open for a whole
 *  registration session, which can span hours, not a single quick check, so a transient scan
 *  failure silently and permanently ending detection here is exactly the bug class those two
 *  screens were fixed for. */
class IdentifyFobViewModel(
    private val muleRepository: MuleRepository,
    private val settingsRepository: SettingsRepository,
    private val bleConnectionLog: BleConnectionLog,
) : ViewModel() {
    private val _uiState = MutableStateFlow(IdentifyFobUiState())
    val uiState: StateFlow<IdentifyFobUiState> = _uiState.asStateFlow()

    /** Per-beacon running state, keyed by advertiser address. Indoors, raw per-packet RSSI on
     *  cheap BLE radios swings by 5-10dB packet to packet even with nothing moving (multipath
     *  off walls/bodies) — enough to flip a beacon in and out of [DetectedRaceBeacon.distanceMeters]
     *  's threshold every recompute if read naively. Three layers fight that, each catching what
     *  the last one doesn't: [smoothedRssi] is an EMA, not the latest raw reading; the enter/exit
     *  thresholds in [recompute] are a band, not one line a reading sits right on; and
     *  [pendingFlips] requires the *other* state to keep winning for several consecutive
     *  recomputes in a row before [inRange] actually changes — a registration desk can afford
     *  that extra second or so of lag per direction, since a fob sits there for several seconds
     *  anyway, and it's what finally kills the single-reading flicker the first two layers alone
     *  didn't. */
    private class BeaconTracking(
        val beaconNumber: Int,
        val measuredPowerDbm: Int,
        var smoothedRssi: Double,
        var lastSeenAtMillis: Long,
        var inRange: Boolean = false,
        var pendingFlips: Int = 0,
    )

    private val trackingByAddress = ConcurrentHashMap<String, BeaconTracking>()

    init {
        viewModelScope.launch { collectAdvertisements() }
        viewModelScope.launch { recomputeLoop() }
    }

    private suspend fun collectAdvertisements() {
        collectScanResiliently("beacon-scan", bleConnectionLog, source = { muleRepository.scanForAdvertisements() }) { advertisement ->
            val beacon = BeaconScanDecoder.decodeFromAdvertisement(advertisement) ?: return@collectScanResiliently
            val now = AppClock.nowMillis()
            trackingByAddress.compute(beacon.address) { _, existing ->
                if (existing == null || now - existing.lastSeenAtMillis > BeaconTuning.RESET_SMOOTHING_AFTER_GAP_MILLIS) {
                    // First sighting ever, or reappearing after a long enough gap that the
                    // old average is from however long ago and doesn't deserve any weight —
                    // either way, start the EMA over at this one reading rather than slow-
                    // blending away from stale history. This is what makes a fob that's just
                    // been switched on (or carried back after a while) show up promptly
                    // instead of needing several seconds to out-vote its own old baseline.
                    // inRange carries over from the old entry (not reset to false) so a
                    // beacon that was already displayed and just had its packets delayed
                    // doesn't flicker out — see STALE_AFTER_MILLIS's own doc for that half.
                    BeaconTracking(
                        beaconNumber = beacon.beaconNumber,
                        measuredPowerDbm = beacon.measuredPowerDbm,
                        smoothedRssi = beacon.rssi.toDouble(),
                        lastSeenAtMillis = now,
                        inRange = existing?.inRange ?: false,
                    )
                } else {
                    existing.apply {
                        smoothedRssi = DetectionTuning.RSSI_SMOOTHING_ALPHA * beacon.rssi + (1 - DetectionTuning.RSSI_SMOOTHING_ALPHA) * smoothedRssi
                        lastSeenAtMillis = now
                    }
                }
            }
        }
    }

    private suspend fun recomputeLoop() {
        while (viewModelScope.isActive) {
            recompute()
            delay(DetectionTuning.LIVE_LIST_RECOMPUTE_INTERVAL)
        }
    }

    private suspend fun recompute() {
        val now = AppClock.nowMillis()
        trackingByAddress.entries.removeAll { (_, tracking) -> now - tracking.lastSeenAtMillis > STALE_AFTER_MILLIS }
        val enterDistance = settingsRepository.beaconIdentifyDistanceMeters.first()
        // Exit threshold is deliberately looser than entry — a beacon right at the boundary
        // settles into one state instead of flapping as smoothedRssi drifts a little either way.
        val exitDistance = enterDistance * BeaconTuning.HYSTERESIS_EXIT_FACTOR

        val inRange = trackingByAddress.entries.mapNotNull { (address, tracking) ->
            val distanceMeters = BeaconScanDecoder.estimateDistanceMeters(tracking.measuredPowerDbm, tracking.smoothedRssi)
            val wantsToFlip = when {
                !tracking.inRange && distanceMeters <= enterDistance -> true
                tracking.inRange && distanceMeters > exitDistance -> true
                else -> false
            }
            if (!wantsToFlip) {
                tracking.pendingFlips = 0
            } else {
                tracking.pendingFlips++
                val required = if (tracking.inRange) BeaconTuning.EXIT_CONSECUTIVE_READINGS else BeaconTuning.ENTER_CONSECUTIVE_READINGS
                if (tracking.pendingFlips >= required) {
                    tracking.inRange = !tracking.inRange
                    tracking.pendingFlips = 0
                }
            }
            if (!tracking.inRange) return@mapNotNull null
            DetectedRaceBeacon(
                address = address,
                beaconNumber = tracking.beaconNumber,
                measuredPowerDbm = tracking.measuredPowerDbm,
                rssi = tracking.smoothedRssi.toInt(),
            ) to distanceMeters
        }.sortedBy { (_, distanceMeters) -> distanceMeters }.map { (beacon, _) -> beacon }

        _uiState.value = IdentifyFobUiState(beaconsInRange = inRange)
    }

    companion object {

        // How long a beacon can go without a fresh advertisement before it's evicted from
        // trackingByAddress entirely (wiping its smoothing/hysteresis state and, if it was the
        // only one, dropping the screen to "Hold a beacon close to the phone"). Indoors, BLE
        // scanning drops the occasional packet even from a beacon sitting right next to the
        // phone — this needs to be generous enough that one or two missed packets never reach
        // it; only the beacon actually being taken away should.
        private const val STALE_AFTER_MILLIS = 8_000L

        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val container = appContainer()
                IdentifyFobViewModel(container.muleRepository, container.settingsRepository, container.bleConnectionLog)
            }
        }
    }
}
