package mobile.racemaster.peersync

import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** What a phone starting a mode learns about the phones already there (TODO.md: "any phone starting in any mode must first
 *  determine it has no nearby peers before beginning to perform its function"). */
sealed interface CrowdCheckOutcome {
    /** Nobody else here, one peer (it pairs automatically), or a pending picker for the operator: carry on. */
    data object Proceed : CrowdCheckOutcome

    /** The mesh has confirmed two OTHER phones paired without this one. [PeerSyncEngine.excludedNotice] already tells the
     *  operator; the mode must not start and must not add a second dialog. */
    data object Excluded : CrowdCheckOutcome

    /** Two or more phones are already here with no resolution and no pending choice: assume they are paired, abandon the
     *  start and ask the operator to free one of them up and retry. */
    data class TooCrowded(val otherPeerNames: List<String>) : CrowdCheckOutcome
}

/**
 * The wait-and-decide that Count Mode did on its own before scanning, now shared so Bibs Mode can make the same judgement.
 *
 *  1. Wait up to [settleMillis] for any peer to appear — the background discovery scan has usually only just started.
 *  2. If someone is nearby, wait up to [pairingTimeoutMillis] for the pairing to resolve: a confirmed partner, an
 *     [excludedNotice], or a pending [peerChoices] picker. Without this wait, two phones that had both only just seen the
 *     third saw "2 others nearby" (the peers' own picks not yet known) and wrongly abandoned instead of letting the genuine
 *     three-way tie converge through the picker.
 *  3. Decide from fresh values, not a snapshot captured during the wait: excluded -> [CrowdCheckOutcome.Excluded]; a pending
 *     picker -> [CrowdCheckOutcome.Proceed] (genuinely undecided peers, not an established pair to defer to); otherwise two
 *     or more others -> [CrowdCheckOutcome.TooCrowded]; otherwise [CrowdCheckOutcome.Proceed].
 *
 * The flows are the engine's own (see [PeerSyncEngine]); taking them as parameters keeps this testable without an engine.
 */
suspend fun awaitCrowdCheck(
    nearbyPeerNames: StateFlow<List<String>>,
    selectedPeerNames: StateFlow<List<String>>,
    excludedNotice: StateFlow<Any?>,
    peerChoices: StateFlow<List<Any>>,
    settleMillis: Long,
    pairingTimeoutMillis: Long,
): CrowdCheckOutcome {
    withTimeoutOrNull(settleMillis) { nearbyPeerNames.first { it.isNotEmpty() } }
    if (nearbyPeerNames.value.isNotEmpty()) {
        withTimeoutOrNull(pairingTimeoutMillis) {
            combine(selectedPeerNames, excludedNotice, peerChoices) { selected, excluded, choices ->
                selected.isNotEmpty() || excluded != null || choices.isNotEmpty()
            }.first { it }
        }
    }
    if (excludedNotice.value != null) return CrowdCheckOutcome.Excluded
    if (peerChoices.value.isNotEmpty()) return CrowdCheckOutcome.Proceed
    val others = nearbyPeerNames.value
    return if (others.size >= 2) CrowdCheckOutcome.TooCrowded(others) else CrowdCheckOutcome.Proceed
}

/** [awaitCrowdCheck] against this engine's own state, with the shared timings. */
suspend fun PeerSyncEngine.awaitCrowdCheck(): CrowdCheckOutcome = awaitCrowdCheck(
    nearbyPeerNames = nearbyPeerNames,
    selectedPeerNames = selectedPeerNames,
    excludedNotice = excludedNotice,
    peerChoices = peerChoices,
    settleMillis = PeerSyncTuning.CROWD_CHECK_SETTLE_MILLIS,
    pairingTimeoutMillis = PeerSyncTuning.CROWD_CHECK_PAIRING_TIMEOUT_MILLIS,
)
