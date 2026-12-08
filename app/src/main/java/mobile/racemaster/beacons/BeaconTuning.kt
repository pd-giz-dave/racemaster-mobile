package mobile.racemaster.beacons

import kotlin.time.Duration.Companion.milliseconds

internal object BeaconTuning {
    const val PROGRAM_RESULT_DISPLAY_MILLIS = 5_000L

    const val MAX_LOG_ENTRIES = 500

    // 3 attempts at 3s/6s/9s (18s total) — roughly matches the gap seen in the real capture
    // between the beacon disconnecting and the next successful reconnect.
    const val RECONNECT_AFTER_APPLY_ATTEMPTS = 3

    val RECONNECT_AFTER_APPLY_DELAY = 3_000.milliseconds

    val CONNECT_TIMEOUT = 10_000.milliseconds

    val OPERATION_TIMEOUT = 5_000.milliseconds

    // Ports dxbeacon.py's send()'s own post-write delays exactly (same values) — see
    // sendCommandLocked's doc for why the unacked one in particular is load-bearing.
    val UNACKED_SETTLE_DELAY = 150.milliseconds

    val ACKED_SETTLE_DELAY = 50.milliseconds

    // Bounded: a real protocol mismatch (not a stray notification) must still fail promptly
    // rather than loop until the overall operation timeout.
    const val MAX_STALE_ACK_RETRIES = 2

    val APPLY_SETTLE_DELAY = 2_000.milliseconds

    // Same value as MulePullClient.CONNECT_SETTLE_DELAY, reused as a starting point for this
    // different chipset (DA14531) — not yet independently field-tuned for it.
    val CONNECT_SETTLE_DELAY = 2_000.milliseconds

    // See connect()'s own doc — the delay between closing one BluetoothGatt and opening the
    // next for the same remote device, to dodge a field-confirmed GATT_ERROR(133) on the
    // very next characteristic write otherwise. Not yet independently field-tuned; a round
    // number in the range commonly cited for this specific Android race.
    val RECONNECT_SETTLE_DELAY = 500.milliseconds

    // Same value and reasoning as MulePullClient's own identical delay before its first
    // post-subscribe request — see connect()'s own doc for why this one in particular is the
    // real fix for the field-confirmed "first authenticate attempt always times out" bug.
    val OBSERVE_SETTLE_DELAY = 300.milliseconds

    // How long a gap since the last advertisement has to be before a new one resets
    // smoothedRssi from scratch instead of blending into the existing average — deliberately
    // shorter than STALE_AFTER_MILLIS, so eviction (which only affects whether the beacon
    // disappears from tracking at all) and detection speed (how fast a reappearing beacon's
    // estimate reflects reality) are tuned independently.
    const val RESET_SMOOTHING_AFTER_GAP_MILLIS = 2_000L

    const val HYSTERESIS_EXIT_FACTOR = 1.8

    // Consecutive 300ms recomputes the *other* state has to keep winning before inRange
    // actually flips — asymmetric on purpose: entering reacts fairly quickly (a fob just
    // presented), leaving is deliberately slower (a fob held steadily shouldn't blink out
    // on one bad reading) — see BeaconTracking's own doc.
    const val ENTER_CONSECUTIVE_READINGS = 2

    const val EXIT_CONSECUTIVE_READINGS = 6

    const val RSSI_RING_BUFFER_SIZE = 10
}
