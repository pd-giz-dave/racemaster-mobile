package mobile.racemaster.appupdate

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import mobile.racemaster.di.appContainer

/** Thin bridge between [UpdateControl] and the process-wide [AppUpdateRepository], whose state outlives any screen. */
class AppUpdateViewModel(private val repository: AppUpdateRepository) : ViewModel() {
    val state: StateFlow<AppUpdateState> = repository.state

    fun check() {
        viewModelScope.launch { repository.check() }
    }

    fun download() = repository.download()

    companion object {
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer { AppUpdateViewModel(appContainer().appUpdateRepository) }
        }
    }
}
