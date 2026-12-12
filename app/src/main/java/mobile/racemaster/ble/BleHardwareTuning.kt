package mobile.racemaster.ble

import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

internal object BleHardwareTuning {
    // See runScanSession.
    val SCAN_SILENCE_RESTART = 30_000.milliseconds

    val SCAN_SILENCE_CHECK_INTERVAL = 5_000.milliseconds

    // Android downgrades an unfiltered scan to opportunistic after 30 minutes (see
    // ScanRestartPolicy); replace it well before that. Each replacement is a brief gap, so not
    // so often that it matters, and 10 minutes also keeps one registration from living long
    // enough to matter to the connect hangs a very long scan session was once blamed for.
    val SCAN_MAX_AGE = 10.minutes

    // How often a silent scan is checked for the start of a stall (it can't announce itself — silence
    // is no result arriving), and how often the raw/forwarded counts are reported to the main process.
    val SCAN_STALL_POLL_INTERVAL = 1_000.milliseconds

    val SCAN_STATS_INTERVAL = 5_000.milliseconds

    val CONNECT_SETTLE_DELAY = 2_000.milliseconds

    val READ_TIMEOUT = 10_000.milliseconds

    val WRITE_TIMEOUT = 10_000.milliseconds

    const val MAX_CONCURRENT_CENTRAL_CONNECTS = 1

    // Increment 5: see preparedWriteOverflowed's own doc. Real ACK writes only exceed MTU by
    // a little ("~244 bytes", per PendingWrite's own doc) — this is a defensive ceiling
    // against a misbehaving/malicious client queueing far more than any legitimate
    // characteristic on this profile ever needs before calling executeWrite, not a tuning
    // knob for real traffic.
    const val MAX_PREPARED_WRITE_QUEUE_BYTES = 256_000

    // observeUntilQuiet's own no-chunk-arrived-yet/quiet-period poll granularity — comfortably
    // finer than the shortest quiet period any caller passes (exchangePeerData's
    // PEER_STREAM_QUIET_PERIOD, 400ms) without polling wastefully often.
    val QUIET_POLL_INTERVAL = 100.milliseconds

    // See PeripheralSyncService's former companion for the identical values/reasoning behind
    // each of these — unchanged by the move, just relocated to wherever the code that reads
    // them now lives.
    val SERVICE_ADD_TIMEOUT = 5_000.milliseconds

    val ADVERTISING_RESTART_SETTLE_DELAY = 300.milliseconds

    val ADVERTISING_START_LIVENESS_TIMEOUT = 5_000.milliseconds

    val IDENTITY_REFRESH_DEBOUNCE = 2_000.milliseconds

    val CHUNK_SEND_TIMEOUT = 8_000.milliseconds

    // --- Stale-state sweep (see BleHardwareService.startStaleStateSweeper and StaleLinkSweep's doc for the field evidence).
    // Every mode runs through this process, so this is what stops connection state building up in any of them.

    /** How often the sweep looks. Cheap (a few list reads), so frequent enough that a stuck link never outlives a few minutes. */
    val STALE_LINK_SWEEP_INTERVAL = 30.seconds

    /**
     * How long an inbound GATT link may carry no traffic at all before it is dropped. Every legitimate link here is busy or
     * short: a visiting Mule is released after 15 s unused, and peer sync talks every few seconds. Dropping a link that was
     * merely quiet costs the other side one reconnect; leaving a dead one costs a slot in the stack's table for hours.
     */
    val STALE_INBOUND_LINK_IDLE = 5.minutes

    /** After asking the stack to drop a link: how long to wait before concluding it did not and rebuilding the GATT server. */
    val STALE_LINK_CANCEL_GRACE = 10.seconds

    /** A rebuild closes the GATT server and stops advertising (the on-air address changes), so never more often than this. */
    val GATT_SERVER_REBUILD_MIN_INTERVAL = 10.minutes

    /**
     * How long a connection kept for reuse after a visit may sit before it is closed. The main process releases a visit's link
     * after 15 s unused and reuses a held one only within seconds, so a minute is generous; without a bound a held link stays
     * open until some later visit happens to dial a different address.
     */
    val HELD_CONNECTION_MAX_AGE = 1.minutes

    /**
     * The longest a connect request may hold the connect gates before the main process is assumed to have forgotten it.
     * A visit that pages through a large backlog is the longest legitimate holder; it is well under this.
     */
    val CONNECT_LEASE_MAX_HOLD = 3.minutes
}
