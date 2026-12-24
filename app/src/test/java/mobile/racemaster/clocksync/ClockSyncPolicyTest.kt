package mobile.racemaster.clocksync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClockSyncPolicyTest {
    // An exchange sent at elapsed 10_000 and answered at 10_040 (rtt 40 ms) in which the server said 1_000_000: true time is
    // 1_000_000 at the midpoint, elapsed 10_020, good to +/-20 ms.
    private val sample = ClockSample(serverNowMs = 1_000_000, sentAtElapsedMs = 10_000, receivedAtElapsedMs = 10_040)

    @Test fun `a sample is true time at the midpoint, good to half the round trip`() {
        val a = ClockSyncPolicy.anchorFrom(sample)!!
        assertEquals(1_000_000, a.trueMs)
        assertEquals(10_020, a.elapsedMs)
        assertEquals(21, a.uncertaintyMs)
    }

    @Test fun `true time moves on with the monotonic clock`() {
        val a = ClockSyncPolicy.anchorFrom(sample)!!
        assertEquals(1_005_000, ClockSyncPolicy.trueAt(a, 15_020))
    }

    @Test fun `a negative or too slow round trip is unusable`() {
        assertNull(ClockSyncPolicy.anchorFrom(ClockSample(1, 500, 400)))
        val tooSlow = ClockSyncTuning.MAX_USABLE_RTT.inWholeMilliseconds + 1
        assertNull(ClockSyncPolicy.anchorFrom(ClockSample(1, 0, tooSlow)))
    }

    @Test fun `uncertainty grows with age at the assumed drift`() {
        val a = ClockAnchor(1_000_000, 0, 20)
        // 1 hour at 50 ppm is 180 ms
        assertEquals(20 + 180, ClockSyncPolicy.uncertaintyAt(a, 3_600_000))
        assertEquals(20, ClockSyncPolicy.uncertaintyAt(a, 0))
    }

    @Test fun `the first sample is adopted, a looser later one is not`() {
        val first = ClockSyncPolicy.adopt(null, sample, elapsedNowMs = 10_040)!!
        val loose = ClockSample(1_000_000 + 5_000 + 40, sentAtElapsedMs = 15_000, receivedAtElapsedMs = 15_800) // rtt 800
        assertEquals(first, ClockSyncPolicy.adopt(first, loose, elapsedNowMs = 15_800))
    }

    @Test fun `a tighter sample replaces an aged one, and a big disagreement means the new one wins`() {
        val aged = ClockAnchor(1_000_000, 0, 20)
        val now = 3_600_000L                                                  // aged is now +/-200 ms
        val tight = ClockSample(1_000_000 + now + 500, sentAtElapsedMs = now - 10, receivedAtElapsedMs = now + 10)
        val adopted = ClockSyncPolicy.adopt(aged, tight, now)!!
        // it disagrees by ~500 ms, more than 200 + 11, so the new measurement is believed outright
        assertEquals(1_000_000 + now + 500, adopted.trueMs)
        assertEquals(now, adopted.elapsedMs)
    }

    @Test fun `a sample that agrees within the step keeps the old value but refreshes the uncertainty`() {
        val aged = ClockAnchor(1_000_000, 0, 20)
        val now = 3_600_000L                                                  // aged is +/-200 ms
        val agreeing = ClockSample(1_000_000 + now + 30, sentAtElapsedMs = now - 10, receivedAtElapsedMs = now + 10)
        val adopted = ClockSyncPolicy.adopt(aged, agreeing, now)!!
        assertEquals(1_000_000 + now, adopted.trueMs)                        // unchanged: no 30 ms wobble
        assertTrue(adopted.uncertaintyMs < 200)                              // but far better than the aged +/-200
        assertTrue(adopted.uncertaintyMs >= 30)                              // and honest about the 30 ms disagreement
    }

    @Test fun `an unusable sample leaves what is held alone`() {
        val held = ClockAnchor(1, 2, 3)
        assertEquals(held, ClockSyncPolicy.adopt(held, ClockSample(1, 500, 400), 600))
        assertNull(ClockSyncPolicy.adopt(null, ClockSample(1, 500, 400), 600))
    }

    @Test fun `status is unsynced, synced, then stale as the sample ages`() {
        assertEquals(ClockStatus.Unsynced, ClockSyncPolicy.status(null, 0, 0))
        val a = ClockAnchor(1_000_000, 0, 20)
        val fresh = ClockSyncPolicy.status(a, 60_000, wallNowMs = 1_059_000) as ClockStatus.Synced
        assertEquals(1_000, fresh.offsetMs)                                   // true 1_060_000 vs phone 1_059_000: phone is 1 s behind
        assertEquals(60_000, fresh.ageMs)
        // 400 ms allowed, 20 ms at the sample, so the limit is 380 ms / 50 ppm = 7_600 s
        assertTrue(ClockSyncPolicy.status(a, 7_000_000, 0) is ClockStatus.Synced)
        assertTrue(ClockSyncPolicy.status(a, 7_700_000, 0) is ClockStatus.Stale)
    }

    @Test fun `the wording never claims sync when there is none`() {
        assertTrue(ClockSyncPolicy.describe(ClockStatus.Unsynced).contains("not synced"))
        assertTrue(ClockSyncPolicy.describe(ClockStatus.Stale(0, 500, 3_600_000)).contains("out of date"))
        assertEquals("Clock synced to the server, +/-40 ms (2 min ago)", ClockSyncPolicy.describe(ClockStatus.Synced(0, 40, 120_000)))
    }
}
