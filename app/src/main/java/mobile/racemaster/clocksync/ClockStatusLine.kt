package mobile.racemaster.clocksync

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.text.TextStyle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel

/**
 * "Clock synced to the server, +/-40 ms (2 min ago)", or an honest statement that it is not (see [ClockSyncPolicy.describe]).
 * Never blocks anything: a phone with no signal is still useful, it just must not claim an accuracy it does not have.
 * Shown in red when the clock is not good enough for the 1 s target. With [detailed] (Options) it also says what the
 * correction is doing to the phone's own clock.
 */
@Composable
fun ClockStatusLine(
    detailed: Boolean = false,
    style: TextStyle? = null,
    viewModel: ClockStatusViewModel = viewModel(),
) {
    val status by viewModel.status.collectAsStateWithLifecycle()
    val lineStyle = style ?: MaterialTheme.typography.bodySmall
    val color = if (status is ClockStatus.Synced) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error
    Column {
        Text(ClockSyncPolicy.describe(status), style = lineStyle, color = color)
        if (detailed) {
            val offset = when (val s = status) {
                ClockStatus.Unsynced -> null
                is ClockStatus.Synced -> s.offsetMs
                is ClockStatus.Stale -> s.offsetMs
            }
            if (offset != null) {
                Text("The phone's own clock is ${"%.1f".format(kotlin.math.abs(offset) / 1000.0)} s " +
                    (if (offset > 0) "behind" else "ahead of") + " the server; the app corrects for it.", style = lineStyle)
            }
        }
    }
}
