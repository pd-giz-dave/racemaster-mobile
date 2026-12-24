package mobile.racemaster.race

import mobile.racemaster.clocksync.AppClock
import mobile.racemaster.mule.MuleRepository
import mobile.racemaster.mule.PeripheralSyncService
import kotlin.time.Duration.Companion.days

/** True when [touchedAtMillis] is older than [maxAgeDays] ago — the one cutoff rule shared by
 *  [MuleRepository.pushToServer]'s own server-sync reconciliation, [PeripheralSyncService]'s
 *  relay-manifest serving (see its own `freshRelayManifest`), and
 *  [mobile.racemaster.racehistory.isSkippedAsStale]'s "too old, no longer checked/relayed"
 *  display badge — see [mobile.racemaster.settings.SettingsRepository.raceStaleAfterDays]'s
 *  own doc for the setting this reads. null (no activity signal at all — a Mule-pulled label
 *  never seen, or a local race with no history yet) is never stale; only a genuine timestamp
 *  older than the cutoff counts. */
internal fun isRaceStale(touchedAtMillis: Long?, maxAgeDays: Int, nowMillis: Long = AppClock.nowMillis()): Boolean {
    if (touchedAtMillis == null) return false
    return touchedAtMillis < nowMillis - maxAgeDays.days.inWholeMilliseconds
}
