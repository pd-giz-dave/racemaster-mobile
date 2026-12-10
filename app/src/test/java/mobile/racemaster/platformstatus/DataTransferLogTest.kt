package mobile.racemaster.platformstatus

import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DataTransferLogTest {

    private var now = 1_000L
    private val log = DataTransferLog { now }

    @Test
    fun anEmptyExchangeIsNotATransfer() {
        log.record(DataChannel.WIFI, 0, 0)

        assertNull(log.state.value.last)
    }

    @Test
    fun keepsTheLatestOnEachChannelAndTheLatestOfBoth() {
        log.record(DataChannel.SERVER, 10, 10)
        now = 2_000L
        log.record(DataChannel.WIFI, 5, 5)

        val state = log.state.value
        assertEquals(10, state.lastServer?.offered)
        assertEquals(5, state.lastWifi?.offered)
        assertEquals(DataChannel.WIFI, state.last?.channel)
    }

    @Test
    fun whatWasNotNewIsARepeat_andTheTotalSurvivesALaterCleanTransfer() {
        log.record(DataChannel.WIFI, 500, 20)
        now = 2_000L
        log.record(DataChannel.WIFI, 3, 3)

        assertEquals(480, log.state.value.repeatedTotal)
        assertEquals(0, log.state.value.last?.repeated)
    }

    @Test
    fun anUnknownNewCountIsNotCountedAsARepeat() {
        log.record(DataChannel.WIFI, 40, null)

        assertEquals(0, log.state.value.repeatedTotal)
        assertEquals("40 sent", describeTransfer(log.state.value.last!!))
    }

    @Test
    fun describesNewAndRepeated() {
        assertEquals("12 new", describeTransfer(DataTransfer(DataChannel.SERVER, 0, 12, 12)))
        assertEquals("30 new, 500 repeated", describeTransfer(DataTransfer(DataChannel.WIFI, 0, 530, 30)))
    }

    @Test
    fun theLineNamesTheChannelAndFlagsEarlierRepeats() {
        assertEquals("Last server/WiFi transfer: never", dataTransferLineText(DataTransferState(), Locale.UK).plain)

        log.record(DataChannel.WIFI, 500, 20)
        now = 2_000L
        log.record(DataChannel.SERVER, 3, 3)
        val line = dataTransferLineText(log.state.value, Locale.UK)

        assert(line.plain.startsWith("Last server transfer: ")) { line.plain }
        assert(line.plain.endsWith("· 3 new")) { line.plain }
        assertEquals(" · 480 repeated earlier", line.repeated)
    }

    @Test
    fun activeTransfersAreListedWhileTheyRunAndRemovedAfter_evenOnFailure() = runBlocking {
        val seen = mutableListOf<List<String>>()
        log.whileActive("one") {
            seen += log.active.value
            log.whileActive("two") { seen += log.active.value }
        }
        runCatching { log.whileActive("boom") { error("failed") } }

        assertEquals(listOf(listOf("one"), listOf("one", "two")), seen)
        assertEquals(emptyList<String>(), log.active.value)
    }
}
