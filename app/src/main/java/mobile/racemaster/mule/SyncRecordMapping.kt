package mobile.racemaster.mule

import mobile.racemaster.entrylog.HistoryAction
import mobile.racemaster.entrylog.HistoryLineEntity
import mobile.racemaster.entrylog.HistoryMode
import mobile.racemaster.peersync.PeerSeenRecordEntity
import mobile.racemaster.util.elapsedSeconds

// See toSyncRecord's own doc for why each of these Time-mode actions sends a null splitTime
// rather than a computed elapsed value — every one of them is a boundary/heartbeat marker, never
// a real timed crossing.
private val NON_SPLIT_TIME_ACTIONS = setOf(
    HistoryAction.MODE_START, HistoryAction.PING, HistoryAction.LOCATION,
    HistoryAction.RESET, HistoryAction.NEW_RACE, HistoryAction.GO,
)

/**
 * Maps a unified history line into the wire/server record shape. [raceStartedAtMillis] is the
 * race's `timeModeStartedAtMillis` (a Time-mode row's own t=0 reference) — `splitTime` is
 * elapsed-seconds-since-start, only for a real Time-mode row; a Bibs-mode row has no stopwatch
 * of its own, so its `splitTime` stays null and it relies purely on `timestampMillis`, the raw
 * wall-clock instant the record was created. `bibNumber` is a straight passthrough of the local
 * column — already null for every non-`BIB_REQUIRED_ACTIONS` row, including every Time-mode row
 * (see [SyncRecord]'s own doc for why neither field carries any discriminator meaning any more).
 * No device name is attached here — the caller already knows (and separately threads through)
 * which device this batch of records belongs to; see [SyncRecord]'s own doc for why that's not
 * repeated per line either — location is the same story: it travels only via `note` on
 * `HistoryAction.LOCATION` rows, which this function passes through unchanged like any other
 * row's `note`, rather than as a field of its own here.
 *
 * MODE_START's `splitTime` is deliberately always null, regardless of mode — it's written at the
 * exact same instant as the real Start marker right after it (see
 * TimeModeRepository.startStopwatch), so a naive elapsed calculation would come out "00:00:00",
 * indistinguishable from a genuine Start; its own explicit mode declaration already lives in
 * `note` instead (see `AppMode.wireName()`), so there's nothing left for `splitTime` to signal.
 * PING is null for the same "never meant to look like a real timed split" reason — see
 * HistoryAction.PING's own doc: a heartbeat row must never be mistaken for a genuine split by
 * whatever reads this wire record, on the phone or the web app alike. LOCATION, RESET, and
 * NEW_RACE are null too, for the same reason again — every one of them is a boundary marker
 * (LOCATION's own destination travels in `note`), never a real timed crossing, and Bibs/CP's own
 * rows of these three already send null here unconditionally (mode != TIME), so a Time-mode row
 * carrying a real elapsed value was the one inconsistent case each time (confirmed in the field:
 * it looked exactly like a genuine split — RESET's own "when was this closed" and NEW_RACE's own
 * "when was this race created" are both genuinely meaningful facts, but neither is a *split*, and
 * NEW_RACE's own elapsed value in particular is actively misleading: it's computed against
 * whatever timeModeStartedAtMillis happens to be at push time, not what it was — usually still
 * null — the instant NEW_RACE itself was actually written). Racemaster (the web app)'s own
 * mobile-files-devices.js:buildSegmentView has to work around the resulting loss of its own
 * splitTime-based Time/Bibs classification signal for these three actions — see its own doc.
 */
fun HistoryLineEntity.toSyncRecord(raceStartedAtMillis: Long?): SyncRecord {
    val splitTime = if (mode == HistoryMode.TIME && action !in NON_SPLIT_TIME_ACTIONS) {
        val elapsedMillis = raceStartedAtMillis?.let { timestampMillis - it } ?: 0L
        elapsedSeconds(elapsedMillis).toInt()
    } else {
        null
    }
    return SyncRecord(
        action = action.toServerAction(),
        bibNumber = bibNumber,
        splitTime = splitTime,
        splitNumber = splitNumber,
        lineNumber = lineNumber,
        refLineNumber = refLineNumber,
        note = note,
        timestampMillis = timestampMillis,
        syncedAtMillis = syncedAtMillis,
    )
}

