package mobile.racemaster.appupdate

import mobile.racemaster.serverstatus.ServerStatus

/** The rules for the in-app updater, kept apart from the repository and UI so each can be tested on its own. */
object AppUpdatePolicy {
    /** Which server build this app may update to. A debug build is signed with a different key from a release one, so
     *  Android would refuse to install one over the other: each only ever asks for its own kind. */
    fun variantFor(isDebugBuild: Boolean): String = if (isDebugBuild) "debug" else "release"

    /** Newer means a higher versionCode: it only ever increases, unlike the display name. */
    fun isNewer(offeredVersionCode: Int, installedVersionCode: Int): Boolean = offeredVersionCode > installedVersionCode

    /** The automatic check runs only when the server is reachable and this phone's login is accepted. Never while Server
     *  sync is off (PAUSED): such phones are on capped data and are meant to make no server requests at all. */
    fun mayCheckAutomatically(status: ServerStatus): Boolean = status == ServerStatus.ONLINE

    /** "19.4 MB" style size for the confirm dialog. */
    fun formatSize(bytes: Long): String = when {
        bytes >= 1_000_000 -> "%.1f MB".format(java.util.Locale.US, bytes / 1_000_000.0)
        bytes >= 1_000 -> "%.0f KB".format(java.util.Locale.US, bytes / 1_000.0)
        else -> "$bytes bytes"
    }
}
