package mobile.racemaster.ui.components

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import mobile.racemaster.data.mule.BluetoothStateRepository
import mobile.racemaster.di.applicationContext
import mobile.racemaster.di.appContainer
import mobile.racemaster.util.restartApp

/** Bundles [BluetoothStateRepository.bleWedgedWarning] with its own session-local snooze —
 *  mirrors [mobile.racemaster.ui.countmode.CountModeViewModel]'s own
 *  `walkedAwaySnoozedUntilMillis` pattern (a re-ask SNOOZE, not a one-shot-per-episode
 *  suppression: if "Stay" silently meant never asking again this session, a genuinely still-
 *  wedged radio would go right back to being invisible). Composed once, like
 *  [AppBannerViewModel] (see its own doc), from [BleWedgedWarningDialog] in [mobile.racemaster.MainActivity]
 *  — outside RacemasterNavHost's back stack — so this fires regardless of which screen is open
 *  when the wedge is detected, with no per-screen wiring needed. */
class BleWedgedWarningViewModel(
    private val bluetoothStateRepository: BluetoothStateRepository,
    private val applicationContext: Context,
) : ViewModel() {

    // A plain re-check ticker, not a reactive combine against the raw warning flow alone —
    // MutableStateFlow conflates equal values, so the watchdog re-asserting the same still-
    // wedged message on every one of its own ticks never re-emits downstream; without a ticker
    // of its own, a snooze's expiry (a pure wall-clock event) would never actually get noticed.
    @Volatile
    private var snoozedUntilMillis = 0L

    val warning: StateFlow<String?> = combine(bluetoothStateRepository.bleWedgedWarning, snoozeRecheckTicker()) { warning, _ ->
        warning?.takeIf { System.currentTimeMillis() >= snoozedUntilMillis }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Operator declined — asked again after [SNOOZE_MILLIS] if the radio's still wedged by
     *  then, same reasoning as [warning]'s own doc. */
    fun stay() {
        snoozedUntilMillis = System.currentTimeMillis() + SNOOZE_MILLIS
    }

    fun restartNow() {
        applicationContext.restartApp()
    }

    companion object {
        private const val SNOOZE_MILLIS = 120_000L
        private const val SNOOZE_RECHECK_INTERVAL_MILLIS = 5_000L

        private fun snoozeRecheckTicker(): Flow<Unit> = flow {
            while (true) {
                emit(Unit)
                delay(SNOOZE_RECHECK_INTERVAL_MILLIS)
            }
        }

        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                BleWedgedWarningViewModel(appContainer().bluetoothStateRepository, applicationContext())
            }
        }
    }
}
