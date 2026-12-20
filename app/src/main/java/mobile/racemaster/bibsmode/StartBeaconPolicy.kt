package mobile.racemaster.bibsmode

import mobile.racemaster.beacons.BeaconScanDecoder
import mobile.racemaster.beacons.DetectionTuning

/** Beacon 000 is the sweep's: it is never a runner's, so it is neither listed nor counted as anyone's beacon. */
internal const val SWEEP_BEACON_NUMBER = 0

/** Recorded on a start the operator forced through although its beacon was not in range (TODO.md: a refused start can be
 *  overridden deliberately). Lets the web app and a later reader tell it apart from a normal beacon-checked start. */
internal const val START_NO_BEACON_NOTE = "no-beacon"

/** The web app's timing method that makes the phones at Start and Finish the timers (`getTimingMethod`: 'Stopwatch', 'Dibbers'
 *  or 'Beacons'); compared case-insensitively as the web app does. */
internal fun usesBeaconTiming(timingMethod: String?): Boolean = timingMethod.equals("Beacons", ignoreCase = true)

/** One beacon currently audible, with its smoothed distance. */
internal data class NearbyBeacon(val beaconNumber: Int, val distanceMeters: Double)

/** One row of the Start screen's "nearby, not yet started" list. */
data class NearbyStartUi(val bibNumber: Int, val beaconNumber: Int, val distanceMeters: Double)

/** A start that was refused because its beacon is not in range (or none is issued), waiting for the operator to either start
 *  it anyway or cancel. [beaconNumber] is null when the bib has no beacon issued at all. */
data class StartRefusalUi(val bibNumber: Int, val beaconNumber: Int?)

internal sealed interface StartCheck {
    data object Present : StartCheck
    data class Absent(val beaconNumber: Int) : StartCheck
    data object NoBeaconIssued : StartCheck
}

/** Whether [bibNumber] may be started on beacon timing: its issued beacon must be among [nearby]. */
internal fun checkStart(bibNumber: Int, beaconByBib: Map<Int, Int>, nearby: List<NearbyBeacon>): StartCheck {
    val beacon = beaconByBib[bibNumber] ?: return StartCheck.NoBeaconIssued
    return if (nearby.any { it.beaconNumber == beacon }) StartCheck.Present else StartCheck.Absent(beacon)
}

/** The nearby beacons whose runners have not started yet, nearest first — column 2 of the Start screen. A beacon nobody holds
 *  the pairing for (or the sweep's) is left out: there is nobody to start. */
internal fun nearbyUnstarted(nearby: List<NearbyBeacon>, bibByBeacon: Map<Int, Int>, startedBibs: Set<Int>): List<NearbyStartUi> =
    nearby.mapNotNull { beacon ->
        val bib = bibByBeacon[beacon.beaconNumber] ?: return@mapNotNull null
        if (bib in startedBibs) null else NearbyStartUi(bib, beacon.beaconNumber, beacon.distanceMeters)
    }.sortedBy { it.distanceMeters }

/**
 * The beacons audible right now, keyed by beacon number: a smoothed RSSI per beacon, dropped after [staleAfterMillis] of
 * silence. Same smoothing as Close Mode's own list ([DetectionTuning.RSSI_SMOOTHING_ALPHA]); not thread-safe, so the ViewModel
 * feeds and reads it from its one scanning coroutine and the ticker that shares it must run on the same dispatcher.
 */
internal class StartBeaconTracker(private val staleAfterMillis: Long) {
    private class Tracking(val measuredPowerDbm: Int, var smoothedRssi: Double, var lastSeenAtMillis: Long)

    private val byBeacon = HashMap<Int, Tracking>()

    fun heard(beaconNumber: Int, measuredPowerDbm: Int, rssi: Int, nowMillis: Long) {
        if (beaconNumber == SWEEP_BEACON_NUMBER) return
        val existing = byBeacon[beaconNumber]
        if (existing == null) {
            byBeacon[beaconNumber] = Tracking(measuredPowerDbm, rssi.toDouble(), nowMillis)
        } else {
            existing.smoothedRssi = DetectionTuning.RSSI_SMOOTHING_ALPHA * rssi + (1 - DetectionTuning.RSSI_SMOOTHING_ALPHA) * existing.smoothedRssi
            existing.lastSeenAtMillis = nowMillis
        }
    }

    /** Beacons heard within the stale window and within [maxDistanceMeters], nearest first. */
    fun snapshot(nowMillis: Long, maxDistanceMeters: Double): List<NearbyBeacon> {
        byBeacon.values.removeAll { nowMillis - it.lastSeenAtMillis > staleAfterMillis }
        return byBeacon.map { (number, tracking) ->
            NearbyBeacon(number, BeaconScanDecoder.estimateDistanceMeters(tracking.measuredPowerDbm, tracking.smoothedRssi))
        }.filter { it.distanceMeters <= maxDistanceMeters }.sortedBy { it.distanceMeters }
    }

    fun clear() = byBeacon.clear()
}
