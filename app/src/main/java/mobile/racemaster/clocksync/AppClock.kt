package mobile.racemaster.clocksync

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import java.io.File

/**
 * The app's one clock. Every timestamp the app records or compares is read from [nowMillis], never from
 * `System.currentTimeMillis()` directly (a unit test enforces that), so all phones agree on the time of day to within the
 * accuracy of their last sync with the server, whatever their own clocks say. See README.md for why this is needed.
 *
 * How it works: the clock is an anchor (true time at a monotonic instant, see [ClockAnchor]) plus the monotonic time since,
 * so Android stepping the system clock later cannot disturb it. Until the first sample arrives it returns the phone's own
 * clock and [status] says so. The anchor survives an app restart (a software update restarts the app) in a small file,
 * together with the boot count: after a reboot the monotonic clock starts again and the anchor means nothing, so it is dropped.
 *
 * A single process-wide object because roughly 150 call sites read it. Only the main process is synced: the `:ble` process
 * (BleHardwareService) has no anchor and uses the raw clock for its own internal timers only; everything it reports is stamped
 * in the main process when it arrives.
 */
object AppClock {
    @Volatile private var anchor: ClockAnchor? = null
    @Volatile private var store: ClockAnchorStore? = null

    // Replaceable for tests only: the defaults are the real clocks. (The monotonic clock is not read at all while there is no
    // anchor, so code that merely calls nowMillis() under a plain JVM unit test never reaches Android's SystemClock.)
    internal var elapsedSource: () -> Long = { SystemClock.elapsedRealtime() }
    internal var wallSource: () -> Long = { System.currentTimeMillis() }

    /** The monotonic clock the anchor is kept on (`SystemClock.elapsedRealtime()`: since boot, counts deep sleep, unaffected by the
     *  system clock). Everything that takes a [ClockSample] instant reads it here so they share one timeline. */
    fun monotonicMillis(): Long = elapsedSource()

    /** Corrected time of day, ms since the epoch. */
    fun nowMillis(): Long {
        val a = anchor ?: return wallSource()
        return ClockSyncPolicy.trueAt(a, elapsedSource())
    }

    fun status(): ClockStatus = ClockSyncPolicy.status(anchor, if (anchor == null) 0L else elapsedSource(), wallSource())

    /** Offers one ping's measurement. Keeps the better of it and what is held (see [ClockSyncPolicy.adopt]). */
    fun offer(sample: ClockSample) {
        val updated = synchronized(this) {
            val next = ClockSyncPolicy.adopt(anchor, sample, elapsedSource())
            if (next == anchor) null else next.also { anchor = it }
        } ?: return
        store?.save(updated)
    }

    /** Called once at startup in the main process: loads the saved anchor, if it is from this boot. */
    fun init(context: Context) {
        val s = ClockAnchorStore(File(context.filesDir, FILE_NAME)) { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1) }
        store = s
        anchor = s.load()
    }

    internal fun resetForTest(elapsed: () -> Long, wall: () -> Long) {
        anchor = null; store = null; elapsedSource = elapsed; wallSource = wall
    }

    private const val FILE_NAME = "clock_anchor.txt"
}

/** The anchor on disk: one line `bootCount trueMs elapsedMs uncertaintyMs`. Dropped on load when the boot count differs
 *  (the phone rebooted, so the monotonic clock restarted) or the line is unreadable; -1 (unknown boot count) is never trusted. */
internal class ClockAnchorStore(private val file: File, private val bootCount: () -> Int) {
    fun save(anchor: ClockAnchor) {
        runCatching { file.writeText("${bootCount()} ${anchor.trueMs} ${anchor.elapsedMs} ${anchor.uncertaintyMs}\n") }
    }

    fun load(): ClockAnchor? = runCatching {
        val parts = file.readText().trim().split(' ')
        val boot = parts[0].toInt()
        if (boot < 0 || boot != bootCount()) null else ClockAnchor(parts[1].toLong(), parts[2].toLong(), parts[3].toLong())
    }.getOrNull()
}
