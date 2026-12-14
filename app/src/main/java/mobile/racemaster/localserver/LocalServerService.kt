package mobile.racemaster.localserver

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import mobile.racemaster.MainActivity
import mobile.racemaster.RacemasterApplication

private const val TAG = "LocalServerService"
private const val CHANNEL_ID = "local_server"
private const val NOTIFICATION_ID = 2

/**
 * Foreground `Service` for [LocalServerRepository] — see TODO.md's "Mule mode tweak" plan.
 * Deliberately a SIBLING of [mobile.racemaster.mule.PeripheralSyncService], not folded
 * into it: that service's own start trigger is "Bluetooth permissions granted, basically
 * always-on"; this one's is "connected to WiFi at all," a materially different condition, and
 * keeping this unproven, new (Ktor-server/NSD) code in its own service means a bug here can't
 * take down the already-hardened BLE sync path.
 *
 * Unlike [PeripheralSyncService], this service itself stays running continuously once started
 * (no separate restart trigger exists for "WiFi just reconnected") and instead starts/stops
 * [LocalServerRepository]'s own embedded HTTP server and NSD advertising internally, following
 * [LocalServerRepository.shouldRun] — see that property's own doc.
 */
class LocalServerService : Service() {
    private val container by lazy { (application as RacemasterApplication).container }
    private val serviceJob = SupervisorJob()
    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e(TAG, "Uncaught exception in LocalServerService — swallowed to avoid crashing the app", throwable)
    }
    private val serviceScope = CoroutineScope(serviceJob + Dispatchers.IO + exceptionHandler)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundWithNotification()
        // Setup after promotion, queued behind whatever is already waiting — see PeripheralSyncService.onCreate's note.
        Handler(Looper.getMainLooper()).post {
            if (destroyed) return@post
            container.localServerRepository.shouldRun
                .distinctUntilChanged()
                .onEach { shouldRun -> if (shouldRun) container.localServerRepository.start() else container.localServerRepository.stop() }
                .launchIn(serviceScope)
        }
    }

    @Volatile
    private var destroyed = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        stopSelf()
    }

    override fun onDestroy() {
        destroyed = true
        container.localServerRepository.stop()
        serviceJob.cancel()
        super.onDestroy()
    }

    private fun startForegroundWithNotification() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Local WiFi connection", NotificationManager.IMPORTANCE_MIN),
            )
        }
        val openAppIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("RaceMaster local server")
            .setContentText("Ready for the web app to connect over WiFi")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .build()
    }

    companion object {
        /** No dangerous runtime permission gates this (unlike [PeripheralSyncService] — no
         *  Bluetooth involved), but a background-process restart can still hit the same
         *  Android 12+ `ForegroundServiceStartNotAllowedException` with no foreground Activity
         *  available — see [PeripheralSyncService.startIfPermitted]'s own doc for the field
         *  report this same best-effort handling exists for. */
        fun startIfPermitted(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, LocalServerService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't start LocalServerService (no foreground context available)", e)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, LocalServerService::class.java))
        }
    }
}
