package mobile.racemaster.mule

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
}
