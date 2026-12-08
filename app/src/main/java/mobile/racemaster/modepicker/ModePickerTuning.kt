package mobile.racemaster.modepicker

import kotlin.time.Duration.Companion.seconds

internal object ModePickerTuning {
    val MULE_RECOMPUTE_INTERVAL = 2.seconds

    const val MULE_STALE_AFTER_MILLIS = 15_000L
}
