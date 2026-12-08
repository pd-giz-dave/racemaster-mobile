package mobile.racemaster.data.mule

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.isActive
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** How long a consumer of the shared scan waits before collecting it again after it failed. */
val SCAN_COLLECT_RETRY_DELAY: Duration = 5.seconds

/**
 * Collects the shared BLE scan for as long as the caller's coroutine is active, collecting it
 * afresh (after [retryDelay]) whenever it fails, so a transient failure in the scan never ends
 * a consumer's detection for good.
 *
 * Every screen and engine that reads the scan used to carry its own copy of this loop. The
 * reason it exists at all: a single upstream failure silently and permanently ended Close Mode's
 * "nearby beacons" list for hours (Count Mode's own pre-fix version of the same collector did the
 * same), recovering only once the operator left and re-entered the screen — which re-created the
 * ViewModel, and so the collector.
 *
 * Failures are logged through [bleConnectionLog] under [tag] — behind the Bluetooth logging
 * toggle, not as a warning, since this is a caught exception from the shared scan, not a confirmed
 * OS/hardware fault, and the point is a persisted trail to look back on afterwards (the logcat
 * copy of the failure that had been in the field was long gone by the time anyone looked).
 *
 * [source] is called again for every attempt, so each gets a fresh flow. Cancellation always
 * propagates; a scan that ends without failing is restarted too, after the same pause. Return from [onItem] with `return@collectScanResiliently` to skip an item.
 */
suspend fun <T> collectScanResiliently(
    tag: String,
    bleConnectionLog: BleConnectionLog,
    retryDelay: Duration = SCAN_COLLECT_RETRY_DELAY,
    source: () -> Flow<T>,
    onItem: suspend (T) -> Unit,
) {
    while (currentCoroutineContext().isActive) {
        try {
            source().collect { onItem(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            bleConnectionLog.log(tag, "failed — retrying: $e")
        }
        // After a failure, and also after the scan simply ending: either way it is restarted, but
        // never in a tight loop.
        delay(retryDelay)
    }
}
