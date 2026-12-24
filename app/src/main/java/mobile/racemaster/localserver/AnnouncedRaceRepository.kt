package mobile.racemaster.localserver

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import mobile.racemaster.clocksync.AppClock
import mobile.racemaster.serversync.AvailableRace

/** A short fingerprint of an announced race list, "" for none: what a phone reports in its DeviceInfo
 *  so a peer holding the same list does not send it again. Order does not matter, and `generatedAt` is
 *  left out (it moves without the race changing). Six hex digits (24 bits of a CRC-32), because
 *  DeviceInfo must stay inside one read (see MulePullClientTest's size check); a collision only skips
 *  one resend, and the next change to either list differs again. */
fun announcedRacesFingerprint(races: List<AvailableRace>): String {
    if (races.isEmpty()) return ""
    val text = races.map { "${it.raceLabel}\u0000${it.raceName}\u0000${it.raceDate}" }.sorted().joinToString("\u0001")
    val crc = java.util.zip.CRC32().apply { update(text.toByteArray(Charsets.UTF_8)) }
    return "%06x".format(crc.value and 0xFFFFFF)
}

/** Where a race announcement reached this phone from — see [RaceAnnouncement]. */
enum class AnnouncementSource(val label: String) {
    /** The racemaster server's own race list (`GET /api/mobile/races`) — see
     *  [mobile.racemaster.mule.MuleRepository.getAvailableRaces]. */
    SERVER("Server"),

    /** Another phone (a Mule) relaying the web app's announced race(s) over Bluetooth — the
     *  `ANNOUNCED_RACES` write handled in `PeripheralSyncService`. The writing central's own name
     *  isn't known at that point (that characteristic carries no hello/identity), so this is
     *  deliberately just "a Mule," never a specific device. */
    MULE_BLUETOOTH("Mule (Bluetooth)"),

    /** The web app itself, announcing directly to this phone over the local WiFi bridge — see
     *  [LocalHttpServer]'s `POST /api/local/announce-race`. */
    WEB_APP_WIFI("Web app (WiFi)"),
}

/** One race announcement as last received from one [source] — [AnnouncedRaceRepository.arrivals]
 *  holds at most one per ([raceLabel], [source]) pair, so a source that re-announces the same
 *  race every poll tick just refreshes [receivedAtMillis] instead of flooding the list. */
data class RaceAnnouncement(
    val raceLabel: String,
    val raceName: String,
    val raceDate: String,
    val source: AnnouncementSource,
    val receivedAtMillis: Long,
)

/**
 * Ephemeral, in-memory-only record of whatever race(s) the web app most recently announced as
 * its own "currently open" race(s) over the local WiFi bridge (see [LocalHttpServer]'s
 * `POST /api/local/announce-race`) — the offline-safe substitute
 * [mobile.racemaster.mule.MuleRepository.getAvailableRaces] falls back to when it can't ask
 * the real server, and what a Mule phone also relays on over Bluetooth to its own nearby peers
 * (see [mobile.racemaster.mule.MuleSyncEngine]'s own announce-to-peers call sites) — a
 * receiving peer writes into its own instance of this same class via the matching BLE write
 * handler, so both paths end at the identical [replace] call with no further plumbing needed on
 * the read side.
 *
 * Deliberately a standalone leaf object with no dependency on [mobile.racemaster.mule.MuleRepository]
 * or [LocalServerRepository]: [LocalServerRepository] already depends on `MuleRepository` to
 * build [LocalHttpServer]'s own route table, so a reverse `MuleRepository -> LocalServerRepository`
 * edge would cycle. Both sides instead take this one dependency-free object from
 * `AppContainer` — `LocalHttpServer`/`PeripheralSyncService` write into it, `MuleRepository`
 * reads from it.
 *
 * Also keeps [arrivals], a log of what was announced, by whom and when, for Race History's
 * "Announced" rows — separate from [announced] above, which is only ever the *current* list and
 * is overwritten wholesale by each WiFi/BLE announce.
 *
 * No persistence, and deliberately so — a reconnect (WiFi or BLE) re-announces within one poll
 * tick either way, so surviving a process restart would only ever risk showing a stale race no
 * one's actually announced this session.
 */
class AnnouncedRaceRepository(private val clock: () -> Long = AppClock::nowMillis) {
    private val _announced = MutableStateFlow<List<AvailableRace>>(emptyList())
    val announced: StateFlow<List<AvailableRace>> = _announced.asStateFlow()

    private val _arrivals = MutableStateFlow<List<RaceAnnouncement>>(emptyList())

    /** Newest first. */
    val arrivals: StateFlow<List<RaceAnnouncement>> = _arrivals.asStateFlow()

    /** Replaces the current announced list (WiFi bridge or BLE write) and logs each race as just
     *  received from [source]. */
    private val _lastWifiAnnouncement = MutableStateFlow<List<AvailableRace>>(emptyList())

    /** What the web app last announced over WiFi, kept apart from [announced] (which any source
     *  replaces). It is what `GET /api/local/status` reports back, so the web app can skip an
     *  announcement that says nothing new. */
    val lastWifiAnnouncement: StateFlow<List<AvailableRace>> = _lastWifiAnnouncement.asStateFlow()

    fun replace(races: List<AvailableRace>, source: AnnouncementSource) {
        _announced.value = races
        if (source == AnnouncementSource.WEB_APP_WIFI) _lastWifiAnnouncement.value = races
        recordArrivals(races, source)
    }

    /** Logs the server's own race list without touching [announced] — that list is
     *  [mobile.racemaster.mule.MuleRepository.getAvailableRaces]'s offline fallback, and the
     *  server's races aren't "announced by the web app". */
    fun recordServerRaces(races: List<AvailableRace>) {
        recordArrivals(races, AnnouncementSource.SERVER)
    }

    private fun recordArrivals(races: List<AvailableRace>, source: AnnouncementSource) {
        if (races.isEmpty()) return
        val now = clock()
        _arrivals.update { current ->
            val incoming = races.map { RaceAnnouncement(it.raceLabel, it.raceName, it.raceDate, source, now) }
            val replacedKeys = incoming.map { it.raceLabel }.toSet()
            val kept = current.filterNot { it.source == source && it.raceLabel in replacedKeys }
            (incoming + kept).sortedByDescending { it.receivedAtMillis }.take(MAX_ARRIVALS)
        }
    }

    private companion object {
        // Far more than the handful of races a day ever announces — only a backstop so a long
        // session against a server holding many old races can't grow this without bound.
        const val MAX_ARRIVALS = 200
    }
}
