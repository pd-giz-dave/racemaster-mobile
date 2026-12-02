package mobile.racemaster.data.localserver

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "NsdAdvertiser"

// _tcp (not _udp): the thing being advertised is this phone's own HTTP server, a TCP service.
private const val SERVICE_TYPE = "_racemaster._tcp"

/**
 * Wraps [NsdManager] so the web app can try `http://<name>.local:<port>` before falling back to
 * a typed IP:port (see TODO.md's "an auto way to detect the phone... would be nice, if not it
 * can show its address" — the manual fallback is what [LocalServerRepository] always shows
 * alongside this, since mDNS resolution from a laptop browser is not reliable enough on its own,
 * see this feature's own plan doc's risk list).
 *
 * Holds a [WifiManager.MulticastLock] for the duration of advertising — mDNS is multicast, and
 * several OEM WiFi stacks otherwise silently drop outgoing multicast packets from an app that
 * hasn't asked for one.
 */
class NsdAdvertiser(context: Context) {
    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val multicastLock: WifiManager.MulticastLock? =
        (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
            ?.createMulticastLock("racemaster-local-server")
            ?.apply { setReferenceCounted(true) }

    private var registrationListener: NsdManager.RegistrationListener? = null

    /** Registers [requestedName] on [SERVICE_TYPE]/[port]; returns the name Android actually
     *  confirmed, which may differ from [requestedName] if it collided with another device
     *  already advertising the same name on this network (Android auto-renames rather than
     *  failing) — callers must use the returned value, never assume the requested one stuck. */
    suspend fun advertise(requestedName: String, port: Int): String? {
        val manager = nsdManager ?: return null
        unregister()
        multicastLock?.runCatching { acquire() }
        val confirmedName = CompletableDeferred<String?>()
        val serviceInfo = NsdServiceInfo().apply {
            serviceName = requestedName
            serviceType = SERVICE_TYPE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                this.port = port
            } else {
                @Suppress("DEPRECATION")
                setPort(port)
            }
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                confirmedName.complete(info.serviceName)
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "NSD registration failed for ${info.serviceName}: $errorCode")
                confirmedName.complete(null)
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) {}
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
        }
        registrationListener = listener
        try {
            manager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't start NSD registration", e)
            return null
        }
        // registerService never times out on its own if the NSD daemon is wedged (a real,
        // confirmed quirk on some OEM stacks) — a bounded wait keeps this from hanging the
        // caller forever; a null result just means "no mDNS name this time," not an error the
        // caller needs to react to (manual IP:port stays the required fallback regardless).
        return withTimeoutOrNull(5_000) { confirmedName.await() }
    }

    fun unregister() {
        registrationListener?.let { listener ->
            runCatching { nsdManager?.unregisterService(listener) }
        }
        registrationListener = null
        multicastLock?.runCatching { if (isHeld) release() }
    }
}
