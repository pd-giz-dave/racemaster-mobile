package mobile.racemaster.ble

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

class ScanModeDemandTest {
    @Test
    fun `nobody wanting it leaves the scan balanced`() {
        assertFalse(ScanModeDemand().lowLatency)
    }

    @Test
    fun `full duty while any owner wants it, balanced once the last stops`() {
        val demand = ScanModeDemand()
        assertTrue(demand.set("peer-sync", true))
        assertTrue(demand.set("close-mode", true))
        // One owner letting go must not drop the mode while another still wants it.
        assertTrue(demand.set("peer-sync", false))
        assertFalse(demand.set("close-mode", false))
        assertFalse(demand.lowLatency)
    }

    @Test
    fun `asking twice, or releasing what was never asked for, changes nothing`() {
        val demand = ScanModeDemand()
        assertTrue(demand.set("a", true))
        assertTrue(demand.set("a", true))
        assertTrue(demand.set("b", false))
        assertFalse(demand.set("a", false))
    }
}

class ScanRestartPolicyTest {
    private val policy = ScanRestartPolicy(maxAgeMillis = 600_000, maxSilenceMillis = 30_000)
    private val start = 1_000_000L

    @Test
    fun `a young scan that keeps hearing things is left alone`() {
        assertEquals(null, policy.reasonToRestart(start, start + 59_000, start + 60_000))
    }

    @Test
    fun `a scan that reaches the maximum age is replaced, even though it is still hearing things`() {
        // The failure this exists for: the downgraded scan kept delivering the beacons, so it never
        // looked dead — only its age gave it away.
        assertEquals(ScanRestartReason.TOO_OLD, policy.reasonToRestart(start, start + 599_900, start + 600_000))
        assertEquals(null, policy.reasonToRestart(start, start + 599_000, start + 599_900))
    }

    @Test
    fun `a scan that has heard nothing for too long is restarted`() {
        assertEquals(ScanRestartReason.SILENT, policy.reasonToRestart(start, start, start + 30_000))
        assertEquals(null, policy.reasonToRestart(start, start, start + 29_000))
    }

    @Test
    fun `old and silent at once counts as old, the planned replacement`() {
        assertEquals(ScanRestartReason.TOO_OLD, policy.reasonToRestart(start, start, start + 700_000))
    }
}

class ScanHealthCounterTest {
    @Test
    fun `summary counts results, RaceMaster results and distinct addresses`() {
        val counter = ScanHealthCounter()
        counter.record(1_000, "A", isRaceMaster = false)
        counter.record(2_000, "A", isRaceMaster = false)
        counter.record(3_000, "B", isRaceMaster = true)
        counter.recordRaw(50)
        counter.recordRaw(7)
        assertEquals(
            "results=3 raw=57 raceMaster=1 addresses=2 lastResultAgo=7s lastRaceMasterAgo=7s",
            counter.summarizeAndReset(10_000),
        )
    }

    @Test
    fun `interval counts reset but the last-seen ages keep running so a long silence stays visible`() {
        val counter = ScanHealthCounter()
        counter.record(1_000, "A", isRaceMaster = true)
        counter.summarizeAndReset(2_000)
        assertEquals(
            "results=0 raw=0 raceMaster=0 addresses=0 lastResultAgo=39s lastRaceMasterAgo=39s",
            counter.summarizeAndReset(40_000),
        )
    }

    @Test
    fun `nothing seen yet reads as never`() {
        assertEquals(
            "results=0 raw=0 raceMaster=0 addresses=0 lastResultAgo=never lastRaceMasterAgo=never",
            ScanHealthCounter().summarizeAndReset(5_000),
        )
    }
}

class ScanStallTrackerTest {
    private val t0 = 1_000_000L

    /** [perSecond] results a second for [seconds] seconds starting at [from]; returns the end time. */
    private fun ScanStallTracker.stream(from: Long, seconds: Int, perSecond: Int = 40): Long {
        var t = from
        repeat(seconds * perSecond) {
            resultReceived(t)
            t += 1_000L / perSecond
        }
        return t
    }

    @Test
    fun `steady results are never a stall`() {
        val tracker = ScanStallTracker()
        val end = tracker.stream(t0, 10)
        assertFalse(tracker.stallStarted(end + 500))
    }

    @Test
    fun `an abrupt silence after a dense stream starts a stall, reported once`() {
        val tracker = ScanStallTracker()
        val end = tracker.stream(t0, 10)
        assertFalse(tracker.stallStarted(end + 2_000))
        assertTrue(tracker.stallStarted(end + 4_000))
        assertFalse(tracker.stallStarted(end + 5_000))
        assertFalse(tracker.stallStarted(end + 11_000))
    }

