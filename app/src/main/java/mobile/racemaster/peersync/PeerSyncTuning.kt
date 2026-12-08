package mobile.racemaster.peersync

import kotlin.time.Duration.Companion.seconds

internal object PeerSyncTuning {
    val DISCOVERY_RETRY_DELAY = 10.seconds

    val PRUNE_INTERVAL = 5.seconds

    // A peer not re-sighted within this long is dropped from the nearby set — generous
    // relative to Mule's own advertise interval so a single missed scan window doesn't
    // flicker a genuinely-still-nearby peer in and out.
    // How long after its cooldown ended a peer's failure count is kept — see peerBackoffState.
    const val BACKOFF_STATE_TTL_MS = 10 * 60_000L

    // How long this device keeps reusing the link it holds to its partner, measured from the last
    // time it was used. A phone's advertising address changes after every connection it takes
    // (an Android stack behaviour: the connectable advertising set is re-enabled under a fresh
    // private address once a connection completes), so connecting and disconnecting for every
    // exchange changed the partner's address every exchange, ~240 times an hour — and every
    // other phone dialing it (the Mule) was left dialing an address that no longer existed.
    // Holding one link open and exchanging over it takes the partner's address changes down to
    // one per (re)connection. Exchanges run every few seconds, so a link idle for this long
    // means the partner is gone or the pairing ended: it is closed, and the next exchange
    // dials whatever address the partner is advertising then.
    val PARTNER_LINK_REUSE_WINDOW = 30.seconds

    val PEER_PRESENCE_TIMEOUT = 15.seconds

    val PULL_INTERVAL = 1.seconds

    // See startPullLoop's own doc. Upper bound (exclusive) for the random per-tick jitter
    // added on top of PULL_INTERVAL, in milliseconds — comparable in size to PULL_INTERVAL
    // itself, generous enough to actually desynchronize two colliding devices' phases within
    // a handful of ticks, nowhere near large enough to risk the kind of compounding the
    // reverted reconnect-cooldown idea hit (that one was 10 SECONDS, per connection).
    const val PULL_JITTER_RANGE_MS = 750L

    // peerBackoffState's own cooldown window after a readDeviceInfo failure — see that
    // field's own doc and pullFromPeerIfNeeded's readDeviceInfo failure branch for the
    // simultaneous-mutual-connect collision this exists to break up. Deliberately much wider
    // than PULL_JITTER_RANGE_MS above (which only desynchronizes *steady-state* phase, not a
    // just-collided pair) and randomized independently per device rather than derived from
    // wall-clock time, so it needs no clock synchronization between phones to work: each side
    // of a colliding pair draws its own random cooldown, so the odds both land close enough
    // to collide again right away drop fast with range size, without betting on both phones'
    // clocks agreeing on what "the same instant" even means. BASE is the window after the
    // *first* failure (consecutiveFailures=1 -> shl 1 -> 2x base); MAX_BACKOFF_DOUBLINGS
    // caps how many times it can double (at 6, the window tops out at base*64=160s, already
    // well past COLLISION_BACKOFF_MAX_MS below, so that cap is really what bounds it in
    // practice — the doubling cap just stops the left-shift itself from growing unbounded).
    const val COLLISION_BACKOFF_BASE_MS = 2_500L

    const val COLLISION_BACKOFF_MAX_MS = 30_000L

    const val MAX_BACKOFF_DOUBLINGS = 6

    // Confirmed in the field as a real, previously-misdiagnosed-as-hardware-flakiness bug:
    // this used to be PULL_TICK_TIMEOUT (20s), wrapped around the *entire* for-loop over every
    // nearby peer in one shared withTimeout — fine with exactly one nearby peer (which is all
    // two-phone testing ever exercised), but readDeviceInfo's own documented worst case alone
    // (MulePullClient.READ_DEVICE_INFO_ATTEMPTS=3 retries, each up to BleTuning.NATIVE_CONNECT_TIMEOUT=10s,
    // plus its own settle delays and inter-attempt READ_DEVICE_INFO_RETRY_DELAY) already runs
    // to ~30+ seconds for a SINGLE struggling peer — more than the old budget by itself. With
    // a second nearby peer (this app's first real 3-phone field test), the first peer's own
    // retries routinely ate the entire shared 20s, and whatever connect was in flight for
    // whichever peer the clock ran out on got cancelled mid-handshake by withTimeout —
    // confirmed directly against swift-puffin's own raw Bluetooth stack log
    // (gatt_api.cc's GATT_CancelConnect firing within milliseconds to ~2s of a fresh
    // GATT_Connect/allocated gatt_if, far too fast to be a real link-layer failure), which
    // then surfaced several layers up as NotConnectedException/TimeoutCancellationException
    // and read as BLE hardware flakiness. Sized the same generous way
    // MuleSyncEngine.OVERALL_TICK_TIMEOUT (90s) already is for one device's own full
    // connect+retry+pull sequence: readDeviceInfo's own ~30s worst case, plus the ordinary
    // delta pull's or Count Mode's snapshot pull's own pull() call (MulePullClient.
    // PULL_TIMEOUT=15s) — comfortably covers both for one peer without truncating a
    // connection that's still making real progress.
    val PULL_PEER_TIMEOUT = 60.seconds

    // How long recomputeOwnPick tolerates previousPick being completely absent from nearbyIds (every
    // candidate, not just that one) before actually clearing it — see that function's own doc.
    // Deliberately well beyond PeerSyncEngine's own PEER_PRESENCE_TIMEOUT/PRUNE_INTERVAL (15s/5s —
    // how long nearbyPeersFlow itself keeps a peer before pruning it): by the time nearbyIds is
    // observed EMPTY at all, that ~20s has already fully elapsed, so this is additional tolerance on
    // top of it, not instead of it. Confirmed live: an already-confirmed pair's own central side
    // (busy with its own ~1-2s GATT reconnect cycle to that exact partner) had a single detection
    // tick with zero matching peers despite the pairing/sync being perfectly healthy throughout —
    // without this, that one tick alone would have cleared the pick and dropped the operator-facing
    // "Paired with..." status (see RaceProgressSummary.pairedPeerNames' own doc) right back to
    // "Nearby:"/blank, even though nothing was actually wrong.
    val PICK_MISSING_GRACE_PERIOD = 30.seconds
}
