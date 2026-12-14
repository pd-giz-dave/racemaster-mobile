package mobile.racemaster.platformstatus

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import kotlinx.coroutines.delay
import kotlin.time.Duration

/** The three calls a Bluetooth adapter reset needs, split out so [BluetoothAdapterResetter]'s sequencing can be tested
 *  against a fake adapter that takes "several seconds" to change state like the real one does. */
interface AdapterControl {
    /** A [BluetoothAdapter] `STATE_*` constant. */
    fun state(): Int

    /** Asks the OS to turn the adapter off. Returns false if the request was refused (Android 13+ no longer lets an app
     *  do this; before that, a missing permission). True only means the request was accepted: the adapter then takes
     *  several seconds to actually reach `STATE_OFF`. */
    fun disable(): Boolean

    /** The same for turning it on. */
    fun enable(): Boolean
}

@SuppressLint("MissingPermission") // BLUETOOTH_CONNECT/BLUETOOTH_ADMIN are declared; a revoked grant is caught as a refusal below.
class AndroidAdapterControl(context: Context) : AdapterControl {
    private val adapter: BluetoothAdapter? = context.getSystemService(BluetoothManager::class.java)?.adapter

    override fun state(): Int = adapter?.state ?: BluetoothAdapter.STATE_OFF

    @Suppress("DEPRECATION") // deprecated in 33 because apps may no longer do this; on those versions it returns false, which we handle.
    override fun disable(): Boolean = try {
        adapter?.disable() ?: false
    } catch (_: SecurityException) {
        false
    }

    @Suppress("DEPRECATION")
    override fun enable(): Boolean = try {
        adapter?.enable() ?: false
    } catch (_: SecurityException) {
        false
    }
}

enum class AdapterResetOutcome {
    /** Off then back on, both confirmed. */
    RESET,

    /** The OS refused the turn-off request, nothing was changed. */
    REFUSED,

    /** The turn-off was accepted but the adapter never reached OFF; a turn-on was requested anyway so it isn't left half-off. */
    OFF_TIMED_OUT,

    /** The adapter went off but did not come back on in time (turn-on requests were repeated until the timeout). */
    ON_TIMED_OUT,
}

/** [waitedOffMillis]/[waitedOnMillis] are how long each confirmation took (counted in polls, so approximate). */
data class AdapterResetResult(val outcome: AdapterResetOutcome, val waitedOffMillis: Long = 0, val waitedOnMillis: Long = 0)

/**
 * Switches the Bluetooth adapter off and back on, the same as doing it from the connection settings — which, field-measured
 * on "zingy-brook" (2026-12-14), cleared a Bluetooth-stack wedge that eight hours of `:ble` subprocess restarts did not:
 * every pull's CONTROL write hung while the DeviceInfo read before it worked.
 *
 * Both directions are asynchronous and slow (several seconds each, per the same manual toggle), so this requests the change
 * and then polls the adapter state until the OS confirms it, rather than assuming `disable()`/`enable()` took effect.
 * `enable()` is re-issued while the adapter sits in OFF, because a request made while it is still turning off can be ignored.
 * It never gives up while the adapter is off: a reset that left Bluetooth off would be worse than the wedge it answers.
 *
 * Suspends for up to [PlatformStatusTuning.ADAPTER_OFF_TIMEOUT] + [PlatformStatusTuning.ADAPTER_ON_TIMEOUT].
 */
class BluetoothAdapterResetter(private val control: AdapterControl) {
    suspend fun reset(): AdapterResetResult {
        var waitedOff = 0L
        if (control.state() != BluetoothAdapter.STATE_OFF) {
            if (!control.disable()) return AdapterResetResult(AdapterResetOutcome.REFUSED)
            waitedOff = awaitState(BluetoothAdapter.STATE_OFF, PlatformStatusTuning.ADAPTER_OFF_TIMEOUT) ?: run {
                control.enable()
                return AdapterResetResult(AdapterResetOutcome.OFF_TIMED_OUT, PlatformStatusTuning.ADAPTER_OFF_TIMEOUT.inWholeMilliseconds)
            }
        }
        var waitedOn = 0L
        var sinceEnable = Duration.INFINITE
        val poll = PlatformStatusTuning.ADAPTER_POLL_INTERVAL
        while (waitedOn < PlatformStatusTuning.ADAPTER_ON_TIMEOUT.inWholeMilliseconds) {
            if (control.state() == BluetoothAdapter.STATE_ON) {
                return AdapterResetResult(AdapterResetOutcome.RESET, waitedOff, waitedOn)
            }
            if (control.state() == BluetoothAdapter.STATE_OFF && sinceEnable >= PlatformStatusTuning.ADAPTER_ENABLE_RETRY_INTERVAL) {
                control.enable()
                sinceEnable = Duration.ZERO
            }
            delay(poll)
            waitedOn += poll.inWholeMilliseconds
            sinceEnable += poll
        }
        return AdapterResetResult(AdapterResetOutcome.ON_TIMED_OUT, waitedOff, waitedOn)
    }

    /** Polls until the adapter is in [target]; the time waited in ms, or null on timeout. */
    private suspend fun awaitState(target: Int, timeout: Duration): Long? {
        var waited = 0L
        while (waited < timeout.inWholeMilliseconds) {
            if (control.state() == target) return waited
            delay(PlatformStatusTuning.ADAPTER_POLL_INTERVAL)
            waited += PlatformStatusTuning.ADAPTER_POLL_INTERVAL.inWholeMilliseconds
        }
        return if (control.state() == target) waited else null
    }
}
