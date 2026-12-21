package mobile.racemaster.serverstatus

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.flow.StateFlow
import mobile.racemaster.di.appContainer
import mobile.racemaster.settings.SettingsRepository

/** AppBanner is composed once, outside RacemasterNavHost's back stack (see MainActivity), so
 *  this ViewModel's polling naturally runs for the whole app session regardless of which
 *  screen is showing — exactly what's needed for an always-visible header status. */
class AppBannerViewModel(
    serverStatusRepository: ServerStatusRepository,
    settingsRepository: SettingsRepository,
) : ViewModel() {

    // PAUSED (the operator has turned server sync off from Mule Mode) comes from the repository itself, which stops
    // polling the server while it is on — see ServerStatusRepository.startPolling. UNKNOWN (no server configured at
    // all) is left alone: there is nothing to pause yet.
    val serverStatus: StateFlow<ServerStatusState> = serverStatusRepository.state

    init {
        serverStatusRepository.startPolling(
            viewModelScope,
            settingsRepository.serverBaseUrl,
            settingsRepository.authToken,
            settingsRepository.authUsername,
            settingsRepository.serverSyncOff,
        )
    }

    companion object {
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val container = appContainer()
                AppBannerViewModel(container.serverStatusRepository, container.settingsRepository)
            }
        }
    }
}
