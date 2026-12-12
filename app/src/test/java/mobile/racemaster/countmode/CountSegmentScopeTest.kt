package mobile.racemaster.countmode

import mobile.racemaster.entrylog.HistoryAction
import mobile.racemaster.entrylog.HistoryLineEntity
import mobile.racemaster.entrylog.HistoryMode
import mobile.racemaster.peersync.PeerSeenRecordEntity
import org.junit.Assert.assertEquals
import org.junit.Test

// Regression for the live case where the web app showed no beacon counted while the Count phones
// still listed beacons 2–5 as seen: their sightings predated a NEW_RACE but the phone's segment
// fold (LOCATION/RESET only, Count not location-aware) and the peer-seen table (kept per race
// group, never invalidated) both carried them forward.
class CountSegmentScopeTest {

    private fun local(action: HistoryAction, lineNumber: Long, beacon: Int? = null, at: Long = lineNumber) = HistoryLineEntity(
        raceId = 1L,
        mode = HistoryMode.COUNT,
        action = action,
        splitNumber = null,
        lineNumber = lineNumber,
        note = beacon?.let { "beacon=$it" },
        timestampMillis = at,
    )

    private fun peer(beacon: Int, at: Long, action: String = "CountSeen") = PeerSeenRecordEntity(
        raceGroupId = "g",
        mode = HistoryMode.COUNT,
        originDeviceId = "peer-1",
        originDeviceName = "peer",
        lineNumber = at,
        action = action,
        beaconNumber = beacon,
        timestampMillis = at,
    )

    @Test
    fun rowsBeforeTheLastNewRaceAreDropped() {
        val raw = listOf(
            local(HistoryAction.NEW_RACE, 1),
            local(HistoryAction.COUNT_SEEN, 5, beacon = 2),
            local(HistoryAction.NEW_RACE, 10),
            local(HistoryAction.LOCATION, 11),
            local(HistoryAction.COUNT_SEEN, 12, beacon = 1),
        )
        assertEquals(listOf(10L, 11L, 12L), countRowsSinceLastNewRace(raw).map { it.lineNumber })
    }

    @Test
    fun noNewRaceLeavesRowsUntouched() {
        val raw = listOf(local(HistoryAction.LOCATION, 1), local(HistoryAction.COUNT_SEEN, 2, beacon = 3))
        assertEquals(raw, countRowsSinceLastNewRace(raw))
    }

    @Test
    fun segmentStartIsTheLastNewRaceTimeOrZero() {
        assertEquals(0L, countSegmentStartMillis(listOf(local(HistoryAction.COUNT_SEEN, 1, beacon = 1))))
        val raw = listOf(
            local(HistoryAction.NEW_RACE, 1, at = 100),
            local(HistoryAction.NEW_RACE, 9, at = 900),
            local(HistoryAction.COUNT_SEEN, 10, beacon = 1, at = 1000),
        )
        assertEquals(900L, countSegmentStartMillis(raw))
    }

    @Test
    fun aResetDoesNotMoveTheCutoff() {
        // A RESET closes one visit; an earlier unreset visit is still current, so peer rows from
        // before the RESET may still belong to the live segment.
        val raw = listOf(local(HistoryAction.NEW_RACE, 1, at = 100), local(HistoryAction.RESET, 5, at = 500))
        assertEquals(100L, countSegmentStartMillis(raw))
    }

    @Test
    fun peerRowsOlderThanTheCutoffAreDropped() {
        val rows = listOf(peer(2, at = 50), peer(3, at = 100), peer(1, at = 200))
        assertEquals(listOf(3, 1), peerRowsSince(rows, 100).map { it.beaconNumber })
    }

    @Test
    fun noCutoffKeepsEveryPeerRow() {
        val rows = listOf(peer(2, at = 50), peer(1, at = 200))
        assertEquals(rows, peerRowsSince(rows, 0))
    }

    @Test
    fun staleSightingsNoLongerMarkABeaconSeen() {
        // The live case: peers still held beacon 2 and 5 sightings from before this device's NEW_RACE.
        val cutoff = 1_000L
        val peerRows = peerRowsSince(listOf(peer(2, at = 100), peer(5, at = 200), peer(1, at = 1_500, action = "CountEjected")), cutoff)
        assertEquals(mapOf(1 to "peer"), mobile.racemaster.peersync.PeerSyncRepository.latestOriginByBeacon(peerRows))
        // And with no fresh CountSeen, nothing is "seen" once ejects are taken out.
        val seen = unionSeenBeacons(emptySet(), peerRows.mapNotNull { it.beaconNumber }.toSet(), notYetReseenBeacons(emptyList(), peerRows))
        assertEquals(emptySet<Int>(), seen)
    }
}
