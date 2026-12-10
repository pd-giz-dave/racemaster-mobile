package mobile.racemaster.mule

import mobile.racemaster.platformstatus.DataChannel
import mobile.racemaster.platformstatus.DataTransfer
import mobile.racemaster.platformstatus.DataTransferState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MuleTransfersTest {
    @Test
    fun eachKindReadsAsAPlainSentenceWithItsCounts() {
        assertEquals("Talking to humble-ibis…", MuleTransfer(TransferKind.VISIT, "humble-ibis").describe())
        assertEquals("Pulling from humble-ibis: 340 of 1745 records", MuleTransfer(TransferKind.PULL, "humble-ibis", 340, 1745).describe())
        assertEquals("Sending race progress to mighty-bunting: 40 of 500 records", MuleTransfer(TransferKind.SEND_PROGRESS, "mighty-bunting", 40, 500).describe())
        assertEquals("Relaying progress to humble-ibis: 0 of 60 records", MuleTransfer(TransferKind.RELAY_PROGRESS, "humble-ibis", 0, 60).describe())
        assertEquals("Confirming delivery to mighty-bunting (via humble-ibis)…", MuleTransfer(TransferKind.CONFIRM, "mighty-bunting (via humble-ibis)").describe())
        assertEquals("Pushing race-a to the server: 10 of 300 records", MuleTransfer(TransferKind.SERVER_PUSH, "race-a", 10, 300).describe())
        assertEquals("Fetching progress for race-a from the server: 450 records", MuleTransfer(TransferKind.SERVER_FETCH, "race-a", 450).describe())
    }

    @Test
    fun fractionIsKnownOnlyWithATotalAndStaysWithinZeroToOne() {
        assertEquals(0.25f, MuleTransfer(TransferKind.PULL, "p", 25, 100).fraction!!, 0.0001f)
        assertEquals(1f, MuleTransfer(TransferKind.PULL, "p", 120, 100).fraction!!, 0.0001f)
        assertNull(MuleTransfer(TransferKind.SERVER_FETCH, "r", 450).fraction)
        assertNull(MuleTransfer(TransferKind.PULL, "p", 0, 0).fraction)
    }

    @Test
    fun aSlotIsReplacedInPlaceByItsNextPhaseAndKeepsItsPosition() {
        val tracker = TransferTracker()
        tracker.set("peer:a", MuleTransfer(TransferKind.VISIT, "a"))
        tracker.set("server-push", MuleTransfer(TransferKind.SERVER_PUSH, "race", 0, 10))
        tracker.set("peer:a", MuleTransfer(TransferKind.PULL, "a", 5, 50))

        assertEquals(listOf(TransferKind.PULL, TransferKind.SERVER_PUSH), tracker.active.value.map { it.kind })
    }

    @Test
    fun aBluetoothVisitAndAServerPushShowSideBySideAndEndIndependently() {
        val tracker = TransferTracker()
        tracker.set("peer:a", MuleTransfer(TransferKind.PULL, "a", 1, 9))
        tracker.set("server-push", MuleTransfer(TransferKind.SERVER_PUSH, "race", 1, 9))

        tracker.clear("server-push")
        assertEquals(listOf("a"), tracker.active.value.map { it.peer })

        tracker.clear("peer:a")
        assertEquals(emptyList<MuleTransfer>(), tracker.active.value)
    }

    @Test
    fun clearingASlotThatIsNotThereAndClearAllAreHarmless() {
        val tracker = TransferTracker()
        tracker.clear("nothing")
        tracker.set("x", MuleTransfer(TransferKind.VISIT, "x"))
        tracker.set("y", MuleTransfer(TransferKind.VISIT, "y"))

        tracker.clearAll()

        assertEquals(emptyList<MuleTransfer>(), tracker.active.value)
    }

    @Test
    fun theThreeRowsAreAlwaysThere_whateverIsOrIsNotRunning() {
        val clock = { _: Long -> "12:41" }
        val idle = transferRows(emptyList(), DataTransferState(), emptyList(), clock)
        assertEquals(listOf("Bluetooth: idle", "Server: no transfers yet", "WiFi: no transfers yet"), idle.map { it.text })

        val busy = transferRows(
            listOf(MuleTransfer(TransferKind.PULL, "humble-ibis", 340, 1745), MuleTransfer(TransferKind.SERVER_PUSH, "race-a", 10, 300)),
            DataTransferState(lastWifi = DataTransfer(DataChannel.WIFI, 0, 40, 30)),
            emptyList(), clock,
        )
        assertEquals(3, busy.size)
        assertEquals("Pulling from humble-ibis: 340 of 1745 records", busy[0].text)
        assertEquals("Pushing race-a to the server: 10 of 300 records", busy[1].text)
        assertEquals("WiFi: last 12:41 · 30 new, 10 repeated", busy[2].text)
    }

    @Test
    fun aChannelRunningSeveralThingsStaysOneRow() {
        val rows = transferRows(
            listOf(MuleTransfer(TransferKind.SERVER_PUSH, "race-a", 1, 2), MuleTransfer(TransferKind.SERVER_FETCH, "race-a", 5)),
            DataTransferState(), listOf("Web app (WiFi): sending progress…", "Web app (WiFi): sending history…"), { "12:41" },
        )
        assertEquals(3, rows.size)
        assertEquals("Pushing race-a to the server: 1 of 2 records (+1 more)", rows[1].text)
        assertEquals("Web app (WiFi): sending progress… (+1 more)", rows[2].text)
    }
}
