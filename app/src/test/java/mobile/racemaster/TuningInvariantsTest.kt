package mobile.racemaster

import mobile.racemaster.ble.BleHardwareTuning
import mobile.racemaster.ble.BleTuning
import mobile.racemaster.countmode.CountModeTuning
import mobile.racemaster.mule.MuleTuning
import mobile.racemaster.peersync.PeerSyncTuning
import kotlin.time.Duration.Companion.minutes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The relationships between tuning values that `docs/tuning-constants.md` lists under "Values that
 * depend on each other". Where one value is exactly another plus padding it is written as that
 * expression in the tuning object; the rest are headroom choices (a bound "comfortably larger than"
 * what it wraps), which cannot be an expression, so they are enforced here instead. A failure
 * means a number was changed without revisiting the values that were sized from it: read the
 * comments on both before "fixing" the test.
 */
class TuningInvariantsTest {

    @Test
    fun connectOuterBoundIsNativeConnectPlusSlack() {
        assertEquals(BleTuning.NATIVE_CONNECT_TIMEOUT + MuleTuning.CONNECT_OUTER_SLACK, MuleTuning.CONNECT_OUTER_TIMEOUT)
        // The subprocess's own clean timeout must be the one that fires first.
        assertTrue(MuleTuning.CONNECT_OUTER_TIMEOUT > BleTuning.NATIVE_CONNECT_TIMEOUT)
    }

    @Test
    fun observeOuterBoundIsPullTimeoutPlusSlack() {
        assertEquals(MuleTuning.PULL_TIMEOUT + MuleTuning.OBSERVE_TIMEOUT_SLACK, MuleTuning.OBSERVE_OUTER_TIMEOUT)
        // This process's own withTimeout must fire before the :ble process's bound.
        assertTrue(MuleTuning.OBSERVE_OUTER_TIMEOUT > MuleTuning.PULL_TIMEOUT)
    }

    @Test
    fun oneDevicesConnectAndPullFitInsidePeerSyncsPerPeerBound() {
        assertTrue(MuleTuning.CONNECT_OUTER_TIMEOUT + MuleTuning.PULL_TIMEOUT < PeerSyncTuning.PULL_PEER_TIMEOUT)
    }

    @Test
    fun oneDevicesFullVisitFitsInsideAMuleTick() {
        // Otherwise one slow device would starve every device queued behind it in the same tick.
        assertTrue(
            MuleTuning.CONNECT_OUTER_TIMEOUT + MuleTuning.READ_TIMEOUT + MuleTuning.PULL_TIMEOUT < MuleTuning.OVERALL_TICK_TIMEOUT,
        )
    }

    @Test
    fun scanIsReplacedLongBeforeAndroidDowngradesIt() {
        val androidDowngradesAfter = 30.minutes
        assertTrue(BleHardwareTuning.SCAN_MAX_AGE < androidDowngradesAfter)
        assertTrue(BleTuning.SCAN_SESSION_REFRESH_INTERVAL < androidDowngradesAfter)
    }

    @Test
    fun walkedAwaySnoozeIsLongerThanTheQuietNeededToAsk() {
        assertTrue(CountModeTuning.WALKED_AWAY_SNOOZE_MILLIS > CountModeTuning.WALKED_AWAY_QUIET_MILLIS)
    }

    @Test
    fun pickMissingGraceIsBeyondThePresenceTimeout() {
        assertTrue(PeerSyncTuning.PICK_MISSING_GRACE_PERIOD > PeerSyncTuning.PEER_PRESENCE_TIMEOUT)
    }
}
