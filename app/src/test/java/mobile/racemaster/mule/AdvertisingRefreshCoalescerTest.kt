package mobile.racemaster.mule

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

// See AdvertisingRefreshCoalescer's own class doc for what this replaces and why — in particular
// the regression test below for the field-confirmed "22 restarts in 15 seconds" bug this class
// exists to make structurally impossible, not just less likely.
class AdvertisingRefreshCoalescerTest {
    private val window = 2_000L

    @Test
    fun nothingPendingWithNoDirtySignalEver() {
        val coalescer = AdvertisingRefreshCoalescer(window)
        assertNull(coalescer.nextCheckDelayMillis(0L))
        assertNull(coalescer.nextCheckDelayMillis(1_000_000L))
    }

    @Test
    fun oneDirtySignalIsOwedOnceTheWindowElapses() {
        val coalescer = AdvertisingRefreshCoalescer(window)
        coalescer.onDirty(1_000L)
        assertEquals(window, coalescer.nextCheckDelayMillis(1_000L))
        assertEquals(1_000L, coalescer.nextCheckDelayMillis(2_000L))
        assertEquals(0L, coalescer.nextCheckDelayMillis(3_000L))
        assertEquals(0L, coalescer.nextCheckDelayMillis(9_999L))
    }

    @Test
    fun aSecondDirtySignalWhileOnePendingDoesNotPushTheDeadlineOut() {
        val coalescer = AdvertisingRefreshCoalescer(window)
        coalescer.onDirty(1_000L)
        coalescer.onDirty(2_500L)
        // Still anchored to the first signal (1_000L), not the second — fires at 3_000L, not 4_500L.
        assertEquals(0L, coalescer.nextCheckDelayMillis(3_000L))
    }

    @Test
    fun suppressedWithNothingPendingBlocksANewDirtySignalIndefinitely() {
        val coalescer = AdvertisingRefreshCoalescer(window)
        coalescer.onSuppressionChanged(suppressed = true, nowMillis = 1_000L)
        coalescer.onDirty(1_500L)
        assertNull(coalescer.nextCheckDelayMillis(1_500L))
        assertNull(coalescer.nextCheckDelayMillis(100_000L))
    }

    // Confirmed live as a real, repeatable bug (see onSuppressionChanged's own doc): same-mode
    // peer-sync's own pairing confirmation and the suppression it then turns on both derive from
    // the same engine tick, so a refresh announcing a just-confirmed pick could already be
    // pending the instant suppression was requested — swallowing it outright lost that pick
    // forever, since nothing was ever going to un-suppress a successful pairing to let it catch
    // up. A pending refresh must flush once regardless; only afterwards does suppression engage.
    @Test
    fun aPendingRefreshFlushesOnceBeforeSuppressionFullyEngages() {
        val coalescer = AdvertisingRefreshCoalescer(window)
        coalescer.onDirty(1_000L)
        coalescer.onSuppressionChanged(suppressed = true, nowMillis = 1_500L)
        assertEquals(0L, coalescer.nextCheckDelayMillis(3_000L))
        coalescer.onRefreshed()
        // Suppression actually takes hold now — a fresh dirty signal after this point is blocked.
        coalescer.onDirty(3_100L)
        assertNull(coalescer.nextCheckDelayMillis(3_100L))
        assertNull(coalescer.nextCheckDelayMillis(100_000L))
    }

    @Test
    fun leavingSuppressionWithNothingPendingStartsAFreshWindowFromThatMoment() {
        val coalescer = AdvertisingRefreshCoalescer(window)
        coalescer.onSuppressionChanged(suppressed = true, nowMillis = 1_000L)
        coalescer.onSuppressionChanged(suppressed = false, nowMillis = 5_000L)
        assertEquals(window, coalescer.nextCheckDelayMillis(5_000L))
        assertEquals(0L, coalescer.nextCheckDelayMillis(7_000L))
    }

