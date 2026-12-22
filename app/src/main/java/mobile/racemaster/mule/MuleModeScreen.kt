package mobile.racemaster.mule

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import mobile.racemaster.bibsmode.BibSpeakerStatus
import mobile.racemaster.help.HelpTopicDialog
import mobile.racemaster.help.HelpTopics
import mobile.racemaster.serverstatus.ServerStatusLine
import mobile.racemaster.settings.BibVoice
import mobile.racemaster.uikit.CompactTopAppBarHeight
import mobile.racemaster.uikit.HelpOutline
import mobile.racemaster.uikit.SyncStatusLine
import mobile.racemaster.uikit.RelayedOrange
import mobile.racemaster.uikit.SyncedGreen
import mobile.racemaster.uikit.UnsyncedRed
import mobile.racemaster.util.formatTimeOfDay
import mobile.racemaster.util.formatWallClock
import mobile.racemaster.util.openAppInfo
import mobile.racemaster.util.withClickSound

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MuleModeScreen(
    // Always jumps straight to Mode Picker (see RacemasterNavHost.navigateHome) — this
    // dashboard's own back stack is always exactly [ModePicker, Mule Mode] (see
    // RacemasterNavHost), so a separate single-pop Back button here would always be 100%
    // redundant with this one.
    onHome: () -> Unit,
    onOptions: () -> Unit,
    viewModel: MuleModeViewModel = viewModel(factory = MuleModeViewModel.Factory),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val deviceName by viewModel.deviceName.collectAsStateWithLifecycle()
    var showHelp by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Mule Mode") },
                // Bluetooth/server-sync toggles and the force-sync/auto-sync controls now live
                // on the shared Options screen (reachable from every mode via Setup Device) —
                // this used to be a button inline in the body, which cost a whole row of
                // vertical space this screen's own status dashboard needs more (see the
                // three "is everything working" lines just below in the body).
                actions = {
                    IconButton(onClick = withClickSound { showHelp = true }) {
                        Icon(Icons.Filled.HelpOutline, contentDescription = "Help")
                    }
                    TextButton(onClick = withClickSound(onOptions)) { Text("Options") }
                    IconButton(onClick = withClickSound(onHome)) {
                        Icon(Icons.Filled.Home, contentDescription = "Home")
                    }
                },
                expandedHeight = CompactTopAppBarHeight,
                windowInsets = WindowInsets(0, 0, 0, 0),
            )
        },
        // MainActivity's outer Scaffold (no bottomBar) already reserves the navigation
        // bar's bottom inset for every screen — without this, this inner Scaffold's own
        // default contentWindowInsets reserves it a second time, wasting a whole nav-bar
        // height of blank space above the system bar.
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Mule Mode's layout is due a larger rework — parked here plainly for now.
            // Packed tight (0dp) down to NearbyDevicesSection below — these are all one-line
            // status readouts meant to be scanned together, not separate groups that need the
            // outer Column's own 16dp breathing room between them.
            Column(verticalArrangement = Arrangement.spacedBy(0.dp)) {
                if (!deviceName.isNullOrBlank()) {
                    Text(text = "Device name: $deviceName", style = MaterialTheme.typography.labelMedium)
                }
                SyncStatusLine(uiState.unsyncedCount, uiState.lastSyncedAtMillis)
                // No extra spacing inside this group: Mule Mode's status block spaces every line alike.
                ConnectivityStatusText(uiState, lineSpacing = 0.dp)
                // The three "is everything actually working" feedback groups: this device's own
                // data reaching the server, a Bluetooth sink (the web app) reading from this
                // device, and — down in NearbyDevicesSection, per row rather than aggregated here —
                // this device pulling from every nearby device. An operator judges each by how
                // stale it looks, exactly the same way they already judge NearbyDevicesSection's
                // own red/green colouring; none of these carries its own separate warning state.
                ServerStatusLine(uiState.serverStatus)
                LastPushLine(uiState)
                WebAppStatusLines(uiState)

                uiState.statusMessage?.let { message ->
                    Text(
                        message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clickable(onClick = withClickSound(viewModel::dismissStatusMessage)),
                    )
                }
                // Was computed (MuleSyncEngine.autoWarningFlow) but never actually rendered anywhere
                // — found while chasing TODO.md's Sony-Mule report: a device can show "has new
                // data" (a successful DeviceInfo read) yet never catch up because its own
                // background pullFrom keeps failing, and that failure message existed only in this
                // state, invisible on screen. Self-clearing (see its own doc), so no dismiss action
                // needed here the way statusMessage's manual-action result has.
                uiState.autoWarning?.let { warning ->
                    Text(warning, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                }
                // Same Column, so the same (zero) spacing and the same font as every status line above.
                TransfersRows(uiState)
            }

            NearbyDevicesSection(uiState, onForget = viewModel::forgetDevice)
        }
    }

    if (showHelp) {
        HelpTopicDialog(topic = HelpTopics.MuleMode, onDismiss = { showHelp = false })
    }
}

