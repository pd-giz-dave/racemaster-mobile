package mobile.racemaster.data.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanSessionTrackerTest {
    @Test
    fun `first start is a new session, a repeat of it is not`() {
        val tracker = ScanSessionTracker()
        assertTrue(tracker.begin(1))
        assertFalse(tracker.begin(1))
    }

    @Test
    fun `a start for a different session replaces the current one`() {
        val tracker = ScanSessionTracker()
        tracker.begin(1)
        assertTrue(tracker.begin(2))
    }

    @Test
    fun `stopping the live session stops the scan`() {
        val tracker = ScanSessionTracker()
        tracker.begin(1)
        assertTrue(tracker.end(1))
    }

    @Test
    fun `a stop left over from an older session does not kill the newer scan`() {
        val tracker = ScanSessionTracker()
        tracker.begin(1)
        tracker.begin(2)
        assertFalse(tracker.end(1))
        assertTrue(tracker.end(2))
    }

    @Test
    fun `a second stop for the same session is ignored`() {
        val tracker = ScanSessionTracker()
        tracker.begin(1)
        assertTrue(tracker.end(1))
        assertFalse(tracker.end(1))
    }
}

class PartnerScanRecoveryTest {
    private val t0 = 1_000_000L

    @Test
    fun `no restart while the partner was seen recently`() {
        val recovery = PartnerScanRecovery()
        assertFalse(recovery.shouldRestart(t0 + 5_000, partnerLastSeenAtMillis = t0, expectingPartner = true))
    }

    @Test
    fun `restarts once the partner has been unseen long enough`() {
        val recovery = PartnerScanRecovery()
        assertTrue(recovery.shouldRestart(t0 + 8_000, partnerLastSeenAtMillis = t0, expectingPartner = true))
    }

    @Test
    fun `never restarts for a phone that was never paired`() {
        val recovery = PartnerScanRecovery()
        assertFalse(recovery.shouldRestart(t0 + 60_000, partnerLastSeenAtMillis = null, expectingPartner = true))
    }

    @Test
    fun `never restarts when no mode screen is looking for a partner`() {
        val recovery = PartnerScanRecovery()
        assertFalse(recovery.shouldRestart(t0 + 60_000, partnerLastSeenAtMillis = t0, expectingPartner = false))
    }

    @Test
    fun `waits out the cooldown between restarts`() {
        val recovery = PartnerScanRecovery()
        assertTrue(recovery.shouldRestart(t0 + 10_000, t0, true))
        assertFalse(recovery.shouldRestart(t0 + 30_000, t0, true))
        assertFalse(recovery.shouldRestart(t0 + 69_000, t0, true))
        assertTrue(recovery.shouldRestart(t0 + 70_000, t0, true))
    }

    @Test
    fun `stops after the per-absence cap so a real walk-away does not restart forever`() {
        val recovery = PartnerScanRecovery()
        var restarts = 0
        var now = t0 + 10_000
        repeat(20) {
            if (recovery.shouldRestart(now, t0, true)) restarts++
            now += 60_000
        }
        assertEquals(3, restarts)
    }

    @Test
    fun `seeing the partner again ends the absence and re-arms the cap`() {
        val recovery = PartnerScanRecovery()
        var now = t0 + 10_000
        repeat(3) {
            assertTrue(recovery.shouldRestart(now, t0, true))
            now += 60_000
        }
        assertFalse(recovery.shouldRestart(now, t0, true))
        // The partner is sighted again, then goes quiet once more.
        val seenAgain = now + 1_000
        assertFalse(recovery.shouldRestart(seenAgain + 2_000, seenAgain, true))
        assertTrue(recovery.shouldRestart(seenAgain + 70_000, seenAgain, true))
    }
}

class ScanHealthCounterTest {
    @Test
    fun `summary counts results, RaceMaster results and distinct addresses`() {
        val counter = ScanHealthCounter()
        counter.record(1_000, "A", isRaceMaster = false)
        counter.record(2_000, "A", isRaceMaster = false)
        counter.record(3_000, "B", isRaceMaster = true)
        assertEquals(
            "results=3 raceMaster=1 addresses=2 lastResultAgo=7s lastRaceMasterAgo=7s",
            counter.summarizeAndReset(10_000),
        )
    }

    @Test
    fun `interval counts reset but the last-seen ages keep running so a long silence stays visible`() {
        val counter = ScanHealthCounter()
        counter.record(1_000, "A", isRaceMaster = true)
        counter.summarizeAndReset(2_000)
        assertEquals(
            "results=0 raceMaster=0 addresses=0 lastResultAgo=39s lastRaceMasterAgo=39s",
            counter.summarizeAndReset(40_000),
        )
    }

    @Test
    fun `nothing seen yet reads as never`() {
        assertEquals(
            "results=0 raceMaster=0 addresses=0 lastResultAgo=never lastRaceMasterAgo=never",
            ScanHealthCounter().summarizeAndReset(5_000),
        )
    }
}
