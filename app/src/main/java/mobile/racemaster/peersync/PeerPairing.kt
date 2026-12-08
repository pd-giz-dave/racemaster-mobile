package mobile.racemaster.peersync

import kotlinx.coroutines.flow.first
import mobile.racemaster.mule.MuleGattProfile
import mobile.racemaster.platformstatus.BleConnectionLog

/** Part 1's pure "zero-touch for the trivial case" auto-pick, used by
 *  [PeerSyncEngine.startDetectionLoop]: keeps [previousPick] if it's still among [nearbyIds];
 *  otherwise auto-picks the sole nearby peer when there's exactly one (the entire "two phones in
 *  range of each other" case — no operator action needed), or clears to null whenever there's a
 *  genuine choice to make (more than one nearby) or nobody nearby at all. A top-level function,
 *  not a method, so it's directly testable with no [PeerSyncEngine] instance needed — same
 *  convention [mobile.racemaster.platformstatus.BleConnectionLog]'s own `trimOldestHalf` already
 *  sets.
 *
 *  [active] false (see [PeerSyncEngine.setActive]) always returns null regardless of
 *  [previousPick]/[nearbyIds] — a mode screen that's just exited must not have this auto-pick
 *  silently reclaim the same still-nearby ex-partner on the very next tick.
 *
 *  [missingDurationMillis] is how long [previousPick] has been completely absent from
 *  [nearbyIds] (0 if it isn't missing at all right now, the default for every caller that doesn't
 *  track this — i.e. every existing test). Below [PeerSyncTuning.PICK_MISSING_GRACE_PERIOD] (see its own doc),
 *  [previousPick] is kept exactly as if it were still present — this only ever matters when
 *  [nearbyIds] is otherwise EMPTY; a different, unambiguous single candidate already elsewhere in
 *  [nearbyIds] still immediately takes over regardless (see
 *  "aPickThatLeftRangeFallsBackToAutoPickWhenExactlyOneRemains" — that's responding to actual
 *  positive evidence of someone else, not a blank scan, so grace doesn't apply there). */
internal fun recomputeOwnPick(previousPick: Long?, nearbyIds: Set<Long>, active: Boolean, missingDurationMillis: Long = 0L): Long? {
    if (!active) return null
    if (previousPick != null && previousPick in nearbyIds) return previousPick
    if (nearbyIds.isEmpty() && previousPick != null && missingDurationMillis < PeerSyncTuning.PICK_MISSING_GRACE_PERIOD.inWholeMilliseconds) {
        return previousPick
    }
    return nearbyIds.singleOrNull()
}

/** The two-sided result of comparing every nearby same-group peer's own reported pick against
 *  this device's own — see [resolvePairingOutcome]. */
internal sealed class PairingOutcome {
    object Undecided : PairingOutcome()
    data class Paired(val partnerId: Long) : PairingOutcome()
    data class Excluded(val pairedA: Long, val pairedB: Long) : PairingOutcome()
}

/** Resolves whether a confirmed, MUTUAL pair exists among [selfId] (with its own [selfPick]) and
 *  every nearby peer's own broadcast pick-hint in [peerPickHints] (see
 *  [MuleGattProfile.AdvertisedIdentity.pickHint]'s own doc — a truncated hash, not the real id,
 *  since that's all the scan-response budget allows; matched here by hashing every known
 *  candidate id with [MuleGattProfile.pickHint] and comparing). TODO.md's "restrict peers to 2"
 *  means exactly one bidirectional pair may exist mesh-wide among any set of mutually-visible
 *  same-group phones, with everyone else excluded — so a one-sided pick alone (this device's or
 *  anyone else's) is never enough; both sides of a pair must report picking each other. Returns
 *  [PairingOutcome.Paired] with [selfId]'s own partner if [selfId] is part of such a pair,
 *  [PairingOutcome.Excluded] naming whichever OTHER mutual pair has already formed if one has
 *  (so the UI can tell the operator exactly why this device was left out — TODO.md's "the
 *  dropped ones should detect they've been dropped"), or [PairingOutcome.Undecided] if no mutual
 *  pair exists anywhere yet. A top-level, pure function for the same testability reasons
 *  [recomputeOwnPick] documents. */
internal fun resolvePairingOutcome(selfId: Long, selfPick: Long?, peerPickHints: Map<Long, Short>): PairingOutcome {
    val candidateIds = peerPickHints.keys + selfId
    // Who did `id` pick? For selfId this is answered directly from selfPick — a real id we
    // already know with certainty, never a hash — rather than by hashing every candidate and
    // searching for a match: that search can only ever succeed if the picked peer HAPPENS to
    // still be a currently-decoded candidate (a key in peerPickHints) at this exact instant,
    // which isn't actually what "did I pick them" means — confirmed live as a real bug (this
    // device's own sticky pick, from PeerSyncEngine.recomputeOwnPick, going unrecognized as a
    // pick at all the moment a single detection tick missed that peer's advertisement, even
    // though the engine's own state still very much remembers having picked them). For anyone
    // else, their pick really is only ever known as a hash (that's all the broadcast carries —
    // see pickHint's own doc), so the hash search is the only option there.
    fun pickedBy(id: Long): Long? {
        if (id == selfId) return selfPick
        val hint = peerPickHints[id]?.takeIf { it != 0.toShort() } ?: return null
        return candidateIds.firstOrNull { candidate -> candidate != id && MuleGattProfile.pickHint(candidate) == hint }
    }
    val mutualPairs = candidateIds
        .mapNotNull { id ->
            val partner = pickedBy(id) ?: return@mapNotNull null
            if (pickedBy(partner) == id) setOf(id, partner) else null
        }
        .distinct()
    val ownPair = mutualPairs.firstOrNull { selfId in it }
    if (ownPair != null) return PairingOutcome.Paired((ownPair - selfId).first())
    val otherPair = mutualPairs.firstOrNull() ?: return PairingOutcome.Undecided
    val (a, b) = otherPair.toList()
    return PairingOutcome.Excluded(a, b)
}
