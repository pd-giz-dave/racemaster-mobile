package mobile.racemaster.closemode

import java.util.concurrent.ConcurrentHashMap

/**
 * Keeps a beacon that has just been powered off from reappearing at once.
 *
 * The scan delivers late (a stalled scan hands over its held-back results in one burst, 10-40 s after they were heard) and a
 * beacon's last adverts may still be in flight when it powers down, so a just-closed beacon was re-heard a moment later,
 * relisted as nearby and recorded as re-presented (CLOSE_REOPENED) before it had actually gone quiet. For [minGapMillis]
 * after a close, everything heard from that beacon is ignored; after that a sighting is a real one (the beacon was turned
 * back on). Keyed by beacon number, since that is what a closed beacon is known by in the ledger. Pure, so it is unit-testable.
 */
internal class ClosedBeaconGate(private val minGapMillis: Long) {
    private val ignoredUntilMillis = ConcurrentHashMap<Int, Long>()

    fun beaconClosed(beaconNumber: Int, nowMillis: Long) {
        ignoredUntilMillis[beaconNumber] = nowMillis + minGapMillis
    }

    /** Ends the gap for [beaconNumber] early: its power-off turned out not to have happened, so it is still advertising and
     *  must be heard (and listed) again at once rather than after the gap. */
    fun release(beaconNumber: Int) {
        ignoredUntilMillis.remove(beaconNumber)
    }

    /** True while a sighting of [beaconNumber] must be ignored. The entry is dropped once its gap has passed. */
    fun shouldIgnore(beaconNumber: Int, nowMillis: Long): Boolean {
        val until = ignoredUntilMillis[beaconNumber] ?: return false
        if (nowMillis < until) return true
        ignoredUntilMillis.remove(beaconNumber, until)
        return false
    }

    fun clear() = ignoredUntilMillis.clear()
}

/** Whether the web app has talked to this phone over WiFi recently enough to count as connected: it polls every 30 s by
 *  default (the operator can change that), so a few missed polls are allowed before [staleAfterMillis] declares it gone. */
internal fun isWebAppWifiConnected(lastSeenAtMillis: Long?, nowMillis: Long, staleAfterMillis: Long): Boolean =
    lastSeenAtMillis != null && nowMillis - lastSeenAtMillis <= staleAfterMillis
