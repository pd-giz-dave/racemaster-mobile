package mobile.racemaster.beacons

import mobile.racemaster.entrylog.HistoryAction
import mobile.racemaster.entrylog.HistoryLineEntity

// The checkpoint beacon engine's "has this bib already been recorded here?" decision, kept apart from
// BeaconScanEngine (Android, Bluetooth, coroutines) so it is plain logic with a plain unit test.
//
// The engine reads the Bibs Mode list the operator already sees (see BeaconScanEngine's own doc) and asks
// whether a detected bib is still suppressed. A bib recorded as a Pass is suppressed only for
// DetectionTuning.RESIGHTING_GAP_MILLIS after its latest Pass, so an out-and-back course records the second
// visit; a bib with any other visible entry (a Finish, a Retire, a typed Start) stays suppressed for good, as
// before. Undoing the latest entry drops it from the list, so the bib is detectable again at once.

/** bib -> the time of its latest visible Pass when every visible entry for it is a Pass, or null when it
 *  has any other kind of entry (suppressed permanently). A bib with no visible entry is absent. */
internal fun resightingState(entries: List<HistoryLineEntity>): Map<Int, Long?> =
    entries.filter { it.bibNumber != null }
        .groupBy { it.bibNumber!! }
        .mapValues { (_, rows) ->
            if (rows.all { it.action == HistoryAction.PASS }) rows.maxOf { it.timestampMillis } else null
        }

/** True when a detection of [bib] at [nowMillis] must be ignored: it is already recorded and, for a Pass,
 *  [gapMillis] has not yet passed since the last one. */
internal fun isSuppressed(state: Map<Int, Long?>, bib: Int, nowMillis: Long, gapMillis: Long): Boolean {
    if (!state.containsKey(bib)) return false
    val lastPass = state[bib] ?: return true
    return nowMillis - lastPass < gapMillis
}
