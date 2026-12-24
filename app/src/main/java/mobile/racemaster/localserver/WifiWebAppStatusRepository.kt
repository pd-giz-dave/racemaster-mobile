package mobile.racemaster.localserver

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import mobile.racemaster.clocksync.AppClock

/**
 * The WiFi-bridge twin of [mobile.racemaster.platformstatus.BluetoothStateRepository]'s own
 * recordWebAppSeen/recordWebAppPush. That pair can only ever be written from
 * PeripheralSyncService's BLE GATT handlers, so a phone talking to the web app purely over
 * [LocalHttpServer] looked permanently "never seen"/"never pushed to" on the Mule Mode screen
 * even while actively serving it every poll tick. A dependency-free leaf, same convention as
 * [AnnouncedRaceRepository], so [LocalHttpServer] (the writer) and MuleModeViewModel (the
 * reader, via AppContainer) don't need to depend on each other.
 *
 * No address-pinning/isSink anti-spoofing dance like the BLE side's recordWebAppSeen needs —
 * every route here is already bearer-token gated (requireLocalToken), so there's no spoofing
 * risk to guard against: any authenticated caller IS the real web app.
 */
class WifiWebAppStatusRepository {
    private val lastSeenAtMillisFlow = MutableStateFlow<Long?>(null)
    val lastSeenAtMillis: StateFlow<Long?> = lastSeenAtMillisFlow.asStateFlow()

    private val lastPushedAtMillisFlow = MutableStateFlow<Long?>(null)
    val lastPushedAtMillis: StateFlow<Long?> = lastPushedAtMillisFlow.asStateFlow()

    fun recordSeen() {
        lastSeenAtMillisFlow.value = AppClock.nowMillis()
    }

    fun recordPush() {
        val now = AppClock.nowMillis()
        lastSeenAtMillisFlow.value = now
        lastPushedAtMillisFlow.value = now
    }
}