// internal, not private, so tests can build a realistic PeerSeenRecordEntity.action/SyncRecord.action
// wire string directly from a HistoryAction rather than duplicating this mapping by hand.
internal fun HistoryAction.toServerAction(): String = when (this) {
    // Time Mode
    HistoryAction.SPLIT -> "Split"
    // Bibs Mode
    HistoryAction.FINISH -> "Finish"
    HistoryAction.RETIRE -> "DNF"
    HistoryAction.IGNORE -> "Ignore"
    HistoryAction.SENIORS -> "Seniors"
    HistoryAction.JUNIORS -> "Juniors"
    HistoryAction.MALE -> "Male"
    HistoryAction.FEMALE -> "Female"
    HistoryAction.CLOCK -> "Clock"
    // CP Mode
    HistoryAction.PASS -> "Pass"
    // Shared
    HistoryAction.START -> "Start"
    HistoryAction.RESET -> "Reset"
    HistoryAction.UNDO -> "Undo"
    // See HistoryAction.PING's own doc — a periodic heartbeat, not a real logged event.
    HistoryAction.PING -> "Ping"
    // See HistoryAction.GO's own doc.
    HistoryAction.GO -> "Go"
    // Deliberately distinct from "Start" on the wire — the whole point is letting the web app
    // tell this boundary marker apart from a mode's own real Start/Clock row (see
    // HistoryAction.MODE_START's own doc), even though both show as "Start" in this app's UI.
    HistoryAction.MODE_START -> "ModeStart"
    // See HistoryAction.LOCATION's own doc — this marker's own new-location value travels via
    // `note`, not this action string.
    HistoryAction.LOCATION -> "Location"
    // See HistoryAction.NEW_RACE's own doc — this is the wire signal every recipient
    // (server, a Mule's own pull cache, the web app) must recognize and act on: discard
    // whatever's already held for this exact race+device identity before applying what follows.
    HistoryAction.NEW_RACE -> "NewRace"
    // Close Mode / Count Mode — see each action's own doc. Plain, distinct wire strings; the
    // beacon number/battery payload travels in `note`, same as every other action that needs
    // more than bib/split can carry.
    HistoryAction.CLOSE -> "Close"
    HistoryAction.CLOSE_REOPENED -> "CloseReopened"
    HistoryAction.COUNT_SEEN -> "CountSeen"
    HistoryAction.COUNT_COMPLETE -> "CountComplete"
    HistoryAction.COUNT_STOPPED -> "CountStopped"
    HistoryAction.COUNT_EJECTED -> "CountEjected"
    HistoryAction.COUNT_UNEJECTED -> "CountUnejected"
}

/**
 * Reconstructs the original [HistoryAction] from a pulled [SyncRecord]'s own wire fields — the
 * exact inverse of [toServerAction] above, kept right beside it so the two can never quietly
 * drift apart. This is what lets Mule Source Detail (a pulled record) render an action label
 * via the very same [mobile.racemaster.entrylog.displayName] a local race's own history
 * (Race History) uses, instead of showing the raw wire string — which isn't the same wording
 * (e.g. "DNF" on the wire vs. this app's own "Retire"). Every wire value maps to exactly one
 * [HistoryAction] — "Split" and "Finish" are no longer ambiguous with each other now that a
 * Time split is sent as its own honest "Split" (see [toServerAction]), not disguised as
 * "Finish".
 */
fun SyncRecord.toHistoryAction(): HistoryAction = wireActionToHistoryAction(action)

/** Same inverse mapping as [SyncRecord.toHistoryAction], for a [PeerSeenRecordEntity] row — its
 *  own `action` column is the identical wire string [mobile.racemaster.peersync.PeerSyncRepository.mergeRecords] copied
 *  straight from the originating [SyncRecord], so this just delegates rather than risking the two
 *  quietly drifting apart. */
fun PeerSeenRecordEntity.toHistoryAction(): HistoryAction = wireActionToHistoryAction(action)

private fun wireActionToHistoryAction(action: String): HistoryAction = when (action) {
    "Split" -> HistoryAction.SPLIT
    "Finish" -> HistoryAction.FINISH
    "Start" -> HistoryAction.START
    "DNF" -> HistoryAction.RETIRE
    "Ignore" -> HistoryAction.IGNORE
    "Seniors" -> HistoryAction.SENIORS
    "Juniors" -> HistoryAction.JUNIORS
    "Male" -> HistoryAction.MALE
    "Female" -> HistoryAction.FEMALE
    "Clock" -> HistoryAction.CLOCK
    "Pass" -> HistoryAction.PASS
    "Reset" -> HistoryAction.RESET
    "Undo" -> HistoryAction.UNDO
    "ModeStart" -> HistoryAction.MODE_START
    "Location" -> HistoryAction.LOCATION
    "NewRace" -> HistoryAction.NEW_RACE
    "Ping" -> HistoryAction.PING
    "Go" -> HistoryAction.GO
    "Close" -> HistoryAction.CLOSE
    "CloseReopened" -> HistoryAction.CLOSE_REOPENED
    "CountSeen" -> HistoryAction.COUNT_SEEN
    "CountComplete" -> HistoryAction.COUNT_COMPLETE
    "CountStopped" -> HistoryAction.COUNT_STOPPED
    "CountEjected" -> HistoryAction.COUNT_EJECTED
    "CountUnejected" -> HistoryAction.COUNT_UNEJECTED
    // An unrecognized wire value — includes a legacy "Stop" from a not-yet-upgraded peer or an
    // old server-side file (STOP was removed — see HistoryAction's own doc); should otherwise
    // not get here.
    else -> HistoryAction.IGNORE
}
