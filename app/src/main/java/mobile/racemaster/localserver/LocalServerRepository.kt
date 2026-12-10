package mobile.racemaster.localserver

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import mobile.racemaster.mule.MuleRepository
import mobile.racemaster.platformstatus.DataTransferLog
import mobile.racemaster.progress.ProgressRepository
import mobile.racemaster.race.RaceRepository
import mobile.racemaster.settings.SettingsRepository
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Decides when [LocalHttpServer] should actually be running (connected to WiFi — the dongle
 * scenario this feature exists for has no other way to be reached — AND the operator hasn't
 * turned it off, see [SettingsRepository.localServerOff]) and owns starting/stopping it plus
 * [NsdAdvertiser] together, exposing [pairingInfo] for the setup screen.
 *
 * [LocalServerService] is the only caller of [start]/[stop] — this class makes the decision,
 * that `Service` just carries it out and holds the foreground-service lifecycle, mirroring the
 * split [PeripheralSyncService] already keeps from [mobile.racemaster.mule.MuleSyncEngine].
 */
class LocalServerRepository(
    context: Context,
    private val settingsRepository: SettingsRepository,
    raceRepository: RaceRepository,
    muleRepository: MuleRepository,
    progressRepository: ProgressRepository,
    announcedRaceRepository: AnnouncedRaceRepository,
    wifiWebAppStatusRepository: WifiWebAppStatusRepository,
    dataTransfers: DataTransferLog,
) {
    private val appContext = context.applicationContext
    private val server = LocalHttpServer(
        appContext, raceRepository, muleRepository, progressRepository, settingsRepository, announcedRaceRepository,
        wifiWebAppStatusRepository, dataTransfers,
    )
    private val nsdAdvertiser = NsdAdvertiser(appContext)
    private val connectivityManager = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    private val _pairingInfo = MutableStateFlow<PairingInfo?>(null)
    val pairingInfo: StateFlow<PairingInfo?> = _pairingInfo.asStateFlow()

    private var started = false

    /** True whenever this phone is connected to ANY WiFi network — not narrowed to "the dongle
     *  specifically," since there's no reliable way to tell a tethering dongle's own WiFi apart
     *  from an ordinary router from the capabilities alone, and an operator who's turned this
     *  feature on at all has presumably connected to whichever WiFi they mean to use it over. */
    val wifiConnected: Flow<Boolean> = callbackFlow {
        val manager = connectivityManager
        if (manager == null) {
            trySend(false)
            awaitClose {}
            return@callbackFlow
        }
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                trySend(true)
            }

            override fun onLost(network: Network) {
                trySend(hasAnyWifiNetwork())
            }
        }
        trySend(hasAnyWifiNetwork())
        manager.registerNetworkCallback(request, callback)
        awaitClose { manager.unregisterNetworkCallback(callback) }
    }.distinctUntilChanged()

    private fun hasAnyWifiNetwork(): Boolean {
        val manager = connectivityManager ?: return false
        return manager.allNetworks.any { network ->
            manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
    }

    /** What [LocalServerService] should drive [start]/[stop] off — see this class's own doc. */
    val shouldRun: Flow<Boolean> = combine(wifiConnected, settingsRepository.localServerOff) { wifi, off -> wifi && !off }
        .distinctUntilChanged()

    suspend fun start() {
        if (started) return
        started = true
        val token = settingsRepository.getOrCreateLocalPairingToken()
        server.start(token)
        val deviceName = settingsRepository.getOrCreateDeviceName()
        val confirmedName = nsdAdvertiser.advertise(deviceName, LOCAL_SERVER_PORT)
        _pairingInfo.value = PairingInfo(token, currentWifiIpAddress(), LOCAL_SERVER_PORT, confirmedName)
    }

    fun stop() {
        if (!started) return
        started = false
        nsdAdvertiser.unregister()
        server.stop()
        _pairingInfo.value = null
    }

    /** "Regenerate token" action on the setup screen — see [SettingsRepository.regenerateLocalPairingToken]'s
     *  own doc for why any laptop that had the old one saved now needs re-pairing (an accepted,
     *  deliberate consequence of an operator-initiated action, not something this tries to
     *  smooth over). */
    suspend fun regenerateToken() {
        val token = settingsRepository.regenerateLocalPairingToken()
        if (started) {
            server.stop()
            server.start(token)
        }
        _pairingInfo.value = _pairingInfo.value?.copy(token = token)
    }

    // Plain NetworkInterface scan rather than WifiManager.connectionInfo.ipAddress (deprecated,
    // and wrong on some dual-stack/VPN setups) — the first non-loopback IPv4 address is a
    // reasonable guess for "this phone's address on whatever network it's actually on," good
    // enough for display purposes since the operator can always fall back to checking the
    // dongle's own admin page if this doesn't match what the laptop sees.
    private fun currentWifiIpAddress(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces().asSequence()
            .flatMap { it.inetAddresses.asSequence() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { !it.isLoopbackAddress }
            ?.hostAddress
    }.getOrNull()
}
