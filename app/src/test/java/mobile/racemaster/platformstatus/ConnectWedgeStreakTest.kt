package mobile.racemaster.platformstatus

import org.junit.Assert.assertEquals
import org.junit.Test

class ConnectWedgeStreakTest {

    @Test
    fun failureIncrementsTheStreak() {
        assertEquals(1, nextConnectWedgeStreak(current = 0, succeeded = false))
        assertEquals(2, nextConnectWedgeStreak(current = 1, succeeded = false))
        assertEquals(8, nextConnectWedgeStreak(current = 7, succeeded = false))
    }

    @Test
    fun anySuccessResetsTheStreakToZero() {
        assertEquals(0, nextConnectWedgeStreak(current = 7, succeeded = true))
        assertEquals(0, nextConnectWedgeStreak(current = 0, succeeded = true))
    }

    @Test
    fun ordinaryFlakinessNeverAccumulatesAStreak() {
        // A success interleaved every couple of attempts — like mighty-bunting's own field data
        // (76% success rate against real churn) — never builds past a streak of 2.
        var streak = 0
        var peak = 0
        val outcomes = listOf(false, true, false, false, true, false, true)
        for (succeeded in outcomes) {
            streak = nextConnectWedgeStreak(streak, succeeded)
            peak = maxOf(peak, streak)
        }
        assertEquals(2, peak)
    }

    @Test
    fun aGenuineWedgeAccumulatesPastTheWatchdogThreshold() {
        // Mirrors the live field incident: a long run of consecutive failures with zero
        // intervening success.
        var streak = 0
        repeat(17) { streak = nextConnectWedgeStreak(streak, succeeded = false) }
        assertEquals(17, streak)
    }
}
