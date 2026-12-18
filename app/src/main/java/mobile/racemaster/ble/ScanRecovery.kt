package mobile.racemaster.ble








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
 * Counts the shared scan's results over an interval, for the periodic scan-health line — the
 * evidence that was missing when two phones stopped seeing each other: whether results stopped
 * arriving altogether, or only the ones from RaceMaster phones did.
 *
 * `results` counts what the BLE process forwarded to this process (only our beacons and phones —
 * see [ScanForwardFilter]); `raw` counts everything the radio delivered, reported separately by
 * that process ([recordRaw]), so a quiet `results` next to a busy `raw` reads as "nothing of ours
 * nearby" and not as "the scan died".
 */
internal class ScanHealthCounter {
    private var total = 0
    private var rawTotal = 0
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

    /** Adds [rawResults] — every result the radio delivered in the BLE process, filtered or not. */
    @Synchronized
    fun recordRaw(rawResults: Int) {
        rawTotal += rawResults
    }

    /** One log line for the interval since the previous call, then starts a new interval. The
     *  "ago" figures span the whole run, not just the interval, so a long silence stays visible. */
    @Synchronized
    fun summarizeAndReset(nowMillis: Long): String {
        fun ago(at: Long?) = at?.let { "${(nowMillis - it) / 1000}s" } ?: "never"
        val line = "results=$total raw=$rawTotal raceMaster=$raceMaster addresses=${distinct.size} " +
            "lastResultAgo=${ago(lastResultAtMillis)} lastRaceMasterAgo=${ago(lastRaceMasterAtMillis)}"
        total = 0
        rawTotal = 0
        raceMaster = 0
        distinct.clear()
        return line
    }
}

/**
 * Who wants the scan at full duty (LOW_LATENCY) right now.
 *
 * One physical scan serves every consumer, so its mode can't be set by whoever spoke last: peer
 * sync, Close Mode and the rest each register their own want here, and the scan runs at full duty
 * while anyone has one. (It used to be a single flag that peer sync alone set and cleared.)
 * Why full duty matters: a balanced scan listens 25% of the time, and a worn beacon advertising
 * every 200ms gives a runner at 5 m/s, inside a 3 m radius for about a second, only a packet or
 * two to be caught by. Pure, so the rule is unit-testable.
 */
internal class ScanModeDemand {
    private val owners = HashSet<String>()

    /** True while any owner wants full duty. */
    @get:Synchronized
    val lowLatency: Boolean get() = owners.isNotEmpty()

    /** Records [owner]'s current want; returns the resulting [lowLatency]. */
    @Synchronized
    fun set(owner: String, wanted: Boolean): Boolean {
        if (wanted) owners.add(owner) else owners.remove(owner)
        return owners.isNotEmpty()
    }
}

/** Why the native scan should be replaced with a fresh one — see [ScanRestartPolicy]. */
internal enum class ScanRestartReason {
    /** The scan has run long enough that Android is about to downgrade it. */
    TOO_OLD,

    /** Nothing at all has been delivered for too long: the scan is dead. */
    SILENT,
}

/**
 * When to replace the native scan with a fresh registration.
 *
 * Android gives an unfiltered scan 30 minutes. Past that the stack marks it "Forced" opportunistic
 * (visible in `dumpsys bluetooth_manager` as `Forced` on the app's ongoing scan, with the scan's stop
 * time exactly 30:00 after its start): from then on the app only receives the results other apps'
 * scans happen to collect. Seen live overnight on both count phones: 30 minutes after the scan started
 * they stopped hearing any RaceMaster phone at all, for 13 hours, while the beacons — which Google Play
 * Services' own filtered scan also surfaces — kept arriving, so the scan never looked dead. On the Mule
 * the same thing recurred every 33 minutes (30 of scanning, 3 for the watchdog to notice, then a
 * restart), 25 times by morning. A fresh registration gets a fresh 30 minutes, so the scan is replaced
 * well inside that, before it can degrade. Pure, so the rule is unit-testable.
 */
internal class ScanRestartPolicy(
    private val maxAgeMillis: Long,
    private val maxSilenceMillis: Long,
) {
    fun reasonToRestart(startedAtMillis: Long, lastResultAtMillis: Long, nowMillis: Long): ScanRestartReason? = when {
        nowMillis - startedAtMillis >= maxAgeMillis -> ScanRestartReason.TOO_OLD
        nowMillis - lastResultAtMillis >= maxSilenceMillis -> ScanRestartReason.SILENT
        else -> null
    }
}

