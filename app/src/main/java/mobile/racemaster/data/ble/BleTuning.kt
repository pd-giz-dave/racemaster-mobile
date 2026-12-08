package mobile.racemaster.data.ble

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
}
