package mobile.racemaster.util

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.os.Process
import mobile.racemaster.clocksync.AppClock

/** Schedules this app's own launch Activity to fire a moment after the process dies, then kills
 *  the process outright — the standard Android self-restart pattern, and a deliberate mirror of
 *  the one remedy confirmed in the field to actually clear a wedged BLE radio (force-stop +
 *  relaunch, not a graceful shutdown — see [mobile.racemaster.mule.PeripheralSyncService]'s
 *  own `startBleWedgeWatchdogLoop` doc). A graceful stop isn't attempted first: the whole premise
 *  is that the radio may be wedged below anything a normal service teardown could reach anyway,
 *  and risking a hang on that same wedged stack would defeat the point. */
fun Context.restartApp() {
    val launchIntent = packageManager.getLaunchIntentForPackage(packageName) ?: return
    val pendingIntent = PendingIntent.getActivity(
        this,
        0,
        launchIntent,
        PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
    getSystemService(AlarmManager::class.java).set(AlarmManager.RTC, AppClock.nowMillis() + RESTART_DELAY_MILLIS, pendingIntent)
    Process.killProcess(Process.myPid())
}

private const val RESTART_DELAY_MILLIS = 500L
