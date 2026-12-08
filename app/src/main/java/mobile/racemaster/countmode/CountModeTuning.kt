package mobile.racemaster.countmode

internal object CountModeTuning {
    // See startDetectionAfterCrowdCheck's own doc. SETTLE is a short, bounded grace window
    // for a scan that simply hasn't found anyone yet (a fresh app launch); PAIRING_TIMEOUT is
    // a much more generous safety net for the "found exactly one, waiting for it to actually
    // confirm" case — several times PeerSyncEngine's own PAIRING_DISCOVERY_INTERVAL (2s), so
    // a normal negotiation always finishes well inside it and this is never the common path.
    const val PEER_DISCOVERY_SETTLE_MILLIS = 2_000L

    const val PEER_PAIRING_TIMEOUT_MILLIS = 8_000L

    // Purely cosmetic (TODO.md's own "highlighted" ask, not a detection/gating concern) — how
    // long since a beacon's last advertisement before it stops counting as "currently
    // visible," and how often that's re-evaluated. Generous relative to DEBOUNCE_GAP_MILLIS so
    // the highlight doesn't flicker off between individual advertisements.
    const val VISIBLE_WINDOW_MILLIS = 15_000L

    const val VISIBLE_RECOMPUTE_INTERVAL_MILLIS = 3_000L

    // See checkWalkedAwayFromPen's own doc — "a cooldown period of a few seconds" of total
    // partner-and-beacon silence (not a momentary gap) before isolation is presumed to mean
    // the phone itself has left, not just a transient BLE hiccup. SNOOZE is deliberately
    // longer — how long "Stay" holds off a re-ask, not a detection threshold.
    const val WALKED_AWAY_QUIET_MILLIS = 8_000L

    const val WALKED_AWAY_SNOOZE_MILLIS = 20_000L

    // See restoredLastActivityAtMillis's own doc and checkWalkedAwayFromPen's use of this —
    // bounds how old that persisted floor is allowed to be before it's trusted as "still
    // mid-quiet-period from before a crash" rather than just old, unrelated history (e.g. a
    // beacon test from earlier setup, or simply reopening a parked segment later) that
    // happens to already be stale by definition the moment it's read. A real crash/process
    // restart re-launches within seconds, never minutes — generous relative to that, tight
    // relative to "opened this screen again much later."
    const val RESTORED_ACTIVITY_MAX_AGE_MILLIS = 60_000L
}
