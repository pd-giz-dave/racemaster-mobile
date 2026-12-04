package mobile.racemaster.ui.components

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.flow.StateFlow
import mobile.racemaster.data.mule.BluetoothStateRepository
import mobile.racemaster.di.appContainer

/** Composed once in [mobile.racemaster.MainActivity], the same place the old BLE-wedge confirm
 *  dialog (removed) used to live — see [BluetoothStateRepository.bleAutoRecoveryCount]'s own doc for
 *  why this replaced it: Increment 4 of the BLE-subprocess-isolation plan made recovery from a
 *  wedged `:ble` subprocess automatic (a self-destruct + rebind, with no operator action
 *  possible or needed), so there's nothing left to confirm — only a passive record that it
 *  happened, in case a session doing this often is itself a signal worth an operator noticing.
 *  Renders nothing at all while the count is 0 (the overwhelmingly common case), matching
 *  [BtPollingStatusLine]'s own "only show real signal" shape rather than reserving space for a
 *  line that's usually empty. */
@Composable
fun BleAutoRecoveryStatusLine(
    modifier: Modifier = Modifier,
    viewModel: BleAutoRecoveryStatusViewModel = viewModel(factory = BleAutoRecoveryStatusViewModel.Factory),
) {
    val count by viewModel.bleAutoRecoveryCount.collectAsStateWithLifecycle()
    if (count > 0) {
        Text(
            "BLE auto-recovered $count time${if (count == 1) "" else "s"} this session",
            style = MaterialTheme.typography.labelMedium,
            modifier = modifier,
        )
    }
}

class BleAutoRecoveryStatusViewModel(bluetoothStateRepository: BluetoothStateRepository) : ViewModel() {
    val bleAutoRecoveryCount: StateFlow<Int> = bluetoothStateRepository.bleAutoRecoveryCount

    companion object {
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer { BleAutoRecoveryStatusViewModel(appContainer().bluetoothStateRepository) }
        }
    }
}
