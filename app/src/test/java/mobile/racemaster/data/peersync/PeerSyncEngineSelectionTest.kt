package mobile.racemaster.data.peersync

import mobile.racemaster.data.mule.MuleGattProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

// resolvePairingOutcome's peerPickHints are truncated hashes (see MuleGattProfile.pickHint's own
// doc), not the real ids — this helper mirrors how PeerSyncEngine actually populates them from a
// peer's own broadcast, including "no pick" (0).
private fun hint(pickedId: Long?): Short = MuleGattProfile.pickHint(pickedId)

class PeerSyncEngineSelectionTest {
    @Test
    fun withExactlyOneNearbyItIsAutoPicked() {
        val result = recomputeOwnPick(previousPick = null, nearbyIds = setOf(1L), active = true)
        assertEquals(1L, result)
    }

    @Test
    fun withNoOneNearbyThereIsNoPick() {
        val result = recomputeOwnPick(previousPick = null, nearbyIds = emptySet(), active = true)
        assertNull(result)
    }

    @Test
    fun withMoreThanOneNearbyAndNothingPickedYetNothingIsAutoPicked() {
        // Not a cap-fill — a genuine choice exists, so this stays null until the operator (and
        // the other side) explicitly agree; see resolvePairingOutcome.
        val result = recomputeOwnPick(previousPick = null, nearbyIds = setOf(5L, 1L, 3L), active = true)
        assertNull(result)
    }

    @Test
    fun aPickThatLeftRangeWithNoOneElseNearbyIsKeptWithinTheGracePeriod() {
        // A single blank-scan tick (missingDurationMillis defaults to 0, i.e. "just now") must
        // NOT instantly wipe an already-confirmed pick — see recomputeOwnPick's own doc for the
        // live scan-blackout this protects against.
        val result = recomputeOwnPick(previousPick = 2L, nearbyIds = emptySet(), active = true)
        assertEquals(2L, result)
    }

    @Test
    fun aPickThatLeftRangeIsClearedOnceTheGracePeriodExpires() {
        val result = recomputeOwnPick(
            previousPick = 2L, nearbyIds = emptySet(), active = true,
            missingDurationMillis = 31.seconds.inWholeMilliseconds,
        )
        assertNull(result)
    }

    @Test
    fun aPickThatLeftRangeFallsBackToAutoPickWhenExactlyOneRemains() {
        val result = recomputeOwnPick(previousPick = 2L, nearbyIds = setOf(5L), active = true)
        // Same case as above, named for the auto-pick angle: once only one candidate is left,
        // it's unambiguous again regardless of what was picked before.
        assertEquals(5L, result)
    }

    @Test
    fun anExplicitPickIsKeptEvenAsMoreNearbyPeersAppear() {
        val result = recomputeOwnPick(previousPick = 1L, nearbyIds = setOf(1L, 3L, 7L), active = true)
        assertEquals(1L, result)
    }

    @Test
    fun inactiveNeverAutoPicksEvenWithExactlyOneNearby() {
        // A mode screen that just exited (PeerSyncEngine.setActive(false)) must not have this
        // silently reclaim the same still-nearby ex-partner on the very next tick.
        val result = recomputeOwnPick(previousPick = null, nearbyIds = setOf(1L), active = false)
        assertNull(result)
    }

    @Test
    fun inactiveClearsAnExistingPickRegardlessOfNearbyIds() {
        val result = recomputeOwnPick(previousPick = 1L, nearbyIds = setOf(1L), active = false)
        assertNull(result)
    }

    @Test
    fun resolvePairingOutcomeIsUndecidedWithNoMutualPickAnywhere() {
        val outcome = resolvePairingOutcome(selfId = 1L, selfPick = 2L, peerPickHints = mapOf(2L to hint(null)))
        assertEquals(PairingOutcome.Undecided, outcome)
    }

    @Test
    fun resolvePairingOutcomeIsPairedWhenBothSidesPickEachOther() {
        val outcome = resolvePairingOutcome(selfId = 1L, selfPick = 2L, peerPickHints = mapOf(2L to hint(1L)))
        assertEquals(PairingOutcome.Paired(2L), outcome)
    }

    @Test
    fun resolvePairingOutcomeIgnoresAOneSidedPick() {
        // selfId picked 2L, but 2L picked someone else entirely — not mutual, so still undecided.
        val outcome = resolvePairingOutcome(
            selfId = 1L, selfPick = 2L, peerPickHints = mapOf(2L to hint(3L), 3L to hint(null)),
        )
        assertEquals(PairingOutcome.Undecided, outcome)
    }

    @Test
    fun resolvePairingOutcomeIsExcludedWhenTwoOthersHavePairedWithoutSelf() {
        // 3 phones nearby: 2L and 3L have mutually picked each other; self (1L) hasn't picked
        // anyone (or picked someone who didn't reciprocate) — self is the odd one out.
        val outcome = resolvePairingOutcome(
            selfId = 1L, selfPick = null, peerPickHints = mapOf(2L to hint(3L), 3L to hint(2L)),
        )
        assertEquals(PairingOutcome.Excluded(2L, 3L), outcome)
    }

    @Test
    fun resolvePairingOutcomePrefersSelfsOwnPairOverAnUnrelatedOne() {
        // 4 phones: self(1L)<->4L mutually paired, AND 2L<->3L mutually paired at the same time
        // — self must resolve its OWN pair, not get confused by the other, unrelated one.
        val outcome = resolvePairingOutcome(
            selfId = 1L, selfPick = 4L,
            peerPickHints = mapOf(2L to hint(3L), 3L to hint(2L), 4L to hint(1L)),
        )
        assertEquals(PairingOutcome.Paired(4L), outcome)
    }
}
