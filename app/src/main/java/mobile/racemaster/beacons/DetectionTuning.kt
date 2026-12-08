package mobile.racemaster.beacons

import kotlin.time.Duration.Companion.milliseconds

/** Tuning shared by every feature that reads beacon sightings (Count Mode, Close Mode, the
 *  checkpoint engine and the fob tools), so the one policy lives in one place. */
internal object DetectionTuning {
    /**
     * The close-range policy cap: a beacon further away than this is not counted/committed. From
     * docs/beacon-detection-plan.md's 2026-11-05 update ("not so loose (<3m)" for the finish line,
     * and "only close-range beacons should be counted" for Count Mode). Applied identically to the
     * checkpoint engine's detections and Count Mode's. Count Mode's own copy was started identical
     * and is tuned against real hardware like every other distance constant here — split it back
     * out if the two ever need to differ. Promoted to a per-race setting in phase 3
     * (beaconMaxDistanceMeters).
     */
    const val MAX_DETECTION_DISTANCE_METERS = 3.0

    /**
     * Weight given to each new raw RSSI reading in the running average — low, so one noisy packet
     * barely moves the estimate; still responsive enough to follow a beacon actually being carried
     * away within a second or two.
     */
    const val RSSI_SMOOTHING_ALPHA = 0.15

    /** How often the live beacon lists (Close Mode, Identify Fob, Range Calibration) re-sort and
     *  re-render from the latest sightings. */
    val LIVE_LIST_RECOMPUTE_INTERVAL = 300.milliseconds
}
