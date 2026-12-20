package mobile.racemaster.modepicker

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import mobile.racemaster.uikit.DiscardChangesDialog
import mobile.racemaster.uikit.HideKeyboardButton
import mobile.racemaster.uikit.ScreenTopBar
import mobile.racemaster.util.withClickSound

/** Lets the operator see and rename this phone's memorable identity — the name every split
 *  and bib entry it records gets tagged with. Auto-generated the first time this screen (or
 *  anything else that needs it) touches [NameDeviceViewModel.deviceName]. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NameDeviceScreen(
    onDone: () -> Unit,
    onHome: () -> Unit,
    viewModel: NameDeviceViewModel = viewModel(factory = NameDeviceViewModel.Factory),
) {
    val deviceName by viewModel.deviceName.collectAsStateWithLifecycle()
    val hasActiveRace by viewModel.hasActiveRace.collectAsStateWithLifecycle()

    var nameText by remember { mutableStateOf("") }
    // Pre-fill exactly once from the loaded/generated name — later emissions (e.g. the
    // generation side effect landing after first composition) must not stomp on what the
    // operator is already typing.
    var prefilled by remember { mutableStateOf(false) }
    // The exact value this screen was seeded with, so leaving via Back can tell whether the
    // operator actually changed anything this visit — see pendingExit's own doc below.
    var initialName by remember { mutableStateOf("") }

    LaunchedEffect(deviceName) {
        val loaded = deviceName ?: return@LaunchedEffect
        if (prefilled) return@LaunchedEffect
        nameText = loaded
        initialName = loaded
        prefilled = true
    }

    val hasChanges = nameText != initialName
    // Leaving with an unsaved rename (typed or via Suggest Name) still on screen needs a
    // confirm — no separate draft to revert here, the field is only ever committed via Save, so
    // discarding just means leaving without calling it. Wired to both the top bar's own Back/Home
    // buttons and the system back gesture/button, so none of them bypasses this. [pendingExit]
    // carries which of the two (onDone or onHome) to actually run once confirmed.
    var pendingExit by remember { mutableStateOf<(() -> Unit)?>(null) }
    fun attemptExit(exit: () -> Unit) {
        if (hasChanges) pendingExit = exit else exit()
    }
    BackHandler(onBack = { attemptExit(onDone) })

    Scaffold(
        topBar = {
            ScreenTopBar(
                title = { Text("Name Device") },
                onBack = { attemptExit(onDone) },
                onHome = { attemptExit(onHome) },
                extraActions = { HideKeyboardButton() },
            )
        },
        // MainActivity's outer Scaffold already reserves the nav bar's bottom inset for
        // every screen — without this, this inner Scaffold reserves it a second time.
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                "This name identifies this phone and tags everything it records — pick " +
                    "something short and easy to say out loud.",
                style = MaterialTheme.typography.bodyMedium,
            )
            if (hasActiveRace) {
                Text(
                    "Device name can't be changed while a race is active — stop and reset it first.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            val editingEnabled = prefilled && !hasActiveRace
            OutlinedTextField(
                value = nameText,
                onValueChange = { nameText = it },
                singleLine = true,
                enabled = editingEnabled,
                label = { Text("Device name") },
                modifier = Modifier.fillMaxWidth(),
            )
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = withClickSound { nameText = viewModel.generateAnother() },
                    enabled = editingEnabled,
                    modifier = Modifier.weight(1f),
                ) { Text("Suggest Name") }
                // The name this phone always starts with (from its Android id) — the way back after a rename, and
                // the same name a reinstall gives it. Fills the field only; Save commits it.
                Button(
                    onClick = withClickSound { viewModel.defaultName?.let { nameText = it } },
                    enabled = editingEnabled && viewModel.defaultName != null,
                    modifier = Modifier.weight(1f),
                ) { Text("Default Name") }
            }
            Button(
                onClick = withClickSound {
                    viewModel.save(nameText)
                    onDone()
                },
                enabled = editingEnabled && nameText.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Save") }
        }
    }

    pendingExit?.let { exit ->
        DiscardChangesDialog(
            onConfirm = {
                pendingExit = null
                exit()
            },
            onDismiss = { pendingExit = null },
        )
    }
}
