package mobile.racemaster.data.localserver

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import mobile.racemaster.data.mule.AvailableRace

/**
 * Ephemeral, in-memory-only record of whatever race(s) the web app most recently announced as
 * its own "currently open" race(s) over the local WiFi bridge (see [LocalHttpServer]'s
 * `POST /api/local/announce-race`) — the offline-safe substitute
 * [mobile.racemaster.data.mule.MuleRepository.getAvailableRaces] falls back to when it can't ask
 * the real server, and what a Mule phone also relays on over Bluetooth to its own nearby peers
 * (see [mobile.racemaster.data.mule.MuleSyncEngine]'s own announce-to-peers call sites) — a
 * receiving peer writes into its own instance of this same class via the matching BLE write
 * handler, so both paths end at the identical [replace] call with no further plumbing needed on
 * the read side.
 *
 * Deliberately a standalone leaf object with no dependency on [mobile.racemaster.data.mule.MuleRepository]
 * or [LocalServerRepository]: [LocalServerRepository] already depends on `MuleRepository` to
 * build [LocalHttpServer]'s own route table, so a reverse `MuleRepository -> LocalServerRepository`
 * edge would cycle. Both sides instead take this one dependency-free object from
 * `AppContainer` — `LocalHttpServer`/`PeripheralSyncService` write into it, `MuleRepository`
 * reads from it.
 *
 * No persistence, and deliberately so — a reconnect (WiFi or BLE) re-announces within one poll
 * tick either way, so surviving a process restart would only ever risk showing a stale race no
 * one's actually announced this session.
 */
class AnnouncedRaceRepository {
    private val _announced = MutableStateFlow<List<AvailableRace>>(emptyList())
    val announced: StateFlow<List<AvailableRace>> = _announced.asStateFlow()

    fun replace(races: List<AvailableRace>) {
        _announced.value = races
    }
}
