package mobile.racemaster.localserver

import mobile.racemaster.mule.ProgressPayload

// Decides what a phone does with a progress envelope the web app POSTs to its local WiFi server —
// the same decision PeripheralSyncService.handleProgressPayload makes for an envelope written over
// Bluetooth, so adopting a phone into a race (docs: ToDo "Concept gap", ProgressPayload.targetRaceLabel)
// works identically whichever way the web app reaches it. Pure, so it can be tested on its own.
sealed interface LocalProgressRoute {
    /** Addressed at a different device: cache it in the targeted-relay inbox to forward on, and — when
     *  the envelope carries the adoption fields — have this phone record the adoption server-side on
     *  the web app's behalf (it may be able to reach the server when the web app cannot). */
    data class Forward(val targetDeviceId: String) : LocalProgressRoute

    /** For this phone's own race. [adoptInto] is the race label to adopt first (the envelope names this
     *  device and a different race than the one it is recording), or null for plain delivery. */
    data class Own(val adoptInto: String?) : LocalProgressRoute
}

fun routeProgressPayload(payload: ProgressPayload, ownDeviceId: String, currentRaceLabel: String?): LocalProgressRoute {
    val target = payload.targetDeviceId
    if (target != null && target != ownDeviceId) return LocalProgressRoute.Forward(target)
    val adoptInto = payload.targetRaceLabel
        ?.takeIf { target == ownDeviceId && it != currentRaceLabel }
    return LocalProgressRoute.Own(adoptInto)
}
