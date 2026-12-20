package mobile.racemaster.peersync

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PeerCrowdCheckTest {
    private val nearby = MutableStateFlow<List<String>>(emptyList())
    private val selected = MutableStateFlow<List<String>>(emptyList())
    private val excluded = MutableStateFlow<Any?>(null)
    private val choices = MutableStateFlow<List<Any>>(emptyList())

    private suspend fun check() = awaitCrowdCheck(nearby, selected, excluded, choices, settleMillis = 2_000, pairingTimeoutMillis = 8_000)

    @Test
    fun nobodyNearbyProceedsAfterTheSettleWindow() = runTest {
        assertEquals(CrowdCheckOutcome.Proceed, check())
        assertEquals(2_000L, currentTime)
    }

    @Test
    fun aPeerAlreadySeenSkipsTheSettleWait() = runTest {
        nearby.value = listOf("brave-reef")
        selected.value = listOf("brave-reef")
        assertEquals(CrowdCheckOutcome.Proceed, check())
        assertEquals(0L, currentTime)
    }

    @Test
    fun twoPeersWithNoResolutionIsTooCrowdedOnlyAfterThePairingTimeout() = runTest {
        nearby.value = listOf("brave-reef", "calm-dune")
        assertEquals(CrowdCheckOutcome.TooCrowded(listOf("brave-reef", "calm-dune")), check())
        assertEquals(8_000L, currentTime)
    }

    @Test
    fun twoPeersWhoResolveToAPickerAreNotTooCrowded() = runTest {
        nearby.value = listOf("brave-reef", "calm-dune")
        val outcome = async { check() }
        delay(1_000)
        choices.value = listOf("picker")
        assertEquals(CrowdCheckOutcome.Proceed, outcome.await())
        assertEquals(1_000L, currentTime)
    }

    @Test
    fun anExcludedNoticeWinsAndIsNeverAlsoTooCrowded() = runTest {
        nearby.value = listOf("brave-reef", "calm-dune")
        excluded.value = "paired without you"
        assertEquals(CrowdCheckOutcome.Excluded, check())
    }

    @Test
    fun twoPeersBecomeOnePairedPeerWhileWaitingProceeds() = runTest {
        nearby.value = listOf("brave-reef", "calm-dune")
        val outcome = async { check() }
        advanceTimeBy(500)
        selected.value = listOf("brave-reef")
        nearby.value = listOf("brave-reef")
        assertEquals(CrowdCheckOutcome.Proceed, outcome.await())
    }
}
