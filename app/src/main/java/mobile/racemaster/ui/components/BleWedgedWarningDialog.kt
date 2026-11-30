package mobile.racemaster.ui.components

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import mobile.racemaster.util.withClickSound

/** Composed once in [mobile.racemaster.MainActivity], alongside [AppBanner] — see
 *  [BleWedgedWarningViewModel]'s own doc for why there, not per-screen. Pops up unprompted, the
 *  same way Count Mode's own "Left the pen?" dialog does, rather than a passive status line —
 *  direct instruction, since a plain passively-displayed timestamp ("Last BT transaction") had
 *  already proven easy for an operator to not notice in time during the live field incident this
 *  exists to catch. This dialog doubles as the confirm step for "Restart app now" itself — no
 *  second, nested confirmation — since popping up at all already is the confirmation. */
@Composable
fun BleWedgedWarningDialog(viewModel: BleWedgedWarningViewModel = viewModel(factory = BleWedgedWarningViewModel.Factory)) {
    val warning by viewModel.warning.collectAsStateWithLifecycle()
    warning?.let { message ->
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Bluetooth may be stuck") },
            text = { Text(message) },
            confirmButton = {
                Button(onClick = withClickSound { viewModel.restartNow() }) { Text("Restart app now") }
            },
            dismissButton = {
                OutlinedButton(onClick = withClickSound { viewModel.stay() }) { Text("Stay") }
            },
        )
    }
}
