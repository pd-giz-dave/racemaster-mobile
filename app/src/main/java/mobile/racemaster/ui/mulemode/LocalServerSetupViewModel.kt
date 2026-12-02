package mobile.racemaster.ui.mulemode

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import mobile.racemaster.data.localserver.LocalServerRepository
import mobile.racemaster.data.localserver.PairingInfo
import mobile.racemaster.data.settings.SettingsRepository
import mobile.racemaster.di.appContainer

/** Pairing token/address for the web app's WiFi connection — see TODO.md's "Mule mode tweak"
 *  and [LocalServerRepository]'s own doc. Deliberately a separate ViewModel/screen from
 *  [MuleServerSetupViewModel]/[MuleServerSetupScreen]: that one is the unrelated *remote*
 *  server login, a different credential entirely. */
class LocalServerSetupViewModel(
    private val localServerRepository: LocalServerRepository,
    private val settingsRepository: SettingsRepository,
) : ViewModel() {

    val pairingInfo: StateFlow<PairingInfo?> = localServerRepository.pairingInfo
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val localServerOff: StateFlow<Boolean> = settingsRepository.localServerOff
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    fun setLocalServerOff(off: Boolean) {
        viewModelScope.launch { settingsRepository.setLocalServerOff(off) }
    }

    fun regenerateToken() {
        viewModelScope.launch { localServerRepository.regenerateToken() }
    }

    companion object {
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val container = appContainer()
                LocalServerSetupViewModel(container.localServerRepository, container.settingsRepository)
            }
        }
    }
}
