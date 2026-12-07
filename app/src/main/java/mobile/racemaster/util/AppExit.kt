package mobile.racemaster.util

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.os.Process
import mobile.racemaster.data.localserver.LocalServerService
import mobile.racemaster.data.mule.PeripheralSyncService

/** Exits the whole app: stops every service it runs, closes the screen, then ends the process.
 *
 *  `Activity.finish()` alone leaves the app's process, and everything in it, alive in the
 *  background. The two services are stopped explicitly first (see [PeripheralSyncService.stop]'s
 *  own doc for why `finish()` doesn't do it), but that still leaves [BleHardwareService] — the
 *  separate `:ble` process hosting the scan, GATT server and advertiser — bound to the surviving
 *  main process, with its own foreground notification still showing. Ending the main process
 *  drops that binding, so Android destroys the `:ble` service too, and the next launch is a cold
 *  start rather than a reuse of a half-shut-down process.
 *
 *  The kill is posted a moment after the stops so their teardown commands (notably "stop
 *  advertising", a oneway call into the `:ble` process) are already on their way before the
 *  process goes. */
fun Activity.exitApp() {
    PeripheralSyncService.stop(this)
    LocalServerService.stop(this)
    finishAndRemoveTask()
    Handler(Looper.getMainLooper()).postDelayed({ Process.killProcess(Process.myPid()) }, EXIT_KILL_DELAY_MILLIS)
}

private const val EXIT_KILL_DELAY_MILLIS = 300L