/**
 * Whether the next native scan carries the native [ScanForwardFilter] filters or none.
 *
 * Filters keep Android 8.1+ delivering results with the screen off, but a phone has a fixed pool of them shared by every
 * app (30 on witty-warbler, a Samsung SM-G556B on Android 16) and a scan whose filters do not fit is blocked outright: it
 * delivers nothing, however the screen is. Seen live 2026-12-18: Samsung's own beacon manager took 9-10 slots as the screen
 * woke and this app's 3 were refused ("Blocked: 3 filters of mobile.racemaster becuz only 0 slots left" in
 * `dumpsys bluetooth_manager`), so detection stopped completely with the screen on. An unfiltered scan has no such
 * dependency, only the screen-off suspension. So a scan that goes silent is retried the other way: whichever of the two
 * the phone will actually deliver results for wins, and it stays until it too goes silent. Pure, so it is unit-testable.
 */
internal object ScanFilterChoice {
    /** Which way the very first scan goes. Android 15+ (SDK 35) shares a small pool of hardware filter slots between every app
     *  and blocks a scan whose filters do not fit; on the Android 16 SM-G556B that scan went completely silent, unfiltered
     *  retries included (witty-warbler, 2026-12-18). Those phones start unfiltered, as this app always did. Older Androids
     *  start filtered: the Android 9 SM-G390F keeps delivering with the screen off that way and showed no such blocking.
     *  (The adapter's own isOffloadedFilteringSupported() says true on both, so it cannot tell them apart.) */
    fun initial(sdkInt: Int): Boolean = sdkInt < FIRST_SDK_WITH_FILTER_SLOT_BLOCKING

    private const val FIRST_SDK_WITH_FILTER_SLOT_BLOCKING = 35

    fun next(filtered: Boolean, restartReason: ScanRestartReason?): Boolean =
        if (restartReason == ScanRestartReason.SILENT) !filtered else filtered
}

/** One finished scan silence: how long no results arrived, and whether the scan had been delivering
 *  a dense stream just before it stopped (the signature of a stall, see [ScanStallTracker]). */
internal data class ScanStall(val silentMillis: Long, val denseBefore: Boolean)

/**
 * Spots the shared scan abruptly going silent while it was delivering a dense stream of results.
 * Runs in the BLE process on the RAW stream — everything the radio delivers, before [ScanForwardFilter]
 * drops what isn't ours — because the density of that raw stream is the evidence (see below), and
 * the main process only sees the filtered remainder.
 *
 * Seen live on one phone, repeatedly: the Bluetooth stack stopped delivering scan results for 10-40s
 * (usually while a GATT link was hung or being torn down), then delivered the held-back results in
 * one burst. The beacons and the partner both looked absent for the duration, which Count Mode read
 * as "walked away" ("Left the pen?"). The results were late, not lost.
 *
 * What tells it from a phone that has really left: a stall is an ABRUPT cut from a dense stream (the
 * pen has dozens of advertisers; the scan was delivering several results a second) to nothing at all,
 * while moving out of range fades the stream out over several seconds, and a phone in an empty field
 * never had a dense stream to cut. Pure, so the rule is unit-testable.
 */
internal class ScanStallTracker(
    private val silentMillis: Long = 3_000L,
    private val densityWindowMillis: Long = 5_000L,
    private val denseResultCount: Int = 30,
) {
    private val recentResults = ArrayDeque<Long>()
    private var lastResultAtMillis: Long? = null
    private var denseAtLastResult = false
    private var startReported = false

    /** Records a scan result. Returns the silence it ended when that was at least [silentMillis]
     *  long, else null. */
    @Synchronized
    fun resultReceived(nowMillis: Long): ScanStall? {
        val previous = lastResultAtMillis
        val wasDense = denseAtLastResult
        recentResults.addLast(nowMillis)
        while (recentResults.isNotEmpty() && nowMillis - recentResults.first() > densityWindowMillis) recentResults.removeFirst()
        lastResultAtMillis = nowMillis
        denseAtLastResult = recentResults.size >= denseResultCount
        startReported = false
        if (previous == null || nowMillis - previous < silentMillis) return null
        return ScanStall(nowMillis - previous, wasDense)
    }

    /** True exactly once per stall, from the first poll that finds the scan in an abrupt silence —
     *  dense just before, nothing for [silentMillis] since. Polled, since silence is by definition
     *  not a result arriving. */
    @Synchronized
    fun stallStarted(nowMillis: Long): Boolean {
        if (startReported) return false
        val last = lastResultAtMillis ?: return false
        if (!denseAtLastResult || nowMillis - last < silentMillis) return false
        startReported = true
        return true
    }
}

