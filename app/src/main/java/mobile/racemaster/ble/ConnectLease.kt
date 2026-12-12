package mobile.racemaster.ble

import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore

/**
 * One central `connect()` request's claim on [BleHardwareService]'s two connect gates: the
 * app-wide single-permit [Semaphore] and the per-address [Mutex].
 *
 * Those gates can't be held by a plain `withPermit { withLock { … } }` block the way they were
 * before the BLE subprocess existed: a connect and the reads/writes that follow it are now
 * separate IPC round trips, so the gates are taken in `connect` and given back in a *later*
 * `disconnect`/`cancelConnection` call from the main process. That made them leak whenever the
 * main process gave up on a connect while the subprocess was still working on it — it timed out
 * (its own bound is on the whole call, which includes waiting for the permit, the native connect,
 * the settle delay and MTU negotiation, so a slow-but-successful connect lost the race), or its
 * coroutine was cancelled for any other reason. The subprocess would then finish acquiring both
 * gates for a request nobody was waiting on any more, and nothing would ever release them: every
 * later connect queued behind the leaked permit and timed out at exactly the main side's bound,
 * until the whole `:ble` process was killed (field-observed: 9 such episodes in 6 hours on one
 * Mule, each ~3 minutes of nothing reaching the web app). Releasing by address from
 * `cancelConnection` was just as unsafe the other way round — it released a permit the request
 * had never been given if it was still queued, over-releasing the semaphore so two connects ran
 * at once.
 *
 * This records exactly which gates this one request actually holds, so [release] gives back only
 * those, only once, from whichever of the four places ends a connect (its own coroutine on
 * failure/cancellation, `abandonConnect`, `disconnect`, `cancelConnection`).
 */
internal class ConnectLease(
    val address: String,
    private val semaphore: Semaphore,
    private val mutex: Mutex,
) {
    /** The coroutine running this request's connect, so an abandon can cancel it. */
    @Volatile var job: Job? = null

    /** When the request was made, so a lease the main process never ended can be found by age. */
    val createdAtMillis: Long = System.currentTimeMillis()

    private var semaphoreHeld = false
    private var mutexHeld = false

    /** Takes the app-wide permit, then this address's lock, recording each only once actually
     *  held — a cancellation while queued on either leaves nothing recorded (and nothing taken),
     *  so [release] after it is correctly a no-op for that gate. */
    suspend fun acquire() {
        semaphore.acquire()
        markSemaphoreHeld()
        mutex.lock()
        markMutexHeld()
    }

    @Synchronized private fun markSemaphoreHeld() { semaphoreHeld = true }

    @Synchronized private fun markMutexHeld() { mutexHeld = true }

    /** True while this request holds the address's lock — i.e. it, and no other request, owns
     *  whatever native connection exists for [address], so it's the one entitled to tear it down. */
    @Synchronized fun ownsAddress(): Boolean = mutexHeld

    @Synchronized fun holdsAnything(): Boolean = semaphoreHeld || mutexHeld

    /** Gives back whatever is still held, address lock before the permit (reverse of
     *  [acquire]). Idempotent: a second call, or a call on a lease that never got either gate,
     *  releases nothing. */
    @Synchronized fun release() {
        if (mutexHeld) {
            mutexHeld = false
            mutex.unlock()
        }
        if (semaphoreHeld) {
            semaphoreHeld = false
            semaphore.release()
        }
    }
}
