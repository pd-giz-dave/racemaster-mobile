package mobile.racemaster.appupdate

import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

internal object AppUpdateTuning {
    // How long after the server is first seen ONLINE in a session before the automatic update check runs, so it never competes
    // with the start-up work (a cold start on these phones can take ~14 s) or the first sync. The check is one small JSON
    // request, made once per app start; the manual check in Options has no such delay.
    val STARTUP_CHECK_DELAY = 20.seconds

    // Upper bound on one APK download (about 20 MB). A phone on a poor mobile link may take a while, but a download that has
    // made no end of progress for this long is abandoned and reported rather than left spinning for ever.
    val DOWNLOAD_TIMEOUT = 15.minutes

    // The download progress shown is refreshed at most once per this many bytes, so a fast link does not re-draw the screen
    // hundreds of times a second (an indeterminate or constantly changing bar kept the UI thread busy on these phones).
    const val PROGRESS_STEP_BYTES = 256 * 1024L
}
