package mobile.racemaster.data.ble

/**
 * Which main-process scan session [BleHardwareService]'s native scan currently belongs to.
 *
 * Before this existed, `scanStop(requestId)` cancelled whatever scan was running no matter whose
 * requestId it carried, and `scanStart` returned early whenever a job already existed. So a stop
 * left over from an older session could kill a newer session's scan, and a start for a newer
 * session could silently adopt (and not restart) an older one — either way leaving the main process
 * believing it was scanning while nothing was. Pure so the rule is unit-testable; no Android/
 * coroutine dependency.
 */
internal class ScanSessionTracker {
    private var currentRequestId: Long? = null

    /** Records [requestId] as the live session. True when it's a different session from the one
     *  before (the caller must replace the running scan), false when it's a repeat of the current
     *  one (the caller may keep the running scan, if it's still alive). */
    @Synchronized
    fun begin(requestId: Long): Boolean {
        val isNewSession = currentRequestId != requestId
        currentRequestId = requestId
        return isNewSession
    }

    /** True when [requestId] is the live session, i.e. the scan should be stopped. A stop for any
     *  other (older, already replaced) session is ignored. */
    @Synchronized
    fun end(requestId: Long): Boolean {
        if (currentRequestId != requestId) return false
        currentRequestId = null
        return true
    }
}

/**
 * When [mobile.racemaster.data.peersync.PeerSyncEngine] should restart the shared BLE scan because
 * the partner it was paired with has gone unseen — a scan can go deaf for the one kind of
 * advertisement that matters while the rest of the radio looks healthy, and restarting Count Mode
 * (which restarts the scan) was observed to bring the partner straight back.
 *
 * Only ever the scan is restarted: nothing here touches the nearby-peer map, the pick or its grace
 * period, or the beacon sighting times, so a partner that really has walked away is handled exactly
 * as before — it still ages out, un-pairs and (with no beacons either) raises "Left the pen?". The
 * only cost of a restart when the partner is genuinely gone is a scan that finds nothing again.
 * Bounded by a cooldown and a per-absence cap so a long absence doesn't restart forever; a sighting
 * of the partner ends the absence and resets the cap.
 */
internal class PartnerScanRecovery(
    private val unseenMillis: Long = 8_000L,
    private val cooldownMillis: Long = 60_000L,
    private val maxRestartsPerAbsence: Int = 3,
) {
    private var lastRestartAtMillis: Long? = null
    private var restartsThisAbsence = 0

    /** [partnerLastSeenAtMillis] is the last advertisement seen from the partner this phone was
     *  paired with (null if it never had one); [expectingPartner] is false when this phone isn't
     *  actively looking for one (no mode screen up). True means "restart the scan now" — and counts
     *  it as done. */
    @Synchronized
    fun shouldRestart(nowMillis: Long, partnerLastSeenAtMillis: Long?, expectingPartner: Boolean): Boolean {
        if (!expectingPartner || partnerLastSeenAtMillis == null) {
            restartsThisAbsence = 0
            return false
        }
        if (nowMillis - partnerLastSeenAtMillis < unseenMillis) {
            restartsThisAbsence = 0
            return false
        }
        if (restartsThisAbsence >= maxRestartsPerAbsence) return false
        val last = lastRestartAtMillis
        if (last != null && nowMillis - last < cooldownMillis) return false
        lastRestartAtMillis = nowMillis
        restartsThisAbsence++
        return true
    }
}

/**
 * Counts the shared scan's results over an interval, for the periodic scan-health log line — the
 * evidence that was missing when two phones stopped seeing each other: whether results stopped
 * arriving altogether, or only the ones from RaceMaster phones did.
 */
internal class ScanHealthCounter {
    private var total = 0
    private var raceMaster = 0
    private var lastResultAtMillis: Long? = null
    private var lastRaceMasterAtMillis: Long? = null
    private val distinct = HashSet<String>()

    @Synchronized
    fun record(nowMillis: Long, address: String, isRaceMaster: Boolean) {
        total++
        lastResultAtMillis = nowMillis
        distinct.add(address)
        if (isRaceMaster) {
            raceMaster++
            lastRaceMasterAtMillis = nowMillis
        }
    }

    /** One log line for the interval since the previous call, then starts a new interval. The
     *  "ago" figures span the whole run, not just the interval, so a long silence stays visible. */
    @Synchronized
    fun summarizeAndReset(nowMillis: Long): String {
        fun ago(at: Long?) = at?.let { "${(nowMillis - it) / 1000}s" } ?: "never"
        val line = "results=$total raceMaster=$raceMaster addresses=${distinct.size} " +
            "lastResultAgo=${ago(lastResultAtMillis)} lastRaceMasterAgo=${ago(lastRaceMasterAtMillis)}"
        total = 0
        raceMaster = 0
        distinct.clear()
        return line
    }
}
