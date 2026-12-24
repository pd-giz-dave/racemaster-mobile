package mobile.racemaster.modepicker

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import mobile.racemaster.appupdate.UpdateControl
import mobile.racemaster.battery.BatteryStatusLine
import mobile.racemaster.clocksync.ClockStatusLine
import mobile.racemaster.platformstatus.BluetoothRadioStatusLine
import mobile.racemaster.platformstatus.BtPollingStatus
import mobile.racemaster.platformstatus.BtPollingStatusLine
import mobile.racemaster.race.RaceProgressSummary
import mobile.racemaster.race.displayName
import mobile.racemaster.serverstatus.ServerStatusLine
import mobile.racemaster.serverstatus.ServerStatusState
import mobile.racemaster.settings.AppMode
import mobile.racemaster.uikit.startButtonLabel
import mobile.racemaster.util.exitApp
import mobile.racemaster.util.withClickSound

@Composable
fun ModePickerScreen(
    onModeSelected: (AppMode) -> Unit,
    onSetupRaceNeeded: () -> Unit,
    onMuleModeSelected: () -> Unit,
    onMuleSetupNeeded: () -> Unit,
    onReviewPastRaces: () -> Unit,
    onHelp: () -> Unit,
    onSetupDevice: () -> Unit,
    onBeaconOperations: () -> Unit,
    viewModel: ModePickerViewModel = viewModel(factory = ModePickerViewModel.Factory),
) {
    val hasActiveRace by viewModel.hasActiveRace.collectAsStateWithLifecycle()
    val raceSummary by viewModel.raceSummary.collectAsStateWithLifecycle()
    val activeRaceInfo by viewModel.activeRaceInfo.collectAsStateWithLifecycle()
    val serverStatus by viewModel.serverStatus.collectAsStateWithLifecycle()
    val raceMode by viewModel.raceMode.collectAsStateWithLifecycle()
    val deviceName by viewModel.deviceName.collectAsStateWithLifecycle()
    val btPollingStatus by viewModel.btPollingStatus.collectAsStateWithLifecycle()
    val muleSyncEnabled by viewModel.muleSyncEnabled.collectAsStateWithLifecycle()
    val nearbyMuleNames by viewModel.nearbyMuleNames.collectAsStateWithLifecycle()

    // A device now records against exactly one race and mode, set up up front via Setup
    // Device > Setup Race (see TODO.md's phase 1) — mode is no longer switched here at all
    // (only via Relocate, once a race exists — see RaceDetailsScreen). Nothing set up yet
    // routes straight to Setup Race, same as an off Mule Mode routes through Options first (see
    // the Mule ModeButton's own doc below).
    fun handleStartTap() {
        val mode = raceMode
        if (hasActiveRace && mode != null) onModeSelected(mode) else onSetupRaceNeeded()
    }

    // The mode picker is always the root of the back stack (see RacemasterNavHost), so
    // pressing back here is the one place that would otherwise exit the app outright —
    // worth a confirmation rather than a stray tap closing everything.
    var showExitConfirm by remember { mutableStateOf(false) }
    val activity = LocalActivity.current
    BackHandler { showExitConfirm = true }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.Top),
    ) {
        // Always visible, even with no race set up yet — unlike the old "Device name: ..." line
        // (still shown further down, inside the race-summary cards), this and nearbyMuleNames
        // are both device-wide and don't need a race to mean anything. "none" rather than
        // omitting the clause entirely (unlike that line's own "omit when empty" convention) —
        // this is the one place on the picker an operator checks "is a Mule actually in range
        // right now," so a blank/missing second half would read as not-yet-loaded, not "no".
        if (!deviceName.isNullOrBlank()) {
            val muleText = if (nearbyMuleNames.isEmpty()) "none" else nearbyMuleNames.joinToString(", ")
            Text(
                "I am $deviceName. Visible mule is $muleText",
                style = MaterialTheme.typography.labelMedium,
            )
        }
        // Only appears when an update is on offer or being fetched (see appupdate/UpdateControl): this and Options are the
        // only places its dialog can open, never over a mode's recording screen.
        UpdateControl(alwaysShow = false)
        // Routes into SetupDeviceScreen — the one hub every mode (Time/Bibs/CP/Mule alike)
        // reaches name/server/connectivity setup through, which used to only be reachable from
        // inside Mule Mode's own screen. That stopped making sense once Time/Bibs/CP phones
        // became a distinct, separate role from Mule (see MuleSyncEngine's own doc): an
        // operator on a Time-mode phone shouldn't have to detour through a role they never
        // actually use just to reach setup. Always just a spanner icon + "Device" now that this
        // button shares its row with Beacons at this narrower, half-width size — "Setup
        // Device" in full was getting ellipsized down to just "Setup" on narrower screens (e.g.
        // the Samsung XCover 4), same fix as the Beacons button right next to it.
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = withClickSound(onSetupDevice),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.secondary,
                    contentColor = MaterialTheme.colorScheme.onSecondary,
                ),
                modifier = Modifier.weight(1f).height(48.dp),
            ) {
                Icon(Icons.Default.Build, contentDescription = null, modifier = Modifier.height(20.dp))
                Spacer(Modifier.width(6.dp))
                Text("Device", style = MaterialTheme.typography.titleMedium)
            }
            Button(
                onClick = withClickSound(onBeaconOperations),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.secondary,
                    contentColor = MaterialTheme.colorScheme.onSecondary,
                ),
                modifier = Modifier.weight(1f).height(48.dp),
            ) {
                Icon(Icons.Default.Build, contentDescription = null, modifier = Modifier.height(20.dp))
                Spacer(Modifier.width(6.dp))
                Text("Beacons", style = MaterialTheme.typography.titleMedium)
            }
        }
        // Replaces the old static "Select device mode" text — a mode is now chosen once, at
        // Setup Race (or changed later via Relocate), not picked here every time, so this is a
        // live status line instead: what's set up and ready, or a nudge toward Setup Race when
        // nothing is yet.
        val currentMode = raceMode
        Text(
            when {
                hasActiveRace && currentMode != null -> "Ready to record ${currentMode.displayName()}"
                hasActiveRace -> "Race set up — mode not yet chosen"
                else -> "Set up a race above to begin"
            },
            style = MaterialTheme.typography.titleMedium,
        )
        // "<mode> @<location>" for Bibs (see startButtonLabel's own doc for the shared format) —
        // this is what tells the operator exactly where tapping this button will resume
        // recording, whether or not this mode has actually been Started yet this session: a race
        // can still have un-reset activity sitting in a mode it's since been relocated away from
        // (Relocate switches RaceEntity.mode but never resets the mode being left), and even a
        // never-yet-started mode already has a real location waiting from Setup Race/Relocate.
        // Time never gets the "@<location>" suffix (TODO.md's "A rationalisation" — it records
        // irrespective of location) — just its bare mode name. Falls back to a bare "Start" only
        // when there's no race (and so no mode) at all.
        val startLabel = raceMode?.let { mode ->
            if (mode == AppMode.TIME) mode.displayName() else startButtonLabel(mode.displayName(), raceSummary?.raceLocation.orEmpty())
        } ?: "Start"
        ModeButton(startLabel, enabled = hasActiveRace && raceMode != null) { handleStartTap() }
        // Mule syncing is its own independent on/off flag now (see
        // SettingsRepository.muleSyncEnabled's own doc), not a 4th mode mutually exclusive with
        // the three above, echoed right in the button label so it reads correctly whether or not
        // a race is in progress. Mirrors the New-Race-first flow the three buttons above use
        // when there's nothing to show yet: off routes through Options (there's nothing on
        // Mule Mode's own dashboard worth seeing until it's actually on — same as Time/Bibs/CP
        // routing through New Race first when no race exists), landing on the dashboard once
        // Options' own Enable action fires (see SetupOptionsScreen's onMuleModeEnabled); already
        // on goes straight to the dashboard, same as tapping a mode with an active race already
        // skips New Race.
        ModeButton(if (muleSyncEnabled) "Mule Mode — ON" else "Mule Mode — OFF") {
            if (muleSyncEnabled) onMuleModeSelected() else onMuleSetupNeeded()
        }
        // Three equal buttons filling the row. Three to a row at titleMedium left "Progress" too
        // narrow on a small screen (it wrapped onto two lines), so these use the smaller
        // labelLarge, with tight side padding, and are kept to one line. 40.dp is Material's
        // standard button height, which suits that smaller text better than the 56.dp the big
        // mode buttons use.
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = withClickSound(onReviewPastRaces),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.secondary,
                    contentColor = MaterialTheme.colorScheme.onSecondary,
                ),
                contentPadding = PaddingValues(horizontal = 8.dp),
                modifier = Modifier.weight(1f).height(40.dp),
            ) {
                Text("Progress", style = MaterialTheme.typography.labelLarge, maxLines = 1, softWrap = false)
            }
            Button(
                onClick = withClickSound(onHelp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.secondary,
                    contentColor = MaterialTheme.colorScheme.onSecondary,
                ),
                contentPadding = PaddingValues(horizontal = 8.dp),
                modifier = Modifier.weight(1f).height(40.dp),
            ) {
                Text("Help", style = MaterialTheme.typography.labelLarge, maxLines = 1, softWrap = false)
            }
            // Same confirmation as pressing Back on this screen (see showExitConfirm) — Back is
            // easy to miss as "the way out" on a phone whose gesture navigation hides it.
            Button(
                onClick = withClickSound { showExitConfirm = true },
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.secondary,
                    contentColor = MaterialTheme.colorScheme.onSecondary,
                ),
                contentPadding = PaddingValues(horizontal = 8.dp),
                modifier = Modifier.weight(1f).height(40.dp),
            ) {
                Text("Exit", style = MaterialTheme.typography.labelLarge, maxLines = 1, softWrap = false)
            }
        }
        // Once a race exists, show feedback — the full summary block the live mode screens
        // themselves show (same common function, not a separate, differently-shaped card) once
        // its mode is also known; a reduced card (TODO.md: "the mode picker screen should show
        // the feedback card even when no mode selected") before that, since RaceProgressSummary's
        // sync/progress numbers have no HistoryMode to come from without one.
        if (hasActiveRace && raceMode != null) {
            raceSummary?.let { summary ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, MaterialTheme.colorScheme.outline, MaterialTheme.shapes.medium)
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    RaceProgressSummary(
                        deviceName = deviceName,
                        raceLabel = summary.raceLabel,
                        raceLocation = summary.raceLocation,
                        showLocation = raceMode == AppMode.BIBS,
                        showNextSplit = raceMode == AppMode.TIME || raceMode == AppMode.BIBS,
                        nextSplitNumber = summary.nextSplitNumber,
                        unsyncedCount = summary.unsyncedCount,
                        lastSyncedAtMillis = summary.lastSyncedAtMillis,
                        serverStatus = summary.serverStatus,
                        btPollingStatus = btPollingStatus,
                        progressText = summary.progressText,
                    )
                    // Mode Picker-only (see BatteryStatusLine's showHealth doc) — mid-race,
                    // "will this phone last the rest of it" belongs on the race card itself,
                    // not buried on Setup Device.
                    BatteryStatusLine(showHealth = false, style = MaterialTheme.typography.labelMedium)
                    ClockStatusLine(style = MaterialTheme.typography.labelMedium)
                }
            }
        } else if (hasActiveRace) {
            activeRaceInfo?.let { info ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, MaterialTheme.colorScheme.outline, MaterialTheme.shapes.medium)
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    ReducedRaceSummary(
                        deviceName = deviceName,
                        serverStatus = serverStatus,
                        btPollingStatus = btPollingStatus,
                        raceLabel = info.raceLabel,
                        raceLocation = info.raceLocation,
                    )
                    BatteryStatusLine(showHealth = false, style = MaterialTheme.typography.labelMedium)
                    ClockStatusLine(style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }

    if (showExitConfirm) {
        AlertDialog(
            onDismissRequest = { showExitConfirm = false },
            title = { Text("Exit RaceMaster?") },
            text = { Text("Are you sure you want to exit the app?") },
            confirmButton = {
                TextButton(
                    // See exitApp's own doc for what stopping "everything" takes — shared by
                    // the Back-press confirmation and the Exit button, which both land here.
                    onClick = withClickSound { activity?.exitApp() },
                ) { Text("Exit") }
            },
            dismissButton = {
                TextButton(onClick = withClickSound { showExitConfirm = false }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun ModeButton(label: String, enabled: Boolean = true, onClick: () -> Unit) {
    Button(
        onClick = withClickSound(onClick),
        enabled = enabled,
        modifier = Modifier
            .fillMaxWidth()
            .height(64.dp),
    ) {
        Text(label, style = MaterialTheme.typography.titleLarge)
    }
}

/** [ActiveRaceInfo]'s own card — device name, server/BT status, and race name/location, with
 *  none of [RaceProgressSummary]'s sync-count/progress-text lines, since those need a
 *  [mobile.racemaster.entrylog.HistoryMode] this race doesn't have yet. */
@Composable
private fun ReducedRaceSummary(
    deviceName: String?,
    serverStatus: ServerStatusState,
    btPollingStatus: BtPollingStatus,
    raceLabel: String,
    raceLocation: String,
) {
    ServerStatusLine(serverStatus)
    BluetoothRadioStatusLine(btPollingStatus)
    BtPollingStatusLine(btPollingStatus)
    if (!deviceName.isNullOrBlank()) {
        Text(text = "Device name: $deviceName", style = MaterialTheme.typography.labelMedium)
    }
    Text(text = "Race name: $raceLabel", style = MaterialTheme.typography.labelMedium)
    Text(text = "Location: $raceLocation", style = MaterialTheme.typography.labelMedium)
}