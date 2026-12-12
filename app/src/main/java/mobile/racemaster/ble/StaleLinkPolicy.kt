package mobile.racemaster.ble

/**
 * What one sweep of the GATT server's links decided — see [planStaleLinkSweep].
 *
 * Field evidence (2026-12-12, after a soak that stalled): `dumpsys bluetooth_manager` on both leaf phones listed GATT-server
 * connections 2 to 14 hours old to addresses that had long since rotated away, and this process had never been told they
 * ended. Nothing in the app ever closed them, so they only accumulated, and the stack's own table of links kept growing
 * while pulls from the same phones failed with `Write failed: Unknown`.
 */
internal data class StaleLinkSweep(
    /** Links the stack reports that have carried no traffic for [planStaleLinkSweep]'s idle limit: ask the stack to drop them. */
    val cancel: List<String>,
    /** Links this process believes are up that the stack no longer reports: forget them (their disconnect callback was lost). */
    val lost: List<String>,
    /** A link was asked to drop at least the grace period ago and is still there: dropping one at a time is not working. */
    val rebuild: Boolean,
)

/**
 * Decides what to do about GATT-server links that are no longer doing anything.
 *
 * Pure so it can be tested without a Bluetooth stack; [BleHardwareService] gathers the inputs and acts on the result.
 *
 * @param stackLinks addresses the Bluetooth stack currently reports as connected to our GATT server.
 * @param knownLinks addresses this process believes are connected (its own table, fed by connection callbacks).
 * @param lastActivityAtMillis when each link last did anything (connected, read, wrote, was notified). An address missing
 *  here has never been seen, so it counts as active now: a link is only judged by time observed idle, never by guesswork
 *  about when it began.
 * @param cancelAskedAtMillis when each link was last asked to drop.
 * @param outboundLinks addresses this process holds as an outbound (central) connection; never swept.
 */
internal fun planStaleLinkSweep(
    nowMillis: Long,
    stackLinks: Set<String>,
    knownLinks: Set<String>,
    lastActivityAtMillis: Map<String, Long>,
    cancelAskedAtMillis: Map<String, Long>,
    idleLimitMillis: Long,
    cancelGraceMillis: Long,
    outboundLinks: Set<String> = emptySet(),
): StaleLinkSweep {
    // A link this process dialed itself (the Count Mode peer link, held for the whole race) can appear in
    // the stack's GATT-server list too, yet carry no server-side traffic because it all flows the other way:
    // idle there means nothing. Confirmed live: mighty-bunting rebuilt its GATT server every 10 minutes for
    // four hours because of its healthy link to humble-ibis.
    val cancel = stackLinks
        .filter { it !in outboundLinks }
        .filter { it !in cancelAskedAtMillis }
        .filter { nowMillis - (lastActivityAtMillis[it] ?: nowMillis) >= idleLimitMillis }
        .sorted()
    val lost = (knownLinks - stackLinks).sorted()
    val rebuild = stackLinks.filter { it !in outboundLinks }.any { address ->
        val askedAt = cancelAskedAtMillis[address]
        askedAt != null && nowMillis - askedAt >= cancelGraceMillis
    }
    return StaleLinkSweep(cancel = cancel, lost = lost, rebuild = rebuild)
}

/** Whether a connection held for reuse (see BleHardwareService's heldConnection) has sat unused long enough to close. */
internal fun isHeldConnectionStale(nowMillis: Long, heldAtMillis: Long, maxAgeMillis: Long): Boolean =
    nowMillis - heldAtMillis >= maxAgeMillis
