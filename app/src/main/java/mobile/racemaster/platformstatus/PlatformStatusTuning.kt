package mobile.racemaster.platformstatus

internal object PlatformStatusTuning {
    const val MAX_FILE_SIZE_BYTES = 2L * 1024 * 1024

    const val CONNECT_HEALTH_MIN_SAMPLE = 5

    const val CONNECT_HEALTH_WARNING_THRESHOLD = 0.4

    // See dominantFailurePeerName's own doc. Both gates matter: FAILURE_MIN_COUNT keeps 1
    // failure out of 1 against a peer from immediately being called "dominant" (that's just
    // the only data point so far, not a pattern), and FAILURE_FRACTION is what actually
    // distinguishes "basically only this one peer" from "failures spread across several
    // peers, one of which happens to be the single largest share".
    const val DOMINANT_FAILURE_MIN_COUNT = 3

    const val DOMINANT_FAILURE_FRACTION = 0.7

    const val ADVERTISING_FAILURE_THRESHOLD = 5

    const val CONNECT_HEALTH_WINDOW = 20
}