    @Test
    fun leavingSuppressionWhenSomethingWasAlreadyPendingKeepsTheOriginalDeadline() {
        val coalescer = AdvertisingRefreshCoalescer(window)
        coalescer.onDirty(1_000L)
        coalescer.onSuppressionChanged(suppressed = true, nowMillis = 1_200L)
        coalescer.onSuppressionChanged(suppressed = false, nowMillis = 2_900L)
        // Original deadline (1_000L + window = 3_000L) is preserved, not reset to 2_900L + window.
        assertEquals(100L, coalescer.nextCheckDelayMillis(2_900L))
        assertEquals(0L, coalescer.nextCheckDelayMillis(3_000L))
    }

    @Test
    fun becomingSuppressedWithNothingPendingCreatesNoSpuriousPendingState() {
        val coalescer = AdvertisingRefreshCoalescer(window)
        coalescer.onSuppressionChanged(suppressed = true, nowMillis = 1_000L)
        coalescer.onSuppressionChanged(suppressed = false, nowMillis = 1_000L)
        // Becoming un-suppressed again right away with nothing ever pending must not have
        // fabricated a pending refresh out of the first (no-op) suppression call.
        assertEquals(window, coalescer.nextCheckDelayMillis(1_000L))
    }

    @Test
    fun onRefreshedClearsPendingStateSoTheNextDirtySignalStartsFresh() {
        val coalescer = AdvertisingRefreshCoalescer(window)
        coalescer.onDirty(1_000L)
        coalescer.onRefreshed()
        assertNull(coalescer.nextCheckDelayMillis(1_000L))
        coalescer.onDirty(10_000L)
        assertEquals(window, coalescer.nextCheckDelayMillis(10_000L))
    }

    // Direct regression test for the field-confirmed bug: a flapping hasSameGroupPeerNearby
    // signal (observed live as 22 restarts in 15 seconds) must now collapse into at most one
    // fire-now result per coalesceWindowMillis, however rapidly it flaps.
    @Test
    fun aRapidlyFlappingSuppressionSignalNeverFiresMoreThanOncePerWindow() {
        val coalescer = AdvertisingRefreshCoalescer(window)
        var fireCount = 0
        var time = 0L
        var suppressedNow = false
        repeat(1_000) {
            // Flap every 50ms — far faster than the 2s window.
            suppressedNow = !suppressedNow
            coalescer.onSuppressionChanged(suppressedNow, time)
            if (!suppressedNow) coalescer.onDirty(time)
            if (coalescer.nextCheckDelayMillis(time) == 0L) {
                fireCount++
                coalescer.onRefreshed()
            }
            time += 50L
        }
        val totalWindows = (time / window) + 1
        assertEquals(true, fireCount <= totalWindows)
    }

    @Test
    fun aSuppressedPhoneStillUpdatesInPlaceButNeverRestarts() {
        val coalescer = AdvertisingRefreshCoalescer(window)
        coalescer.onSuppressionChanged(true, 0L)
        coalescer.onDirty(1_000L)
        // A restart (new address) stays blocked while suppressed...
        assertNull(coalescer.nextCheckDelayMillis(5_000L))
        assertNull(coalescer.nextCheckDelayMillis(5_000L, inPlaceUpdateAvailable = false))
        // ...an in-place update (same address) goes out on the usual window.
        assertEquals(window, coalescer.nextCheckDelayMillis(1_000L, inPlaceUpdateAvailable = true))
        assertEquals(0L, coalescer.nextCheckDelayMillis(3_000L, inPlaceUpdateAvailable = true))
    }

    @Test
    fun anInPlaceUpdateDoneWhileSuppressedClearsThePendingRefresh() {
        val coalescer = AdvertisingRefreshCoalescer(window)
        coalescer.onSuppressionChanged(true, 0L)
        coalescer.onDirty(1_000L)
        coalescer.onRefreshed()
        assertNull(coalescer.nextCheckDelayMillis(9_000L, inPlaceUpdateAvailable = true))
        // The next change starts a fresh window.
        coalescer.onDirty(10_000L)
        assertEquals(window, coalescer.nextCheckDelayMillis(10_000L, inPlaceUpdateAvailable = true))
    }
}
