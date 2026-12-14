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

    /**
     * How long after a bib's last Pass at a checkpoint the same bib may be recorded there again.
     * A course that goes out and back (the same checkpoint visited twice, ToDo.MD "Some issues
     * with the Trigs race") needs the second visit recorded; the phone has no idea of the course,
     * so it simply treats a sighting this long after the previous one as a new visit, and one
     * inside it as the same visit seen again (a runner lingering, a beacon still in range, a
     * double tap), which is both not recorded by the beacon engine and still flagged as a
     * duplicate if typed in by hand. A guess, long enough to swallow a runner standing at the
     * checkpoint and short enough for a quick out-and-back at a junction: change this one number
     * once there is real field data. Only Pass is affected; a Finish, a Retire or a Start is still
     * recorded once per bib.
     */
    const val RESIGHTING_GAP_MILLIS = 60_000L

    /** How often the live beacon lists (Close Mode, Identify Fob, Range Calibration) re-sort and
     *  re-render from the latest sightings. */
    val LIVE_LIST_RECOMPUTE_INTERVAL = 300.milliseconds
}
