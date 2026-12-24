package mobile.racemaster.clocksync

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AppClockTest {
    private var elapsed = 5_000L
    private var wall = 1_700_000_000_000L

    @Before fun setUp() = AppClock.resetForTest({ elapsed }, { wall })
    @After fun tearDown() = AppClock.resetForTest({ 0L }, { System.currentTimeMillis() })

    @Test fun `before any sample it is the phone's own clock and says so`() {
        assertEquals(wall, AppClock.nowMillis())
        assertEquals(ClockStatus.Unsynced, AppClock.status())
    }

    @Test fun `after a sample it follows the server, not the phone clock`() {
        // the phone thinks it is 2.7 s ahead of the server; the exchange took 20 ms and the reply has just arrived
        val serverNow = wall - 2_700
        val sentAt = elapsed
        elapsed += 20
        wall += 20
        AppClock.offer(ClockSample(serverNow, sentAtElapsedMs = sentAt, receivedAtElapsedMs = elapsed))
        assertEquals(serverNow + 10, AppClock.nowMillis())          // server time at the midpoint, 10 ms ago
        val s = AppClock.status() as ClockStatus.Synced
        assertEquals(AppClock.nowMillis() - wall, s.offsetMs)
        assertTrue(s.offsetMs < -2_600 && s.offsetMs > -2_800)
    }

    @Test fun `the system clock being stepped does not move it`() {
        elapsed += 10
        AppClock.offer(ClockSample(wall, elapsed - 10, elapsed))
        val before = AppClock.nowMillis()
        wall += 4_000                       // Android steps its clock forward 4 s
        assertEquals(before, AppClock.nowMillis())
        elapsed += 1_000
        assertEquals(before + 1_000, AppClock.nowMillis())
    }

    @Test fun `the anchor survives a restart of the same boot, and not a reboot`() {
        val dir = Files.createTempDirectory("clock").toFile()
        try {
            val file = File(dir, "a.txt")
            val anchor = ClockAnchor(1_000_000, 50_000, 25)
            ClockAnchorStore(file) { 7 }.save(anchor)
            assertEquals(anchor, ClockAnchorStore(file) { 7 }.load())
            assertNull(ClockAnchorStore(file) { 8 }.load())          // boot count changed: rebooted
            file.writeText("garbage")
            assertNull(ClockAnchorStore(file) { 7 }.load())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun `an unknown boot count is never trusted`() {
        val dir = Files.createTempDirectory("clock").toFile()
        try {
            val file = File(dir, "a.txt")
            ClockAnchorStore(file) { -1 }.save(ClockAnchor(1, 2, 3))
            assertNull(ClockAnchorStore(file) { -1 }.load())
        } finally {
            dir.deleteRecursively()
        }
    }
}
