package mobile.racemaster.battery

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import mobile.racemaster.clocksync.AppClock

/** TODO.md's "More Tweaks" battery item: not Android's own battery-health code (unreliable,
 *  almost always "Good"/"Unknown" on real hardware), but a capacity-based estimate — this fleet
 *  is secondhand Samsung XCover4 phones with unknown battery history, and the operator wants to
 *  know whether a given one's battery is actually degraded enough to replace, plus a live
 *  estimate of how much longer it'll last this session.
 *
 *  [currentLevelPercent]/[healthPercent]/[estimatedFullCapacityMAh] are recomputed fresh on
 *  every sample — no rolling state needed, since [BatteryManager]'s own properties already
 *  report the battery's current condition directly. [estimatedHoursRemaining] is the one that
 *  actually needs history: see [sampleOnce]'s own doc for the rolling window it's drawn from.
 *
 *  The rated capacity [healthPercent] is computed against comes from [BatteryCapacityDatabase],
 *  keyed on this phone's own [Build.MODEL] — see that object's own doc for why a per-model table
 *  (not a single hardcoded constant) once the fleet grew beyond one phone model, and why it's a
 *  hand-maintained table rather than anything fetched live. */
class BatteryStatus(
    val currentLevelPercent: Int? = null,
    val healthPercent: Int? = null,
    val estimatedFullCapacityMAh: Int? = null,
    // Null exactly when healthPercent is — this phone's own BatteryCapacityDatabase entry, for
    // BatteryStatusLine's own "of rated Xmah" wording (see that composable) — carried here rather
    // than read straight off Build.MODEL in the UI layer, since the UI shouldn't need to know
    // where the number came from.
    val ratedCapacityMAh: Int? = null,
    val isCharging: Boolean = false,
    val estimatedHoursRemaining: Double? = null,
)

/** Self-driving, process-lifetime, like [mobile.racemaster.platformstatus.BleConnectionLog]'s own
 *  `init { writeScope.launch {...} }` — sampling runs for as long as this repository (a
 *  [mobile.racemaster.di.AppContainer] lazy val, so the whole process) lives, not just while
 *  Setup Device happens to be on screen, since "a rolling estimate while the app is running"
 *  means the whole session. */
class BatteryRepository(private val context: Context) {
    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e(TAG, "Uncaught exception sampling battery state — swallowed to avoid crashing the app", throwable)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + exceptionHandler)

    // See sampleOnce's own doc for what this window is for and how it's maintained.
    @Volatile
    private var samples: List<BatterySample> = emptyList()

    private val statusFlow = MutableStateFlow(BatteryStatus())
    val status: StateFlow<BatteryStatus> = statusFlow.asStateFlow()

    init {
        scope.launch {
            while (isActive) {
                sampleOnce()
                delay(SAMPLE_INTERVAL_MILLIS)
            }
        }
    }

    /** [BatteryManager.BATTERY_PROPERTY_CAPACITY]/[BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER]
     *  (both available since API 21, well within minSdk 26, no permission needed) give this
     *  device's own current level % and remaining charge in µAh — `chargeCounterUAh ÷
     *  (capacityPercent / 100.0)` is an estimate of the battery's actual FULL capacity right now,
     *  comparable against this phone's own [BatteryCapacityDatabase] entry as a health %. Either
     *  property reads back negative on hardware that doesn't support it — left `null` in
     *  [BatteryStatus] rather than computing a number from a sentinel. A model missing from
     *  [BatteryCapacityDatabase] behaves the same way — `null`, not a guess borrowed from some
     *  other phone's rated capacity.
     *
     *  [estimatedHoursRemaining] needs actual history, not a single read: [samples] is a rolling
     *  window of (timestamp, charge-counter) pairs, capped via `takeLast` the same way
     *  [mobile.racemaster.platformstatus.BluetoothStateRepository.ConnectHealth]'s own rolling window
     *  is — appended to on every sample while discharging, and the whole thing dropped outright
     *  the moment charging starts (a window straddling both directions would produce a
     *  meaningless rate). Once it spans at least [MIN_WINDOW_SPAN_MILLIS] with 2+ samples, the
     *  oldest-vs-newest delta over elapsed time gives a drain rate, and dividing the latest
     *  charge-counter reading by that rate projects hours remaining. Below that span, the
     *  estimate stays `null` ("gathering data…" to the operator) rather than an early, noisy
     *  number computed from barely any history at all. */
    private fun sampleOnce() {
        val manager = context.getSystemService(BatteryManager::class.java)
        val levelPercent = manager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it >= 0 }
        val chargeCounterUAh = manager?.getLongProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)?.takeIf { it >= 0 }
        val charging = isCharging()

        val estimatedFullCapacityUAh = if (levelPercent != null && levelPercent > 0 && chargeCounterUAh != null) {
            (chargeCounterUAh / (levelPercent / 100.0)).toLong()
        } else {
            null
        }
        val ratedCapacityUAh = BatteryCapacityDatabase.ratedCapacityUAhFor(Build.MODEL)
        val healthPercent = if (estimatedFullCapacityUAh != null && ratedCapacityUAh != null) {
            (estimatedFullCapacityUAh * 100.0 / ratedCapacityUAh).toInt()
        } else {
            null
        }

        if (charging || chargeCounterUAh == null) {
            samples = emptyList()
        } else {
            samples = (samples + BatterySample(AppClock.nowMillis(), chargeCounterUAh)).takeLast(SAMPLE_WINDOW)
        }
        val estimatedHoursRemaining = if (charging) null else estimatedHoursRemaining(samples)

        statusFlow.value = BatteryStatus(
            currentLevelPercent = levelPercent,
            healthPercent = healthPercent,
            estimatedFullCapacityMAh = estimatedFullCapacityUAh?.let { (it / 1000).toInt() },
            ratedCapacityMAh = ratedCapacityUAh?.let { (it / 1000).toInt() },
            isCharging = charging,
            estimatedHoursRemaining = estimatedHoursRemaining,
        )
    }

    /** No-permission sticky-intent peek — the classic way to read the battery broadcast's
     *  current extras synchronously without actually registering a persistent receiver (passing
     *  a null receiver here returns the last sticky [Intent.ACTION_BATTERY_CHANGED] immediately
     *  rather than registering anything). */
    private fun isCharging(): Boolean {
        val status = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        return status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
    }

    private companion object {
        const val TAG = "BatteryRepository"
        const val SAMPLE_INTERVAL_MILLIS = 60_000L
        const val SAMPLE_WINDOW = 30
    }
}

private data class BatterySample(val atMillis: Long, val chargeCounterUAh: Long)

private fun estimatedHoursRemaining(samples: List<BatterySample>): Double? {
    val oldest = samples.firstOrNull() ?: return null
    val newest = samples.lastOrNull() ?: return null
    val elapsedMillis = newest.atMillis - oldest.atMillis
    if (elapsedMillis < MIN_WINDOW_SPAN_MILLIS) return null
    val drainedUAh = oldest.chargeCounterUAh - newest.chargeCounterUAh
    if (drainedUAh <= 0) return null
    val drainRatePerMilli = drainedUAh.toDouble() / elapsedMillis
    return newest.chargeCounterUAh / drainRatePerMilli / 3_600_000.0
}

private const val MIN_WINDOW_SPAN_MILLIS = 5 * 60_000L
