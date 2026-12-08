package mobile.racemaster.util

import android.util.Log
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/**
 * The start/stop lifecycle shared by the background engines (MuleSyncEngine, PeerSyncEngine,
 * BeaconScanEngine): a coroutine scope that is started once, torn down outright on [stop], and
 * can be started again afterwards.
 *
 * Why it is restartable rather than a one-way shutdown: [stop] cancels the scope's Job (cheaper and
 * more thorough than hunting down every loop's own Job), and launching onto a cancelled scope fails
 * immediately — so [stop] also puts a fresh scope in its place, for the service restarting because
 * the operator relaunched the app.
 *
 * Why it carries an uncaught-exception handler: a background engine that talks to arbitrary other
 * phones over BLE must never let a stray exception take down the whole app (the operator could be
 * mid-race on another mode). Individual call sites still catch what they can anticipate; this is the
 * last-resort net.
 *
 * [start] and [stop] are idempotent and report whether they actually changed anything, so an engine
 * only does its own setup / teardown when they return true.
 */
class RestartableScope(
    private val owner: String,
    private val tag: String,
    private val onUncaught: (tag: String, message: String, throwable: Throwable) -> Unit = { t, m, e -> Log.e(t, m, e) },
) {
    /** The handler attached to [scope]; also for any short-lived scope an engine opens while stopping. */
    val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        onUncaught(tag, "Uncaught exception in $owner — swallowed to avoid crashing the app", throwable)
    }

    @Volatile
    private var started = false

    /** The live scope to launch the engine's loops into. Replaced by every [stop], so don't cache it. */
    @Volatile
    var scope: CoroutineScope = newScope()
        private set

    /** True when this call moved it from stopped to started; false when it was already started. */
    @Synchronized
    fun start(): Boolean {
        if (started) return false
        started = true
        return true
    }

    /** True when this call moved it from started to stopped, cancelling every coroutine launched
     *  into the old scope; false when it was already stopped. */
    @Synchronized
    fun stop(): Boolean {
        if (!started) return false
        started = false
        scope.cancel()
        scope = newScope()
        return true
    }

    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)
}