/**
 * Spots the Bluetooth stack itself degrading, from how long its scan stalls last (see [ScanStallTracker]).
 *
 * Measured over the 2026-12-15/16 soak on all three phones: the average stall — the silence between scan
 * results while the room was full of advertisers — grew steadily, about 0.4-1 s every hour, from ~3 s on a freshly
 * enabled stack to 12-16 s after a day or three. At that point every pull of the phone timed out, the leaf missed
 * its partner and beacons ("Left the pen?" while it hadn't), and the web app showed it offline. Restarting the `:ble`
 * subprocess did nothing (the growth carried straight on across an app reinstall); switching Bluetooth off and on
 * returned it to ~3 s at once, on the mule's own adapter reset and on a hand toggle of a leaf.
 *
 * So the rule is on the TREND, not one stall: the stack is degraded when, over the last [windowMillis], stalls
 * that cut a dense stream (the only kind [recordSilence] counts — an empty room's silence says nothing about the
 * stack) averaged at least [meanThresholdMillis] in BOTH halves of the window, with at least [minStallsPerHalf] in each.
 * Requiring both halves means one burst of long stalls (a hung GATT link produces 10-40 s ones) can never fire it, and
 * that it cannot fire until a full window of evidence exists. Pure, so the rule is unit-testable.
 */
internal class ScanGapMonitor(
    private val windowMillis: Long,
    private val meanThresholdMillis: Long,
    private val minStallsPerHalf: Int,
) {
    private val stalls = ArrayDeque<Pair<Long, Long>>() // (when the silence ended, how long it was)

    /** A silence of [silentMillis] ended at [nowMillis]. Only silences that cut a [denseBefore] stream count. */
    @Synchronized
    fun recordSilence(nowMillis: Long, silentMillis: Long, denseBefore: Boolean) {
        if (denseBefore) stalls.addLast(nowMillis to silentMillis)
        prune(nowMillis)
    }

    /** True when the stack looks degraded — see the class doc. */
    @Synchronized
    fun degraded(nowMillis: Long): Boolean {
        prune(nowMillis)
        val midpoint = nowMillis - windowMillis / 2
        val (older, newer) = stalls.partition { it.first < midpoint }
        return halfDegraded(older) && halfDegraded(newer)
    }

    /** Forget everything — the stack was just reset, so what was measured no longer describes it. */
    @Synchronized
    fun reset() = stalls.clear()

    /** The mean silence over the last window, or null with no stalls in it: for the log line that explains a firing. */
    @Synchronized
    fun meanMillis(nowMillis: Long): Long? {
        prune(nowMillis)
        return if (stalls.isEmpty()) null else stalls.sumOf { it.second } / stalls.size
    }

    private fun halfDegraded(half: List<Pair<Long, Long>>): Boolean =
        half.size >= minStallsPerHalf && half.sumOf { it.second } / half.size >= meanThresholdMillis

    private fun prune(nowMillis: Long) {
        while (stalls.isNotEmpty() && nowMillis - stalls.first().first > windowMillis) stalls.removeFirst()
    }
}

/**
 * The main process's view of the BLE process's stall reports (see [ScanStallTracker]): whether the
 * scan is stalled right now, and when the last stall ended, so Count Mode can hold off "Left the pen?"
 * while results are late and give beacons a fair chance to be heard again once they resume.
 *
 * Times are this process's own receipt times for the reports — the hop is a oneway Binder call, so
 * the lag is negligible against the seconds-scale rules here. A stall that never reports its end
 * (the BLE process died mid-stall) stops counting after [maxStallMillis]; real stalls were 10-40s.
 * Pure, so the rule is unit-testable.
 */
