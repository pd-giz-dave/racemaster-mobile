package mobile.racemaster.bibsmode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StartBeaconPolicyTest {
    @Test
    fun onlyTheBeaconsTimingMethodUsesBeacons() {
        assertTrue(usesBeaconTiming("Beacons"))
        assertTrue(usesBeaconTiming("beacons"))
        assertFalse(usesBeaconTiming("Stopwatch"))
        assertFalse(usesBeaconTiming("Dibbers"))
        assertFalse(usesBeaconTiming(""))
        assertFalse(usesBeaconTiming(null))
    }

    private val beaconByBib = mapOf(805 to 23, 806 to 24)

    @Test
    fun aBibWhoseBeaconIsInRangeMayStart() {
        assertEquals(StartCheck.Present, checkStart(805, beaconByBib, listOf(NearbyBeacon(23, 0.4), NearbyBeacon(99, 1.0))))
    }

    @Test
    fun aBibWhoseBeaconIsNotInRangeIsRefusedNamingTheBeacon() {
        assertEquals(StartCheck.Absent(23), checkStart(805, beaconByBib, listOf(NearbyBeacon(24, 0.4))))
        assertEquals(StartCheck.Absent(23), checkStart(805, beaconByBib, emptyList()))
    }

    @Test
    fun aBibWithNoBeaconIssuedIsRefused() {
        assertEquals(StartCheck.NoBeaconIssued, checkStart(900, beaconByBib, listOf(NearbyBeacon(23, 0.4))))
    }

    @Test
    fun nearbyUnstartedListsNearestFirstAndSkipsStartedUnpairedAndUnknown() {
        val nearby = listOf(NearbyBeacon(24, 2.0), NearbyBeacon(23, 0.5), NearbyBeacon(25, 1.0), NearbyBeacon(77, 0.1))
        val bibByBeacon = mapOf(23 to 805, 24 to 806, 25 to 807)
        val result = nearbyUnstarted(nearby, bibByBeacon, startedBibs = setOf(807))
        assertEquals(listOf(805 to 0.5, 806 to 2.0), result.map { it.bibNumber to it.distanceMeters })
    }

    @Test
    fun trackerIgnoresTheSweepBeacon() {
        val tracker = StartBeaconTracker(15_000)
        tracker.heard(0, -59, -59, 1_000)
        tracker.heard(23, -59, -59, 1_000)
        assertEquals(listOf(23), tracker.snapshot(1_500, 3.0).map { it.beaconNumber })
    }

    @Test
    fun trackerDropsABeaconAfterTheStaleWindow() {
        val tracker = StartBeaconTracker(15_000)
        tracker.heard(23, -59, -59, 1_000)
        assertEquals(1, tracker.snapshot(16_000, 3.0).size)
        assertEquals(0, tracker.snapshot(16_001, 3.0).size)
    }

    @Test
    fun trackerLeavesOutABeaconBeyondTheRangeLimit() {
        val tracker = StartBeaconTracker(15_000)
        tracker.heard(23, -59, -59, 1_000)
        tracker.heard(24, -59, -95, 1_000)
        assertEquals(listOf(23), tracker.snapshot(1_100, 3.0).map { it.beaconNumber })
    }

    @Test
    fun trackerSortsNearestFirst() {
        val tracker = StartBeaconTracker(15_000)
        tracker.heard(24, -59, -75, 1_000)
        tracker.heard(23, -59, -62, 1_000)
        assertEquals(listOf(23, 24), tracker.snapshot(1_100, 50.0).map { it.beaconNumber })
    }
}
