package mobile.racemaster.mule

import mobile.racemaster.platformstatus.failureIndicatesStackWedge
import mobile.racemaster.platformstatus.nextConnectWedgeStreak
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferWedgePolicyTest {
    @Test
    fun `below the threshold does not self-destruct`() {
        assertFalse(shouldSelfDestructForTransferFailures(MuleTuning.TRANSFER_WEDGE_STREAK_THRESHOLD - 1))
    }

    @Test
    fun `at the threshold self-destructs`() {
        assertTrue(shouldSelfDestructForTransferFailures(MuleTuning.TRANSFER_WEDGE_STREAK_THRESHOLD))
    }

    @Test
    fun `failed pulls interleaved with a success never reach the threshold`() {
        var streak = 0
        repeat(50) { i -> streak = nextConnectWedgeStreak(streak, succeeded = i % 4 == 3) }
        assertFalse(shouldSelfDestructForTransferFailures(streak))
    }

    @Test
    fun `an unbroken run of failed pulls reaches the threshold`() {
        var streak = 0
        repeat(MuleTuning.TRANSFER_WEDGE_STREAK_THRESHOLD) { streak = nextConnectWedgeStreak(streak, succeeded = false) }
        assertTrue(shouldSelfDestructForTransferFailures(streak))
    }

    private val window = MuleTuning.TRANSFER_OTHER_PEER_SUCCESS_WINDOW.inWholeMilliseconds
    private val now = 10_000_000L

    @Test
    fun `a failure with no other peer known counts toward a wedge`() {
        assertTrue(failureIndicatesStackWedge("a", now, emptyMap()))
    }

    @Test
    fun `a failure while another peer pulled recently is that peer's own fault`() {
        assertFalse(failureIndicatesStackWedge("a", now, mapOf("b" to now - window)))
    }

    @Test
    fun `the failing peer's own earlier success proves nothing about the stack`() {
        assertTrue(failureIndicatesStackWedge("a", now, mapOf("a" to now - 1_000)))
    }

    @Test
    fun `another peer's success long ago no longer excuses the failure`() {
        assertTrue(failureIndicatesStackWedge("a", now, mapOf("b" to now - window - 1)))
    }

    @Test
    fun `one failing peer between a healthy peer's pulls never reaches the threshold`() {
        val lastSuccess = mapOf("healthy" to now - 60_000)
        var streak = 0
        repeat(50) { streak = nextConnectWedgeStreak(streak, succeeded = !failureIndicatesStackWedge("dead", now, lastSuccess)) }
        assertFalse(shouldSelfDestructForTransferFailures(streak))
    }

    @Test
    fun `gatt server failures act only once they have lasted the wedge time`() {
        val t = 5_000_000L
        val wedge = MuleTuning.GATT_SERVER_OPEN_WEDGE_MILLIS.inWholeMilliseconds
        assertFalse(shouldSelfDestructForGattServerFailures(null, t))
        assertFalse(shouldSelfDestructForGattServerFailures(t - wedge + 1, t))
        assertTrue(shouldSelfDestructForGattServerFailures(t - wedge, t))
    }
}