internal class ScanStallHold(
    private val settleMillis: Long = 3_000L,
    private val maxStallMillis: Long = 60_000L,
) {
    private var stalledSinceMillis: Long? = null
    private var stallEndedAtMillis: Long? = null

    @Synchronized
    fun stallStarted(nowMillis: Long) {
        stalledSinceMillis = nowMillis
    }

    /** Results resumed after a silence of [silentMillis]. Only a silence that followed a dense stream
     *  counts as a stall end (starts the settle period and the quiet clock). */
    @Synchronized
    fun silenceEnded(nowMillis: Long, denseBefore: Boolean) {
        stalledSinceMillis = null
        if (denseBefore) stallEndedAtMillis = nowMillis
    }

    /** The BLE process went away: whatever it had reported is moot. */
    @Synchronized
    fun reset() {
        stalledSinceMillis = null
    }

    /** When the most recent stall ended (results resumed), or null if none has. Anything judging
     *  "how long has X been quiet" should not count time before this: the scan wasn't listening. */
    @Synchronized
    fun lastStallEndedAtMillis(): Long? = stallEndedAtMillis

    /** True while the scan is stalled, or only just stopped being. */
    @Synchronized
    fun suspected(nowMillis: Long): Boolean {
        val since = stalledSinceMillis
        if (since != null && nowMillis - since < maxStallMillis) return true
        val ended = stallEndedAtMillis
        return ended != null && nowMillis - ended < settleMillis
    }
}

/**
 * Which scan results are worth forwarding from the BLE process to the main one: our own beacons
 * (named `RM.NNN±P`, see [mobile.racemaster.beacons.DxCp27Protocol.parseRaceDeviceName]) and
 * RaceMaster phones (the Mule GATT service, or the Mule Mode marker service).
 *
 * Everything else in the room — other people's beacons, headphones, watches — is dropped before it
 * crosses the process boundary. A room full of foreign iBeacons (30, each once a second, seen live)
 * otherwise puts dozens of results a second through Binder and every consumer's filter for no use
 * to anyone: every consumer of the shared scan already discards all of it. The one thing that needs
 * unfiltered results, programming a beacon, runs its own scan (DxCp27Client) and never passes
 * through here. Pure, so the rule is unit-testable.
 *
 * The same rule is also given to Android as native scan filters ([NATIVE_SERVICE_UUIDS], [NATIVE_SERVICE_DATA_UUIDS]):
 * a scan with no filter is suspended by Android 8.1+ whenever the screen is off, and a filtered one is not. This
 * function still runs on whatever the native filter lets through, since the native filter is only as exact as
 * Android's matching allows. Side effect: the raw stream the stall tracker watches is now just our adverts, not every
 * device in the room.
 */
internal object ScanForwardFilter {
    /** The service UUID every RaceMaster phone's primary advertisement carries. The Mule Mode marker UUID is deliberately not
     *  here: it only ever rides in the same packet as this one (see PeripheralSyncService.buildPrimaryAdvertiseData), so
     *  this one alone matches every phone, and each native filter costs one of the phone's shared, limited filter slots. */
    val NATIVE_SERVICE_UUIDS: List<java.util.UUID> = listOf(
        mobile.racemaster.mule.MuleGattProfile.SERVICE_UUID,
    )

    /** Service-data UUIDs identifying one of our beacons. [isOurs] recognises a beacon by its `RM.NNN±P` name, which
     *  Android's native filter cannot match (exact names only, no prefix), so the native filter takes the beacon
     *  hardware's own vendor service data instead: present in every advertisement the DX-CP27 sends whatever its slots are
     *  configured to (see [mobile.racemaster.beacons.DxCp27Protocol.VENDOR_IDENTITY_SERVICE_UUID]). A beacon without it
     *  would be dropped before [isOurs] ever saw it. */
    val NATIVE_SERVICE_DATA_UUIDS: List<java.util.UUID> = listOf(
        mobile.racemaster.beacons.DxCp27Protocol.VENDOR_IDENTITY_SERVICE_UUID,
    )

    fun isOurs(name: String?, serviceUuids: Collection<java.util.UUID>): Boolean {
        if (name != null && mobile.racemaster.beacons.DxCp27Protocol.parseRaceDeviceName(name) != null) return true
        return mobile.racemaster.mule.MuleGattProfile.SERVICE_UUID in serviceUuids ||
            mobile.racemaster.mule.MuleGattProfile.MULE_MODE_MARKER_SERVICE_UUID in serviceUuids
    }
}
