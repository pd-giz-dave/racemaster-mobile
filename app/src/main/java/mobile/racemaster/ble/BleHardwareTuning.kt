package mobile.racemaster.ble

import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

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
}