    @Test
    fun `the silence is reported when results resume, flagged as following a dense stream`() {
        val tracker = ScanStallTracker()
        val end = tracker.stream(t0, 10)
        tracker.stallStarted(end + 4_000)
        val stall = tracker.resultReceived(end + 12_000)
        assertEquals(true, stall?.denseBefore)
        assertEquals(12_025L, stall?.silentMillis)
    }

    @Test
    fun `a second stall is reported again after results resume`() {
        val tracker = ScanStallTracker()
        var end = tracker.stream(t0, 10)
        assertTrue(tracker.stallStarted(end + 4_000))
        end = tracker.stream(end + 12_000, 10)
        assertTrue(tracker.stallStarted(end + 4_000))
    }

    @Test
    fun `a stream that fades out over time is not a stall, so a phone walking away is still asked`() {
        val tracker = ScanStallTracker()
        // A handful of results a second as the phone leaves range: never dense.
        var t = t0
        repeat(40) { tracker.resultReceived(t); t += 1_000 }
        assertFalse(tracker.stallStarted(t + 5_000))
        assertEquals(false, tracker.resultReceived(t + 20_000)?.denseBefore)
    }

    @Test
    fun `a phone in an empty field that never had a dense stream is not a stall`() {
        val tracker = ScanStallTracker()
        tracker.resultReceived(t0)
        assertFalse(tracker.stallStarted(t0 + 60_000))
    }

    @Test
    fun `a stream that fades to sparse just before it stops is not a stall`() {
        val tracker = ScanStallTracker()
        var t = tracker.stream(t0, 10)
        // Out of range: the last several seconds are a trickle, not a dense stream.
        repeat(8) { tracker.resultReceived(t); t += 1_000 }
        assertFalse(tracker.stallStarted(t + 10_000))
    }

    @Test
    fun `a short pause is not a stall`() {
        val tracker = ScanStallTracker()
        val end = tracker.stream(t0, 10)
        assertFalse(tracker.stallStarted(end + 2_500))
        assertEquals(null, tracker.resultReceived(end + 2_500))
    }

    @Test
    fun `no results ever is not a stall`() {
        assertFalse(ScanStallTracker().stallStarted(t0))
    }
}

class ScanStallHoldTest {
    private val t0 = 1_000_000L

    @Test
    fun `nothing reported is not suspected`() {
        val hold = ScanStallHold()
        assertFalse(hold.suspected(t0))
        assertEquals(null, hold.lastStallEndedAtMillis())
    }

    @Test
    fun `suspected from the stall starting until it ends, then for the settle period`() {
        val hold = ScanStallHold()
        hold.stallStarted(t0)
        assertTrue(hold.suspected(t0 + 10_000))
        hold.silenceEnded(t0 + 12_000, denseBefore = true)
        assertTrue(hold.suspected(t0 + 13_000))
        assertFalse(hold.suspected(t0 + 15_100))
        assertEquals(t0 + 12_000, hold.lastStallEndedAtMillis())
    }

    @Test
    fun `a silence that did not follow a dense stream leaves no stall end`() {
        val hold = ScanStallHold()
        hold.silenceEnded(t0, denseBefore = false)
        assertFalse(hold.suspected(t0))
        assertEquals(null, hold.lastStallEndedAtMillis())
    }

    @Test
    fun `a stall that never reports its end stops counting after the cap`() {
        val hold = ScanStallHold()
        hold.stallStarted(t0)
        assertTrue(hold.suspected(t0 + 59_000))
        assertFalse(hold.suspected(t0 + 61_000))
    }

    @Test
    fun `the BLE process dying clears a stall it had reported`() {
        val hold = ScanStallHold()
        hold.stallStarted(t0)
        hold.reset()
        assertFalse(hold.suspected(t0 + 1_000))
    }
}

class ScanForwardFilterTest {
    private val none = emptyList<java.util.UUID>()

    @Test
    fun `our beacons are forwarded, by name`() {
        assertTrue(ScanForwardFilter.isOurs("RM.027-59", none))
        assertTrue(ScanForwardFilter.isOurs("RM.1001+4", none))
    }

    @Test
    fun `phones running the Mule service or the Mule Mode marker are forwarded`() {
        assertTrue(ScanForwardFilter.isOurs(null, listOf(mobile.racemaster.mule.MuleGattProfile.SERVICE_UUID)))
        assertTrue(ScanForwardFilter.isOurs(null, listOf(mobile.racemaster.mule.MuleGattProfile.MULE_MODE_MARKER_SERVICE_UUID)))
    }

    @Test
    fun `a foreign beacon with no name or no race name is dropped`() {
        assertFalse(ScanForwardFilter.isOurs(null, none))
        assertFalse(ScanForwardFilter.isOurs("", none))
        assertFalse(ScanForwardFilter.isOurs("Fitbit Charge 5", none))
        assertFalse(ScanForwardFilter.isOurs("DX-CP27", none))
        assertFalse(ScanForwardFilter.isOurs("RM.27-59", none))
    }

