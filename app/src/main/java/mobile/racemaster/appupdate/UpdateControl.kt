package mobile.racemaster.appupdate

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import mobile.racemaster.BuildConfig
import mobile.racemaster.serversync.AppBuildInfo
import mobile.racemaster.serversync.AppWhatsNewResponse
import mobile.racemaster.util.isActiveNetworkMetered
import mobile.racemaster.util.withClickSound

/**
 * The update status and its buttons, used by Setup Options (always shown, with a manual "Check for update") and by the
 * Mode Picker (shown only when there is something to act on: [alwaysShow] false). It is deliberately not on the Time, Bibs,
 * Count, Close or Mule screens: installing restarts the app and stops Bluetooth, so it must never open over a recording screen.
 *
 * Nothing is downloaded until the user taps the confirm button in the dialog (an APK is about 20 MB), and nothing is installed
 * until they tap Install and then confirm in Android's own installer.
 */
@Composable
fun UpdateControl(
    alwaysShow: Boolean,
    modifier: Modifier = Modifier,
    viewModel: AppUpdateViewModel = viewModel(factory = AppUpdateViewModel.Factory),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var showDialog by remember { mutableStateOf(false) }
    var needsInstallPermission by remember { mutableStateOf(false) }

    val actionable = state is AppUpdateState.Available || state is AppUpdateState.Downloading ||
        state is AppUpdateState.Ready || state is AppUpdateState.Failed
    if (!alwaysShow && !actionable) return

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Software update", style = MaterialTheme.typography.titleMedium)
        Text(statusLine(state), style = MaterialTheme.typography.bodySmall)
        when (val s = state) {
            is AppUpdateState.Downloading -> LinearProgressIndicator(
                progress = { (s.bytes.toFloat() / s.build.size.coerceAtLeast(1)).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
            )
            is AppUpdateState.Available -> Button(onClick = withClickSound { showDialog = true }) { Text("Review update") }
            is AppUpdateState.Ready -> {
                Button(onClick = withClickSound {
                    if (context.canInstallApks()) context.startActivity(context.installIntent(s.file))
                    else { needsInstallPermission = true; context.startActivity(context.allowInstallIntent()) }
                }) { Text("Install v${s.build.versionName} (restarts the app)") }
                if (needsInstallPermission) {
                    Text(
                        "Android needs your permission first: allow installs from this app in the screen that just opened, go back, then tap Install again.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            else -> Unit
        }
        if (alwaysShow && state !is AppUpdateState.Checking && state !is AppUpdateState.Downloading) {
            OutlinedButton(onClick = withClickSound { viewModel.check() }) { Text("Check for update") }
        }
    }

    val available = state as? AppUpdateState.Available
    if (showDialog && available != null) {
        UpdateDialog(
            build = available.build,
            notes = available.notes,
            metered = remember { isActiveNetworkMetered(context) },
            onDownload = { showDialog = false; viewModel.download() },
            onDismiss = { showDialog = false },
        )
    } else if (showDialog) {
        showDialog = false
    }
}

private fun statusLine(state: AppUpdateState): String = when (state) {
    AppUpdateState.Idle -> "Not checked yet (v${BuildConfig.VERSION_NAME} installed)."
    AppUpdateState.Checking -> "Checking the server…"
    is AppUpdateState.UpToDate -> "Up to date (v${state.versionName})."
    is AppUpdateState.NoBuild -> "The server has no ${state.variant} build published, so there is nothing to update to."
    is AppUpdateState.Available -> "v${state.build.versionName} is available (installed: v${BuildConfig.VERSION_NAME})."
    is AppUpdateState.Downloading ->
        "Downloading v${state.build.versionName}: ${AppUpdatePolicy.formatSize(state.bytes)} of ${AppUpdatePolicy.formatSize(state.build.size)}"
    is AppUpdateState.Ready -> "v${state.build.versionName} is downloaded and checked, ready to install."
    is AppUpdateState.Failed -> "Update failed: ${state.message}"
}

@Composable
private fun UpdateDialog(
    build: AppBuildInfo,
    notes: AppWhatsNewResponse?,
    metered: Boolean,
    onDownload: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Update to v${build.versionName}") },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("Installed: v${BuildConfig.VERSION_NAME}. Download size: ${AppUpdatePolicy.formatSize(build.size)}.")
                if (metered) {
                    Text(
                        "This connection is metered (mobile data or a limited WiFi), so the download will use up that much of the data plan.",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Text(
                    "Installing restarts the app: Bluetooth, the Mule and peer sync and any timing in progress stop. Do not install in the middle of a race.",
                )
                Text("What's new", style = MaterialTheme.typography.titleSmall)
                when {
                    notes == null -> Text("The server has no release notes for this version, or they could not be fetched.")
                    notes.entries.isEmpty() -> Text("The server's notes list nothing between v${BuildConfig.VERSION_NAME} and v${build.versionName}.")
                    else -> {
                        if (!notes.fromKnown) Text("The notes only go back so far: older changes than these are not listed.")
                        notes.entries.forEach { entry ->
                            Text("v${entry.version}", style = MaterialTheme.typography.titleSmall)
                            entry.highlights.forEach { Text("•  $it", style = MaterialTheme.typography.bodySmall) }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = withClickSound(onDownload)) { Text("Download (${AppUpdatePolicy.formatSize(build.size)})") } },
        dismissButton = { TextButton(onClick = withClickSound(onDismiss)) { Text("Not now") } },
    )
}
