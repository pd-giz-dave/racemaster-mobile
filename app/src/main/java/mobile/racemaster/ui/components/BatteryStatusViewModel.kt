package mobile.racemaster.ui.components

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import mobile.racemaster.data.battery.BatteryRepository
import mobile.racemaster.data.battery.BatteryStatus
import mobile.racemaster.di.appContainer

/** Thin Compose-lifecycle adapter over [BatteryRepository.status] — the repository itself is
 *  the one doing the actual sampling/rolling-window work, process-lifetime, so re-creating this
 *  ViewModel (navigating away from Setup Device and back) never resets it. */
class BatteryStatusViewModel(batteryRepository: BatteryRepository) : ViewModel() {
    val status: StateFlow<BatteryStatus> =
        batteryRepository.status.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), batteryRepository.status.value)

    companion object {
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer { BatteryStatusViewModel(appContainer().batteryRepository) }
        }
    }
}
