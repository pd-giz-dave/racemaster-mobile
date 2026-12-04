package mobile.racemaster.util

import android.app.ActivityManager
import android.content.Context
import android.os.Process

/** `Application.onCreate()` runs once per OS process this app occupies, not once per app launch
 *  — every process (the main one, and [mobile.racemaster.data.ble.BleHardwareService]'s own
 *  `:ble` process) gets its own [android.app.Application] instance and calls this. Confirmed live
 *  as a real bug during the BLE-subprocess work: without this check, the `:ble` process was also
 *  constructing the full `AppContainer` (Room, DataStore, every repository) and starting
 *  `PeripheralSyncService`/`LocalServerService`/TTS inside itself — exactly the business-logic
 *  access that subprocess is supposed to never have. [Application.getProcessName] would be the
 *  obvious fix but isn't available below API 28, and this app's `minSdk` is 26, so this reads it
 *  off the app's own [ActivityManager.RunningAppProcessInfo] list instead, which works everywhere
 *  — no permission beyond the app's own process visibility is needed for that call. */
fun Context.currentProcessName(): String? {
    val pid = Process.myPid()
    val activityManager = getSystemService(ActivityManager::class.java) ?: return null
    return activityManager.runningAppProcesses?.firstOrNull { it.pid == pid }?.processName
}

/** True in the main (default) process, false in any other process this app's own components
 *  declare via `android:process` (currently just [mobile.racemaster.data.ble.BleHardwareService]'s
 *  `:ble`). The main process's name is always exactly the app's `packageName`, with no suffix. */
fun Context.isMainProcess(): Boolean = currentProcessName() == packageName
