package mobile.racemaster.platformstatus

import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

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

    // BluetoothAdapterResetter. Switching the adapter off, and on again, each take "several seconds" to be confirmed when done by
    // hand from the connection settings (field-observed on "zingy-brook", 2026-12-14), so these are generous: the OFF wait
    // is bounded because the reset is abandoned if the OS never turns it off, the ON wait because the app can do nothing
    // useful without Bluetooth and must not give up while it is still off.
    val ADAPTER_POLL_INTERVAL = 250.milliseconds
    val ADAPTER_OFF_TIMEOUT = 20.seconds
    val ADAPTER_ON_TIMEOUT = 30.seconds

    // An enable() made while the adapter is still turning off can be dropped, so it is repeated while the state stays OFF.
    val ADAPTER_ENABLE_RETRY_INTERVAL = 5.seconds
}
