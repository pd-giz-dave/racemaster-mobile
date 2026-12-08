package mobile.racemaster.localserver

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import mobile.racemaster.serversync.MuleServerSetupScreen
import mobile.racemaster.uikit.ScreenTopBar
import mobile.racemaster.util.withClickSound

/** TODO.md's "Mule mode tweak" — what an operator reads off this phone and types into the
 *  racemaster web app once, to connect over the dongle-provided WiFi instead of Bluetooth.
 *  Reached from Setup Device's own "Connect to Web App via WiFi" button, kept separate from
 *  [MuleServerSetupScreen] (the unrelated remote-server login). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LocalServerSetupScreen(
    onDone: () -> Unit,
    onHome: () -> Unit,
    viewModel: LocalServerSetupViewModel = viewModel(factory = LocalServerSetupViewModel.Factory),
) {
    val pairingInfo by viewModel.pairingInfo.collectAsStateWithLifecycle()
    val off by viewModel.localServerOff.collectAsStateWithLifecycle()

    Scaffold(
        topBar = {
            ScreenTopBar(
                title = { Text("Connect via WiFi") },
                onBack = onDone,
                onHome = onHome,
            )
        },
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                "On the laptop, in the racemaster web app's Mobile Files page, choose " +
                    "\"Connect to Phone (WiFi)\" and enter the details below.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                when {
                    off -> Text(
                        "WiFi connection: OFF",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    pairingInfo == null -> Text(
                        "Not connected to WiFi — connect this phone to the dongle's WiFi network first.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    else -> {
                        val info = pairingInfo!!
                        PairingField("Address", info.address ?: "unknown — check Settings > WiFi on this phone")
                        PairingField("Port", info.port.toString())
                        info.mdnsName?.let { PairingField("Network name (try this first)", "$it.local") }
                        PairingField("Token", info.token)
                    }
                }
            }
            HorizontalDivider()
            if (off) {
                Button(onClick = withClickSound { viewModel.setLocalServerOff(false) }) {
                    Text("Turn on WiFi connection")
                }
            } else {
                OutlinedButton(onClick = withClickSound { viewModel.setLocalServerOff(true) }) {
                    Text("Turn off WiFi connection")
                }
            }
            OutlinedButton(
                onClick = withClickSound(viewModel::regenerateToken),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Regenerate token")
            }
            Text(
                "Regenerating invalidates the current token — any laptop already connected will " +
                    "need to reconnect with the new one.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun PairingField(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.headlineSmall)
    }
}
