package mobile.racemaster.clocksync

import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Tuning for the app's own corrected clock ([AppClock]). The target is that any two phones agree within 1 s when a race starts. */
object ClockSyncTuning {
    /** The most uncertainty a clock may have and still be called "synced". Two phones each within this of the server are within
     *  twice it of each other, so 400 ms leaves a 200 ms margin on the 1 s goal. Also what sets the longest a sample stays
     *  good: (this - the sample's own half round trip) / [ASSUMED_DRIFT_PPM]. */
    val SYNC_MAX_UNCERTAINTY = 400.milliseconds

    /** How fast the phone's monotonic clock is assumed to gain or lose against true time, in parts per million, used to grow a
     *  sample's uncertainty as it ages. A phone crystal is typically 10 to 50 ppm; 50 ppm is 180 ms an hour. Start conservative
     *  and set from the drift actually measured on the phones (see this feature's README). Dependency: [SYNC_MAX_UNCERTAINTY]. */
    const val ASSUMED_DRIFT_PPM = 50L

    /** A ping slower than this is discarded: its error bound (half the round trip) is no use, and a congested link is the case
     *  where the "request and reply took equal time" assumption fails worst. */
    val MAX_USABLE_RTT = 3.seconds

    /** A new sample that moves the corrected clock by less than this keeps the old value (with the difference added to its
     *  uncertainty), so the displayed clock does not wobble on every ping. */
    val MIN_STEP = 50.milliseconds
}