// Two independent toggles, side by side: turning Bluetooth off takes the whole radio
// presence down (not scanning, not advertising, not answerable by any other Mule) without
// affecting server sync; turning server sync off stops pushing to/checking the server
// without affecting BLE device-to-device sync. Both are also independent of the Auto-sync
// stop/resume toggle below (which only pauses this device's own pull/push loop while it
// keeps scanning/advertising/serving).
// Plain feedback text, no controls — shared between this screen's own toggles below and
// SetupDeviceScreen's read-only status summary (see that screen's own doc for why it needs
// the same feedback without needing the actual toggle buttons alongside it).
@Composable
internal fun ConnectivityStatusText(uiState: MuleModeUiState, lineSpacing: Dp = 4.dp) {
    // Read via LocalConfiguration rather than Locale.getDefault() directly — see
    // formatTimeOfDay's own doc for why (Compose only recomposes on the former).
    val locale = LocalConfiguration.current.locales[0]
    Column(verticalArrangement = Arrangement.spacedBy(lineSpacing)) {
        if (uiState.bluetoothOff) {
            Text(
                "Bluetooth: OFF — not visible to nearby devices",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        } else if (!uiState.radioEnabled) {
            // Distinct from the bluetoothOff branch above: that's this app's own in-app kill
            // switch (SettingsRepository.bluetoothOff), deliberately engaged — the fix is this
            // screen's own Bluetooth toggle. This is the OS radio itself being off (confirmed in
            // the field on a fresh phone whose Bluetooth was simply never turned on) — the fix is
            // the system Bluetooth switch, not anything in this app, so the wording must not
            // point the operator at the wrong control.
            Text(
                "Bluetooth: OFF — turn on Bluetooth in system settings to be visible to nearby devices",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        } else {
            // "Pulling" is only ever true for the active BT puller (see MuleSyncEngine's own
            // doc on the source/sink role split) — a Time/Bibs/CP phone only advertises and
            // serves reads, it never scans or pulls anything itself, so this text must not
            // claim otherwise just because this composable is now shared across every mode.
            Text(
                if (uiState.muleSyncEnabled) {
                    "Bluetooth: ON — pulling data from nearby devices"
                } else {
                    "Bluetooth: ON — visible to nearby Mule devices"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
            // Distinct from bluetoothWarning below (this device failing to *scan*) — this is
            // this device failing to be *seen*, reported by PeripheralSyncService via
            // BluetoothStateRepository.advertisingWarning. Confirmed in the field: a plain
            // Bluetooth off/on toggle doesn't always clear it (the underlying BLE chipset
            // firmware itself can get wedged), which is why the message names a phone restart
            // explicitly rather than leaving the operator to guess.
            uiState.advertisingWarning?.let { warning ->
                Text(warning, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            // This phone's own recent BLE central connect success rate — see ConnectHealth's
            // own doc for why this matters: some phones' peripheral role (the "ON — visible to
            // nearby Mule devices" line just above, and every other branch here) works fine
            // while their central role (this phone actively pulling, muleSyncEnabled only) fails on
            // most connect attempts, purely a chipset/driver limitation confirmed in the field
            // — no code fix can improve it, but an operator who can see this can swap to a
            // different phone as Mule before a race rather than mid-event. Gated on
            // recentAttempts > 0 so a Mule that's only just started (nothing to report yet)
            // doesn't show either line. The "since HH:mm" span (oldestAttemptAtMillis) matters
            // because a real reconnect to an already-resolved peer is throttled to roughly once
            // a minute — see ConnectHealth's own doc — so this window can genuinely take several
            // minutes to fill even on a healthy Mule; without the span, a bare count reads as
            // "just now" regardless of how stale it actually is. Always the *failure* count, in
            // both the healthy and struggling case — a fraction that means "successes" in one
            // branch and "failures" in the other (this used to read "6/6 succeeded" alongside
            // "13/20 failed") makes an operator do arithmetic to tell if a number is good news;
            // one consistent "N bad" convention means 0 always reads as good news outright.
            if (uiState.connectHealth.recentAttempts > 0) {
                val health = uiState.connectHealth
                val sinceText = health.oldestAttemptAtMillis?.let { " since ${formatTimeOfDay(it, locale)}" }.orEmpty()
                val healthText = "Connection health: ${health.recentFailures}/${health.recentAttempts} bad$sinceText"
                if (health.isStruggling) {
                    // dominantFailurePeerName non-null means the recent failures are mostly
                    // against one specific peer, not spread across several — see its own doc:
                    // that's that peer's problem, not this phone's radio, and swapping Mule
                    // phones wouldn't fix it, so the suggestion has to say something different.
                    val suggestion = health.dominantFailurePeerName?.let { "mostly $it, may not be this phone" }
                        ?: "try a different Mule phone"
                    Text(
                        "$healthText — $suggestion",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                } else {
                    Text("$healthText — OK", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        if (uiState.serverSyncOff) {
            Text(
                "Server sync: OFF — not pushing to the server",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        } else if (!uiState.isLoggedIn) {
            Text(
                "Not logged in — tap Setup Server to configure the server URL and log in.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        } else {
            Text(
                "Server sync: ON — pushing data to the server",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
internal fun BluetoothAndServerSyncToggles(
    uiState: MuleModeUiState,
    viewModel: MuleModeViewModel,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        ConnectivityStatusText(uiState)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (uiState.bluetoothOff) {
                Button(onClick = withClickSound(viewModel::turnBluetoothOn)) { Text("Bluetooth off") }
            } else {
                OutlinedButton(onClick = withClickSound(viewModel::turnBluetoothOff)) { Text("Bluetooth on") }
            }
            if (uiState.serverSyncOff) {
                Button(onClick = withClickSound(viewModel::turnServerSyncOn)) { Text("Server sync off") }
            } else {
                OutlinedButton(onClick = withClickSound(viewModel::turnServerSyncOff)) { Text("Server sync on") }
            }
        }
    }
}

// See SettingsRepository.speakBibsAloud/bibSpeechVoice's own docs — TODO.md: useful at a quiet
// on-course checkpoint, not practical at a noisy finish line, hence a persistent, explicit
// operator opt-in here rather than always-on. The voice choice is only shown while the toggle
// itself is on, to avoid cluttering this screen with a control that does nothing when off.
@Composable
internal fun SpeakBibsAloudControl(viewModel: MuleModeViewModel) {
    val speakBibsAloud by viewModel.speakBibsAloud.collectAsStateWithLifecycle()
    val voice by viewModel.bibSpeechVoice.collectAsStateWithLifecycle()
    val speakerStatus by viewModel.bibSpeakerStatus.collectAsStateWithLifecycle()
    val context = LocalContext.current
    // Catches an operator enabling the engine via "Fix text-to-speech" below and coming back —
    // see BibSpeaker.retryIfUnavailable's own doc for why that wouldn't otherwise self-correct.
    LifecycleResumeEffect(Unit) {
        viewModel.retryBibSpeakerIfUnavailable()
        onPauseOrDispose {}
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            "Speak bib numbers aloud — reads each digit out when a bib is recorded, instead of " +
                "just beeping. Useful at a quiet checkpoint; not recommended at a busy finish line.",
            style = MaterialTheme.typography.bodySmall,
        )
        if (speakBibsAloud) {
            Button(onClick = withClickSound { viewModel.setSpeakBibsAloud(false) }) {
                Text("Speak bibs aloud: ON")
            }
        } else {
            OutlinedButton(onClick = withClickSound { viewModel.setSpeakBibsAloud(true) }) {
                Text("Speak bibs aloud: OFF")
            }
        }
        if (speakBibsAloud) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                BibVoice.entries.forEach { option ->
                    val label = if (option == BibVoice.MALE) "Male voice" else "Female voice"
                    if (option == voice) {
                        Button(onClick = withClickSound { viewModel.setBibSpeechVoice(option) }) { Text(label) }
                    } else {
                        OutlinedButton(onClick = withClickSound { viewModel.setBibSpeechVoice(option) }) { Text(label) }
                    }
                }
            }
            // See BibSpeaker's own class doc — this device's text-to-speech engine is present
            // but unusable (confirmed live: an OEM can ship it pre-disabled), and no normal app
            // can flip that back on by itself. "Fix" is the closest one-tap gets: the operator
            // still has to tap Enable themselves on the screen this opens.
            if (speakerStatus == BibSpeakerStatus.UNAVAILABLE) {
                Text(
                    "Text-to-speech isn't available on this device — it may be disabled in system settings.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                OutlinedButton(
                    onClick = withClickSound {
                        val enginePackage = viewModel.bibSpeakerEnginePackage()
                        if (enginePackage != null) {
                            Toast.makeText(context, "On the next screen, tap Enable", Toast.LENGTH_LONG).show()
                            context.openAppInfo(enginePackage)
                        } else {
                            Toast.makeText(context, "No text-to-speech engine found on this device", Toast.LENGTH_LONG).show()
                        }
                    },
                ) {
                    Text("Fix text-to-speech")
                }
            }
        }
    }
}

// This device's own data reaching the server — distinct from SyncStatusLine's "last synced"
// above, which also counts a BLE sink confirming a record (see
// MuleRepository.lastPushAttemptAtMillis's own doc for why that conflation isn't good enough
// here). Shared with SetupOptionsScreen's AutoSyncControls (right next to the Force sync
// now/Stop auto-sync buttons that actually drive it) so there's one copy of this text, not two
// that could drift.
@Composable
internal fun LastPushLine(uiState: MuleModeUiState) {
    Text(
        if (uiState.lastPushAttemptAtMillis == null && !uiState.isLoggedIn) {
            "Last push to server: never (no server)"
        } else {
            "Last push to server: ${uiState.lastPushAttemptAtMillis?.let { formatWallClock(it) } ?: "never"}"
        },
        style = MaterialTheme.typography.bodySmall,
    )
}

// The racemaster web app, which reaches this device over WiFi, reading from THIS device — separate from NearbyDevicesSection's
// own per-row "Last seen"/"Last pulled" pair, which is about this device pulling from others.
// "Last seen" here mirrors that same pair's own naming (any contact, not necessarily new data);
// "Last pushed" — not "pulled" — since named from this device's own point of view, that's this
// device's data actually reaching the web app, the same direction LastPushLine names for the
// server. Plain timestamps, no separate connected/stopped tracking of their own — see
// WifiWebAppStatusRepository's own doc for why.
@Composable
internal fun WebAppStatusLines(uiState: MuleModeUiState) {
    Column(verticalArrangement = Arrangement.spacedBy(0.dp)) {
        Text(
            "Web app last seen: ${uiState.lastWebAppSeenAtMillis?.let { formatWallClock(it) } ?: "never"}",
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            "Web app last pushed to: ${uiState.lastWebAppPushedAtMillis?.let { formatWallClock(it) } ?: "never"}",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

/** Three fixed rows (Bluetooth, server, WiFi), always on screen at the same height: what is moving
 *  on that channel now, else the last thing that moved. They used to appear only while a transfer
 *  ran, which shoved everything below them up and down. Each row is one line in the status-line
 *  font (long text is cut off, never wrapped), with the progress bar drawn as a thin rule along the
 *  bottom of its own line, so a bar adds no height and the rows space exactly like the lines above. */
@Composable
private fun TransfersRows(uiState: MuleModeUiState) {
    val locale = androidx.compose.ui.platform.LocalConfiguration.current.locales[0]
    val rows = transferRows(uiState.transfers, uiState.dataTransfers, uiState.wifiActive) { formatTimeOfDay(it, locale) }
    rows.forEach { row ->
        Box(modifier = Modifier.fillMaxWidth()) {
            Text(row.text, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            // Only a bar with a known total. An indeterminate one animates every frame for as long as
            // it is on screen, and a Mule is nearly always mid-visit: on these phones that kept the UI
            // thread at ~65% and the render thread at ~20% for nothing, competing with the Bluetooth
            // work.
            row.fraction?.let { fraction ->
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth().height(2.dp),
                )
            }
        }
    }
}

@Composable
private fun NearbyDevicesSection(uiState: MuleModeUiState, onForget: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        // Split direct (real BLE visibility) from relayed (known only transitively, via
        // another Mule) once any relaying is actually happening — a raw combined count would
        // overstate how many devices are genuinely in range right now. Falls back to today's
        // exact wording while relayCount is 0, so this is a visual no-op until a chain forms.
        // Used to pair with a separate aggregate "Last pull" timestamp here too, but that was
        // exactly the max of what every row's own "Last pulled" line below already shows —
        // redundant once this list started carrying that per row, so only the count survives.
        val directDeviceCount = uiState.discoveredDevices.count { !it.isSelf && !it.isStale && it.relayedViaDeviceName == null }
        val relayDeviceCount = uiState.discoveredDevices.count { it.relayedViaDeviceName != null }
        val countSuffix = if (relayDeviceCount > 0) {
            "$directDeviceCount nearby, $relayDeviceCount relayed"
        } else {
            "$directDeviceCount device${if (directDeviceCount == 1) "" else "s"}"
        }
        Text("Nearby devices ($countSuffix)", style = MaterialTheme.typography.titleMedium)
        Text(
            "Red means it still has data you haven't pulled, orange means you've pulled it all but it hasn't gone " +
                "upstream yet, green means it has all gone upstream, grey means it's gone quiet — most recently seen first.",
            style = MaterialTheme.typography.bodySmall,
        )
        if (uiState.bluetoothOff) {
            Text("Bluetooth off — not scanning for nearby devices", style = MaterialTheme.typography.bodySmall)
        } else if (uiState.bluetoothWarning != null) {
            Text(
                uiState.bluetoothWarning,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
        } else if (uiState.discoveredDevices.isEmpty()) {
            Text("Scanning…", style = MaterialTheme.typography.bodyMedium)
        }
        uiState.discoveredDevices.forEach { device ->
            // deviceName is always non-blank the moment any device (self or a genuinely
            // different BLE peer) has actually resolved — see PeripheralSyncService's own
            // advertise gate — so that alone would already suffice; raceLabel is the one
            // remaining case it doesn't cover: self, resolved, but with no active race and no
            // device name ever chosen yet.
            val hasReported = device.deviceName.isNotEmpty() || device.raceLabel.isNotEmpty()
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                when {
                    // A stale row (see DiscoveredDevice.isStale's own doc) always has a name —
                    // it only exists because it resolved at least once before — so this branches
                    // ahead of the live-only "Discovering…" case below. Neutral grey, not
                    // red/green: there's no current sync status to report, just a last-seen time,
                    // which is what differentiates it from a live row at a glance.
                    device.isStale -> Text(
                        "${device.deviceName} — last seen ${formatWallClock(device.lastReachableAtMillis)}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    !hasReported -> Text(
                        "${device.deviceKey.take(8)} — Discovering…",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                    else -> {
                        // Below MuleTuning.UNREACHABLE_FAILURE_THRESHOLD, a missed read is still just ordinary
                        // BLE noise (see DiscoveredDevice's own doc) — naming the running count here
                        // rather than staying silent lets the operator see a device is having trouble
                        // before it's actually flagged unreachable, without a shared banner that could
                        // only ever name one device at a time.
                        val suffix = when {
                            device.isSelf -> " (self)"
                            // A relay-only row has no direct BLE link of its own to be unreachable/missing
                            // reads on — those track this phone's own connection to a peer, meaningless
                            // for an origin only ever known transitively (see DiscoveredDevice's own doc).
                            device.relayedViaDeviceName != null -> " (via ${device.relayedViaDeviceName})"
                            // lastFailureReason (see its own doc) names *why* the last attempt
                            // failed — e.g. "timeout" vs "GATT error 133" — so a repeat field
                            // occurrence like TODO.md's Sony-Mule report is diagnosable from the
                            // phone itself.
                            device.unreachable -> " (unreachable" + (device.lastFailureReason?.let { " — $it" }.orEmpty()) + ")"
                            device.consecutiveFailures > 0 -> " (missed ${device.consecutiveFailures}" + (device.lastFailureReason?.let { " — $it" }.orEmpty()) + ")"
                            else -> ""
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "${device.deviceName.ifEmpty { device.deviceKey.take(8) }} — ${device.raceLabel.ifEmpty { "no race" }}$suffix",
                                style = MaterialTheme.typography.bodyMedium,
                                // Unreachable overrides whatever unsynced count was last read — that
                                // count is stale the moment a read fails, so trusting it would show a
                                // reassuring green right next to a "couldn't reach" warning.
                                color = when (device.syncStage) {
                                    DeviceSyncStage.BEHIND -> UnsyncedRed
                                    DeviceSyncStage.PULLED -> RelayedOrange
                                    DeviceSyncStage.PUSHED -> SyncedGreen
                                },
                            )
                            // Self pushes straight to the server rather than being "seen"/
                            // "pulled" by this device at all (see DiscoveredDevice.lastPulledAtMillis's
                            // own doc) — showing either against its own row would read as a
                            // malfunction rather than the expected, permanent state it is.
                            if (!device.isSelf) {
                                // Distinct from "Last pulled" just below: this bumps on any
                                // successful contact, whether or not it turned up new data, so
                                // it stays fresh for a device that's simply fully caught up —
                                // "Last pulled" alone would otherwise look stale even though
                                // this device is reaching it fine every check.
                                Text(
                                    "Last seen: ${formatWallClock(device.lastReachableAtMillis)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    "Last pulled: ${device.lastPulledAtMillis?.let { formatWallClock(it) } ?: "never"}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
                // Can't forget yourself — there's no live/persisted entry for self to purge
                // (see MuleSyncEngine.selfDevice's own doc, it's synthesized fresh every time,
                // never folded into discoveredFlow or the known-devices roster at all). A plain
                // clickable Text, not a Button — Material's own minimum touch target on even a
                // TextButton was tall enough to visibly space out every row in this list.
                if (!device.isSelf) {
                    Text(
                        "Forget",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clickable(onClick = withClickSound { onForget(device.deviceId ?: device.deviceKey) }),
                    )
                }
            }
        }
    }
}
