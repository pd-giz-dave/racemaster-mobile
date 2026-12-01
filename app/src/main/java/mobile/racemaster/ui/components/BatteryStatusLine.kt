package mobile.racemaster.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.text.TextStyle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel

/** Read-only — unlike [KeepScreenOnStatus]/[BluetoothPermissionStatus], there's nothing for the
 *  operator to grant or revoke here, just two facts to judge by eye the same way every other
 *  "last X"/status line in this app already works. See [mobile.racemaster.data.battery.BatteryRepository]'s
 *  own doc for where the numbers come from. */
@Composable
fun BatteryStatusLine(
    viewModel: BatteryStatusViewModel = viewModel(factory = BatteryStatusViewModel.Factory),
    // False for Mode Picker's own feedback card (RaceProgressSummary/ReducedRaceSummary) — that
    // card is about THIS race, not phone upkeep, so only the run-time line (directly useful
    // mid-race: "will this phone last the rest of it") belongs there, not the health/capacity
    // line, which stays Setup Device-only alongside the rest of this app's device-health rows.
    showHealth: Boolean = true,
    style: TextStyle? = null,
) {
    val status by viewModel.status.collectAsStateWithLifecycle()
    val lineStyle = style ?: MaterialTheme.typography.bodySmall
    Column {
        if (showHealth) {
            val healthText = if (status.healthPercent != null && status.estimatedFullCapacityMAh != null && status.ratedCapacityMAh != null) {
                "health ${status.healthPercent}% (est. full ${status.estimatedFullCapacityMAh}mAh of rated ${status.ratedCapacityMAh}mAh)"
            } else {
                "health not available on this device"
            }
            Text(
                "Battery: ${status.currentLevelPercent?.let { "$it%" } ?: "unknown"} — $healthText",
                style = lineStyle,
            )
        }
        val runtimeText = when {
            status.isCharging -> "charging"
            status.estimatedHoursRemaining != null -> "%.1fh remaining".format(status.estimatedHoursRemaining)
            else -> "gathering data…"
        }
        Text("Estimated run time: $runtimeText", style = lineStyle)
    }
}
