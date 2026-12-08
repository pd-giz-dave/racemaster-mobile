package mobile.racemaster.ble

import kotlin.time.Duration.Companion.seconds

/** Tuning shared by both ends of the BLE connect path (the main process's MulePullClient and the
 *  :ble process's BleHardwareService), which used to each carry their own copy of these values. */
internal object BleTuning {
    /**
     * How long the native connect to a peer may take before the dial is given up.
     *
     * Measured over a night's soak on three Galaxy Xcover 4 phones (Android 9): a successful fresh
     * connect takes a median of ~1.4s (the logged ~3.4s includes a fixed 2s settle delay), while a
     * dial to an address the peer has already abandoned never completes and ran to the full timeout
     * plus ~5s of teardown before it was reported — 15s of one connect slot per dead dial, 40-130
     * of them an hour once the failures snowballed. Because a peer's address changes after every
     * connection it takes, retrying promptly (the retry picks up the newer address the scan has
     * seen) beats waiting on one dial. 6s keeps ~90% of the slowest successful connects seen.
     */
    val NATIVE_CONNECT_TIMEOUT = 6.seconds

    /**
     * How often every gate loop re-checks whether the Bluetooth radio is on (Mule's and the peer
     * engine's and the beacon scan's "Bluetooth is off, stop and wait" loops, and the Bluetooth
     * state repository's own poll). They used to each carry a copy of 3s; keeping them in step
     * means a radio toggle is noticed by all of them within the same tick.
     */
    val RADIO_STATE_POLL_INTERVAL = 3.seconds

    /**
     * Backoff before a shared scan subscription is retried after it failed (see the scan flow's
     * retryWhen in [mobile.racemaster.mule.MulePullClient] and BleHardwareService.scanStart). Long
     * enough that a genuinely-off radio doesn't spin-retry pointlessly fast (no caller needs
     * faster recovery than this — every gate loop that triggers a fresh subscription already
     * polls [RADIO_STATE_POLL_INTERVAL]), short enough that turning Bluetooth back on recovers
     * scanning within a couple of ticks rather than feeling stuck.
     */
    val SCAN_RETRY_DELAY = 3.seconds

    /**
     * Longest a single scan session is left running before it is torn down and restarted (Mule
     * sync, and the Beacon Programmer's own scan). Picked as a first experiment, not a tuned final
     * value — short enough that an unbounded scan session (and whatever it's doing to this phone's
     * radio/controller over time) never gets anywhere near the 22-minute/23K-callback state that
     * correlated with repeated discoverServices() hangs, long enough that restarting the scan
     * itself (a brief gap where nothing is heard) isn't a significant fraction of normal operation.
     * Same underlying Kable/Android scan-degradation issue, same fix, in both places. Revisit with
     * real data once this either clears the hangs or doesn't.
     */
    val SCAN_SESSION_REFRESH_INTERVAL = 90.seconds

    /**
     * The BLE maximum, requested for every GATT connection (Mule peers and the beacon fob alike;
     * the stack negotiates down — the fob, for one, asks for 256 itself and settles at 256 whatever
     * is requested here). For Mule, DeviceInfo must arrive in ONE read response (MTU − 1 bytes):
     * anything longer falls back to Android's multi-fragment "read blob" reassembly, which corrupts
     * the value on some chipsets (see MulePullClient.readDeviceInfoOnce). At 247 a DeviceInfo
     * carrying a full dated race label plus a progressGeneratedAt came to ~251 bytes and failed
     * every read with a JsonDecodingException (confirmed in the field); 517 covers the longest
     * possible one (64-char label, long device name) with room to spare. Notification chunks stay
     * capped by MuleGattProfile.MAX_SAFE_CHUNK_SIZE_BYTES regardless.
     */
    const val REQUESTED_MTU = 517
}