    @Test
    fun `an unrelated service does not get through`() {
        assertFalse(ScanForwardFilter.isOurs(null, listOf(java.util.UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb"))))
    }

    @Test
    fun `the native filters cover every phone this rule forwards`() {
        // Android drops a result the native filter does not match before isOurs sees it. Every phone advertises SERVICE_UUID
        // (the marker UUID only ever rides beside it), so that one filter is enough for phones.
        assertEquals(listOf(mobile.racemaster.mule.MuleGattProfile.SERVICE_UUID), ScanForwardFilter.NATIVE_SERVICE_UUIDS)
        assertTrue(ScanForwardFilter.NATIVE_SERVICE_UUIDS.all { ScanForwardFilter.isOurs(null, listOf(it)) })
    }

    @Test
    fun `beacons are matched natively by the vendor service data every DX-CP27 advert carries`() {
        assertEquals(
            listOf(mobile.racemaster.beacons.DxCp27Protocol.VENDOR_IDENTITY_SERVICE_UUID),
            ScanForwardFilter.NATIVE_SERVICE_DATA_UUIDS,
        )
    }
}

class ScanGapMonitorTest {
    private val window = 600_000L
    private val monitor = ScanGapMonitor(windowMillis = window, meanThresholdMillis = 8_000L, minStallsPerHalf = 10)
    private val t0 = 10_000_000L

    /** [count] dense stalls of [silentMillis], evenly spread over [fromMillis, toMillis). */
    private fun stalls(fromMillis: Long, toMillis: Long, count: Int, silentMillis: Long, dense: Boolean = true) {
        for (i in 0 until count) monitor.recordSilence(fromMillis + (toMillis - fromMillis) * i / count, silentMillis, dense)
    }

    @Test
    fun `long stalls through both halves of the window are degraded`() {
        stalls(t0, t0 + window, 60, 12_000)
        assertTrue(monitor.degraded(t0 + window))
    }

    @Test
    fun `healthy stalls are not degraded`() {
        stalls(t0, t0 + window, 100, 4_000)
        assertFalse(monitor.degraded(t0 + window))
    }

    @Test
    fun `one burst of long stalls cannot fire it`() {
        stalls(t0, t0 + window / 2 - 1, 60, 4_000)
        stalls(t0 + window / 2, t0 + window, 60, 30_000)
        assertFalse(monitor.degraded(t0 + window))
    }

    @Test
    fun `it cannot fire until a whole window of evidence exists`() {
        stalls(t0, t0 + window / 2, 60, 12_000)
        assertFalse(monitor.degraded(t0 + window / 2))
    }

    @Test
    fun `too few stalls in a half is not enough`() {
        stalls(t0, t0 + window / 2 - 1, 9, 12_000)
        stalls(t0 + window / 2, t0 + window, 60, 12_000)
        assertFalse(monitor.degraded(t0 + window))
    }

    @Test
    fun `silences that did not cut a dense stream are not counted`() {
        stalls(t0, t0 + window, 100, 30_000, dense = false)
        assertFalse(monitor.degraded(t0 + window))
        assertEquals(null, monitor.meanMillis(t0 + window))
    }

    @Test
    fun `old stalls age out of the window`() {
        stalls(t0, t0 + window, 60, 12_000)
        assertFalse(monitor.degraded(t0 + 3 * window))
    }

    @Test
    fun `reset forgets everything and the mean is reported for the log`() {
        stalls(t0, t0 + window, 60, 12_000)
        assertEquals(12_000L, monitor.meanMillis(t0 + window))
        monitor.reset()
        assertFalse(monitor.degraded(t0 + window))
    }
}

class ScanFilterChoiceTest {
    @Test
    fun `old Androids start filtered, Android 15 and newer start unfiltered`() {
        assertTrue(ScanFilterChoice.initial(sdkInt = 28))
        assertTrue(ScanFilterChoice.initial(sdkInt = 34))
        assertFalse(ScanFilterChoice.initial(sdkInt = 35))
        assertFalse(ScanFilterChoice.initial(sdkInt = 36))
    }

    @Test
    fun `a silent scan is retried the other way`() {
        assertFalse(ScanFilterChoice.next(filtered = true, restartReason = ScanRestartReason.SILENT))
        assertTrue(ScanFilterChoice.next(filtered = false, restartReason = ScanRestartReason.SILENT))
    }

    @Test
    fun `a planned replacement or an ended flow keeps the choice`() {
        assertTrue(ScanFilterChoice.next(filtered = true, restartReason = ScanRestartReason.TOO_OLD))
        assertFalse(ScanFilterChoice.next(filtered = false, restartReason = ScanRestartReason.TOO_OLD))
        assertTrue(ScanFilterChoice.next(filtered = true, restartReason = null))
        assertFalse(ScanFilterChoice.next(filtered = false, restartReason = null))
    }
}
