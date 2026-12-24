package mobile.racemaster.clocksync

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Every timestamp must come from [AppClock], or phones disagree about the time of day (see its doc). This fails the build if
 *  someone reads the phone's own clock directly in the main source set. */
class AppClockUsageTest {
    // The :ble process (BleHardwareService) has no synced clock and uses the raw one for its own internal timers only; AppClock
    // itself is where the raw clock is read.
    private val allowed = setOf("clocksync/AppClock.kt", "ble/BleHardwareService.kt", "ble/ConnectLease.kt")

    @Test fun `no main source reads the system wall clock directly`() {
        val root = File("src/main/java/mobile/racemaster")
        assertTrue("run from the app module: ${root.absolutePath}", root.isDirectory)
        val offenders = root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { it.relativeTo(root).invariantSeparatorsPath !in allowed }
            .filter { f -> f.readLines().any { l -> (l.contains("System.currentTimeMillis") || l.contains("System::currentTimeMillis")) && !l.trimStart().startsWith("//") && !l.trimStart().startsWith("*") } }
            .map { it.relativeTo(root).invariantSeparatorsPath }
            .toList()
        assertTrue("use AppClock.nowMillis() instead of System.currentTimeMillis() in: $offenders", offenders.isEmpty())
    }
}
