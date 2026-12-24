package mobile.racemaster.clocksync

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn

/** Re-reads [AppClock.status] every 5 s so the age and growing uncertainty on screen keep moving
 *  between pings. Unlike the battery status there is no repository: the clock is a process-wide object. */
class ClockStatusViewModel : ViewModel() {
    val status: StateFlow<ClockStatus> = flow {
        while (true) {
            emit(AppClock.status())
            delay(REFRESH_MILLIS)
        }
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AppClock.status())

    private companion object {
        const val REFRESH_MILLIS = 5_000L
    }
}
