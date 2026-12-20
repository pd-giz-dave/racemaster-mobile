package mobile.racemaster.bibsmode

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import mobile.racemaster.MainActivity
import mobile.racemaster.entrylog.ActionPickerDialog
import mobile.racemaster.entrylog.EntryLogList
import mobile.racemaster.entrylog.EntryModeHeaderInfo
import mobile.racemaster.entrylog.HistoryAction
import mobile.racemaster.entrylog.NON_ENTRY_ACTIONS
import mobile.racemaster.entrylog.displayName
import mobile.racemaster.help.HelpTopics
import mobile.racemaster.peersync.PeerSyncEngine
import mobile.racemaster.platformstatus.BtPollingStatus
import mobile.racemaster.uikit.ModeScreenTopBar
import mobile.racemaster.uikit.ResetButton
import mobile.racemaster.uikit.UndoLastButton
import mobile.racemaster.uikit.rememberListClickGuard
import mobile.racemaster.uikit.startButtonLabel
import mobile.racemaster.util.formatBibsSoFarText
import mobile.racemaster.util.withClickSound

private const val BUTTON_HEIGHT_DP = 48

// Default Material button horizontal padding (24dp/side) leaves almost no room for text once
// three buttons share a row — cut it down instead of shrinking the font, so labels like
// "Event"/"Reset" stay readable.
private val BUTTON_ROW_CONTENT_PADDING = PaddingValues(horizontal = 4.dp, vertical = 8.dp)

// Deliberately much smaller than BUTTON_HEIGHT_DP (48dp, used by the Event/Reset/Undo row) —
// this selector sits in the row that used to be a bare Text showing the current digits, so it's
// sized to roughly match that text's own line height rather than grow the row.
private val DEFAULT_ACTION_BUTTON_HEIGHT_DP = 36.dp
private val DEFAULT_ACTION_BUTTON_PADDING = PaddingValues(horizontal = 6.dp, vertical = 0.dp)

// Bibs Mode's compact, always-visible selector for which HistoryAction a bib's 3rd digit
// auto-saves as by default (see BibsModeViewModel.onDigit) — distinct from the Event button's
// ActionPickerDialog, which stays a full modal list for manual, after-the-fact correction. This
// one trades a full picker for "a single tap changes the default, right here, with the active
// choice always visible" per TODO.md's own requirement, at the cost of only offering the three
// bib-required actions (BIBS_DEFAULT_ACTION_OPTIONS) rather than the full marker list. [options]
// is that same list already narrowed by isBibsActionAllowedAtLocation for the race's current
// location (see BibsModeUiState.defaultActionOptions) — just one button at a CP or at Start, two at Finish.
@Composable
private fun DefaultBibsActionSelector(
    selected: HistoryAction,
    options: List<HistoryAction>,
    onSelect: (HistoryAction) -> Unit,
    enabled: Boolean,
) {
    // A single option (Start at the Start location, which records only starts) is not a choice, so it is a label, not a
    // button: one that does nothing when tapped reads as broken. Group starts (Seniors, Juniors, ...) are under Event.
    if (options.size == 1) {
        val action = options.first()
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
            modifier = Modifier.height(DEFAULT_ACTION_BUTTON_HEIGHT_DP),
        ) {
            Box(modifier = Modifier.padding(horizontal = 20.dp), contentAlignment = Alignment.Center) {
                Text(
                    if (action == HistoryAction.START) "Starting" else action.displayName(),
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        }
        return
    }
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        options.forEach { action ->
            val buttonModifier = Modifier.height(DEFAULT_ACTION_BUTTON_HEIGHT_DP)
            if (action == selected) {
                Button(
                    onClick = withClickSound { onSelect(action) },
                    enabled = enabled,
                    contentPadding = DEFAULT_ACTION_BUTTON_PADDING,
                    modifier = buttonModifier,
                ) { Text(action.displayName(), style = MaterialTheme.typography.labelSmall) }
            } else {
                OutlinedButton(
                    onClick = withClickSound { onSelect(action) },
                    enabled = enabled,
                    contentPadding = DEFAULT_ACTION_BUTTON_PADDING,
                    modifier = buttonModifier,
                ) { Text(action.displayName(), style = MaterialTheme.typography.labelSmall) }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BibsModeScreen(
    onHome: () -> Unit,
    onEditRace: (raceId: Long) -> Unit,
    onEditEntry: (entryId: Long) -> Unit,
    viewModel: BibsModeViewModel = viewModel(factory = BibsModeViewModel.Factory),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val deviceName by viewModel.deviceName.collectAsStateWithLifecycle()
    val btPollingStatus by viewModel.btPollingStatus.collectAsStateWithLifecycle()
    val nearbyPeerNames by viewModel.nearbyPeerNames.collectAsStateWithLifecycle()
    val selectedPeerNames by viewModel.selectedPeerNames.collectAsStateWithLifecycle()
    val peerChoices by viewModel.peerChoices.collectAsStateWithLifecycle()
    val excludedNotice by viewModel.excludedNotice.collectAsStateWithLifecycle()
    val tooCrowdedPeerNames by viewModel.tooCrowdedPeerNames.collectAsStateWithLifecycle()
    val crowdCheckPending by viewModel.crowdCheckPending.collectAsStateWithLifecycle()
    val startRefusal by viewModel.startRefusal.collectAsStateWithLifecycle()

    // GO (the keypad's bottom-right key, Start location only) is also what a hardware trigger fires — the volume keys, a USB or
    // Bluetooth clicker — exactly like Time Mode's split (see MainActivity.onExternalSplitTrigger). Elsewhere entry is
    // bib-driven and auto-saving, so there is nothing for a key to stand in for and the keys keep their normal behaviour.
    val activity = LocalActivity.current as MainActivity
    val currentOnGo by rememberUpdatedState(viewModel::onGo)
    val externalGoEnabled by rememberUpdatedState(uiState.goVisible && uiState.goTarget != null)
    DisposableEffect(activity, uiState.goVisible) {
        if (uiState.goVisible) {
            activity.onExternalSplitTrigger = { if (externalGoEnabled) currentOnGo() }
        }
        onDispose { if (uiState.goVisible) activity.onExternalSplitTrigger = null }
    }

    // TODO.md's "the dropped ones should detect they've been dropped and exit count mode" (the
    // same requirement applies to Bibs/Pen/Close) — some OTHER pair of same-group phones has
    // already mutually agreed to sync with each other (see PeerSyncEngine.excludedNotice's own
    // doc), so this device isn't part of any pair. Bibs Mode has no dedicated "stop" dialog of
    // its own (unlike Count — see CountModeScreen), so dismissing goes straight home, same as
    // ModeScreenTopBar's own Home icon already does with no further confirmation.
    excludedNotice?.let { notice ->
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Not selected for peer sync") },
            text = {
                Text(
                    "${notice.pairedName1} and ${notice.pairedName2} paired up with each other instead. " +
                        "Returning to Mode Picker.",
                )
            },
            confirmButton = {
                Button(onClick = withClickSound(onHome)) { Text("OK") }
            },
        )
    }

    // Beacon timing at Start: the bib typed has no beacon in range (or none issued). Nothing has been recorded; the operator
    // either cancels (the runner may not be wearing it) or starts the bib anyway, which is recorded flagged "no-beacon".
    startRefusal?.let { refusal ->
        val bib = "%03d".format(refusal.bibNumber)
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Start refused — bib $bib") },
            text = {
                Text(
                    if (refusal.beaconNumber != null) {
                        "Beacon ${"%03d".format(refusal.beaconNumber)} is not in range. The runner may not be wearing it. " +
                            "Start anyway only if you are sure."
                    } else {
                        "No beacon is issued to bib $bib. Start anyway only if you are sure."
                    },
                )
            },
            confirmButton = {
                Button(onClick = withClickSound(viewModel::startAnyway)) { Text("Start anyway") }
            },
            dismissButton = {
                OutlinedButton(onClick = withClickSound(viewModel::dismissStartRefusal)) { Text("Cancel") }
            },
        )
    }

    // See BibsModeViewModel.tooCrowdedPeerNames. Unlike the dialog above this never leaves the mode stopped: OK goes home and the
    // race stays resumable, matching Count Mode's "Already too many phones here". Not shown while the excluded dialog is.
    if (excludedNotice == null) tooCrowdedPeerNames?.let { names ->
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Already too many phones here") },
            text = {
                Text(
                    "${names.joinToString(" and ")} already appear to be paired here. " +
                        "Ask one of them to exit Bibs Mode, then try again.",
                )
            },
            confirmButton = {
                Button(onClick = withClickSound(onHome)) { Text("OK") }
            },
        )
    }

    Scaffold(
        topBar = {
            ModeScreenTopBar(
                title = "Bibs Mode",
                thisRaceEnabled = uiState.raceId != null,
                onThisRace = { uiState.raceId?.let(onEditRace) },
                onHome = onHome,
                helpTopic = HelpTopics.BibsMode,
            )
        },
        // MainActivity's outer Scaffold (no bottomBar) already reserves the navigation
        // bar's bottom inset for every screen — without this, this inner Scaffold's own
        // default contentWindowInsets reserves it a second time, wasting a whole nav-bar
        // height of blank space above the system bar and leaving less room for the list.
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
    ) { padding ->
        BibsModeContent(
            uiState = uiState,
            deviceName = deviceName,
            nearbyPeerNames = nearbyPeerNames,
            pairedPeerNames = selectedPeerNames,
            peerChoices = peerChoices,
            onPeerSelectedChanged = viewModel::setPeerSelected,
            btPollingStatus = btPollingStatus,
            onStart = viewModel::startBibsMode,
            startEnabled = !crowdCheckPending && tooCrowdedPeerNames == null && excludedNotice == null,
            onDigit = viewModel::onDigit,
            onDefaultBibsActionSelected = viewModel::onDefaultBibsActionSelected,
            onGo = viewModel::onGo,
            onClear = viewModel::onClear,
            onEventTypeSelected = viewModel::onEventTypeSelected,
            onReset = viewModel::resetBibsMode,
            onUndo = viewModel::undoLast,
            onEditEntry = onEditEntry,
            onGoToLocation = viewModel::goToLocation,
            // Top kept tight (vertical space is scarce — the gap between the top bar's title and
            // this header's first line should cost as little as possible); bottom stays a bit
            // more generous as the transition into the keypad/button row below.
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .imePadding()
                .padding(start = 12.dp, end = 12.dp, top = 2.dp, bottom = 6.dp),
        )
    }
}

@Composable
private fun BibsModeContent(
    uiState: BibsModeUiState,
    deviceName: String?,
    nearbyPeerNames: List<String>,
    pairedPeerNames: List<String>,
    peerChoices: List<PeerSyncEngine.SelectablePeer>,
    onPeerSelectedChanged: (shortDeviceId: Long, selected: Boolean) -> Unit,
    btPollingStatus: BtPollingStatus,
    onStart: () -> Unit,
    startEnabled: Boolean,
    onDigit: (Int) -> Unit,
    onDefaultBibsActionSelected: (HistoryAction) -> Unit,
    onGo: () -> Unit,
    onClear: () -> Unit,
    onEventTypeSelected: (HistoryAction) -> Unit,
    onReset: () -> Unit,
    onUndo: () -> Unit,
    onEditEntry: (entryId: Long) -> Unit,
    onGoToLocation: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    // BoxWithConstraints (not a fixed dp budget) is what makes the header/list split adapt
    // to whatever screen the app is running on: maxHeight below is the actual measured space
    // available for this content on THIS device. The header gets everything except a fixed
    // floor reserved for the list — not an even split — because a flat 50/50 turned out to
    // clip the header's full keypad+buttons even on a tall phone (XCover) where there was
    // never a problem: the header naturally wants ~80% of the space, and on a tall screen
    // that 80% is still generously more than the list's floor in absolute terms, so it fits
    // without scrolling exactly as before. Only on a short screen (e.g. the Cubot), where
    // the header's natural content would eat the floor too, does the cap actually bind.
    BoxWithConstraints(modifier = modifier) {
        val minListHeight = 140.dp
        val headerMaxHeight = (maxHeight - minListHeight).coerceAtLeast(0.dp)
        // Tightened from 4dp (vertical space is scarce) — matches CountModeScreen's own 2dp
        // list-body convention.
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            var showEventPicker by remember { mutableStateOf(false) }
            val listClickGuard = rememberListClickGuard()

            // The header (title/keypad/buttons) is itself scrollable so the quick-entry keypad
            // can scroll out of view on a short screen — there's no time pressure entering
            // bibs, runners can wait in the finish funnel while a bib is being recorded.
            // Editing an already-recorded entry is a separate, dedicated screen (see
            // EditEntryScreen) rather than composed inline here — that inline editor used to
            // live inside this very header's own height-capped, ime-inset-driven scroll
            // region, which confirmed in the field on a Cubot that imePadding()/
            // WindowInsets.ime don't reliably report the keyboard's real height, leaving
            // Save/Cancel genuinely unreachable there.
            val headerScrollState = rememberScrollState()

            // TODO.md: "to allow more room for the list, move the divider up such that when the top part is scrolled to its limit
            // just the keypad and button/prompt line is visible". Once the prompt row, keypad and button row have been measured,
            // the header is capped at exactly their height — the info lines above them scroll away — and it opens scrolled to
            // that limit, so the list gets everything else. [controlsHeightPx] is 0 until the first measure, so the old cap holds
            // for that frame.
            var controlsHeightPx by remember { mutableIntStateOf(0) }
            val density = LocalDensity.current
            val controlsHeight = with(density) { controlsHeightPx.toDp() }
            val pinControls = uiState.started && controlsHeightPx > 0
            val effectiveHeaderMax = if (pinControls) minOf(headerMaxHeight, controlsHeight) else headerMaxHeight
            LaunchedEffect(pinControls) {
                if (pinControls) headerScrollState.scrollTo(headerScrollState.maxValue)
            }

            Column(
                // Capped so the list below always keeps its floor (see BoxWithConstraints
                // above) — on a short screen where the header's natural content (text lines
                // + keypad + buttons) would otherwise eat the whole screen, this caps it and
                // its own verticalScroll takes over. On a screen tall enough that the header
                // already fits under the cap, heightIn(max=) doesn't force it larger — it
                // just stays its natural size, so the list gets whatever's left over exactly
                // as before.
                modifier = Modifier.heightIn(max = effectiveHeaderMax).verticalScroll(headerScrollState),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                EntryModeHeaderInfo(
                    deviceName = deviceName,
                    nearbyPeerNames = nearbyPeerNames,
                    pairedPeerNames = pairedPeerNames,
                    peerChoices = peerChoices,
                    onPeerSelectedChanged = onPeerSelectedChanged,
                    raceLabel = uiState.raceLabel,
                    raceLocation = uiState.raceLocation,
                    nextSplitNumber = uiState.nextSplitNumber,
                    dupCount = uiState.dupCount,
                    unsyncedCount = uiState.unsyncedCount,
                    lastSyncedAtMillis = uiState.lastSyncedAtMillis,
                    soFarText = formatBibsSoFarText(uiState.entries.count { it.type !in NON_ENTRY_ACTIONS }),
                    expectedCount = uiState.expectedCount,
                    outstandingCount = uiState.outstandingCount,
                    duplicateBibNumbers = uiState.duplicateBibNumbers,
                    outstandingBibs = uiState.outstandingBibs,
                    unexpectedBibNumbers = uiState.unexpectedBibNumbers,
                    serverStatus = uiState.serverStatus,
                    btPollingStatus = btPollingStatus,
                    otherOpenLocations = uiState.otherOpenLocations,
                    onGoToLocation = onGoToLocation,
                )
                if (!uiState.started) {
                    // Nothing recorded yet for this segment (a fresh race, a race switched
                    // into from a different mode, or one just Reset) — side-effect-free to
                    // just look at, exactly like Time Mode's own pre-Start state. Nothing
                    // below is written until this is pressed (see
                    // BibsModeRepository.startBibsMode). Always enabled, not gated on
                    // uiState.raceId — reaching this screen at all already implies an active
                    // race (see ModePickerViewModel.handleStartTap), so a transiently-null
                    // uiState.raceId (this per-race flow catching up after a Reset/Relocate)
                    // must never flicker this disabled; the label's own location suffix is
                    // what tells the operator which location Start is about to record into.
                    Button(
                        onClick = withClickSound(onStart),
                        enabled = startEnabled,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(96.dp),
                    ) { Text(startButtonLabel("START", uiState.raceLocation), style = MaterialTheme.typography.displaySmall) }
                } else {
                    Column(
                        modifier = Modifier.onSizeChanged { controlsHeightPx = it.height },
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            DefaultBibsActionSelector(
                                selected = uiState.defaultBibsAction,
                                options = uiState.defaultActionOptions,
                                onSelect = onDefaultBibsActionSelected,
                                enabled = uiState.raceId != null,
                            )
                            Text(
                                text = uiState.currentDigits.ifEmpty { "Enter bib" },
                                style = MaterialTheme.typography.headlineSmall,
                                textAlign = TextAlign.End,
                                modifier = Modifier.weight(1f),
                            )
                        }

                        DigitKeypad(
                            // A digit tap may be the 3rd one, which auto-saves — trigger the list's
                            // click guard here, before that async save, same as every other
                            // record-triggering tap (see ListClickGuard's own doc for why it must be
                            // this early).
                            onDigit = { digit -> listClickGuard.trigger(); onDigit(digit) },
                            onClear = onClear,
                            onGo = if (uiState.goVisible) onGo else null,
                            goEnabled = uiState.goTarget != null,
                            enabled = uiState.raceId != null,
                            buttonHeight = 52.dp,
                            spacing = 4.dp,
                        )

                        // No Submit button — every bib auto-saves the moment its 3rd digit is typed,
                        // as whichever action DefaultBibsActionSelector above currently has selected
                        // (see BibsModeViewModel.onDigit); Event is what corrects it afterward if the
                        // default guessed wrong.
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedButton(
                                onClick = withClickSound { showEventPicker = true },
                                enabled = uiState.raceId != null,
                                contentPadding = BUTTON_ROW_CONTENT_PADDING,
                                modifier = Modifier.weight(1f).height(BUTTON_HEIGHT_DP.dp),
                            ) { Text("Event") }
                            ResetButton(
                                resetDescription = "Closes out everything recorded since this segment started — nothing is deleted, every bib entry stays in Race History. Reset again to walk back through earlier segments the same way.",
                                onReset = onReset,
                                enabled = uiState.raceId != null,
                                contentPadding = BUTTON_ROW_CONTENT_PADDING,
                                modifier = Modifier.weight(1f).height(BUTTON_HEIGHT_DP.dp),
                            )
                            UndoLastButton(
                                enabled = uiState.raceId != null && uiState.canUndo,
                                onClick = onUndo,
                                contentPadding = BUTTON_ROW_CONTENT_PADDING,
                                modifier = Modifier.weight(1f).height(BUTTON_HEIGHT_DP.dp),
                            )
                        }
                    }

                    if (showEventPicker) {
                        ActionPickerDialog(
                            options = uiState.eventOptions,
                            current = uiState.entries.firstOrNull()?.type ?: uiState.defaultBibsAction,
                            onSelect = { type ->
                                listClickGuard.trigger()
                                onEventTypeSelected(type)
                                showEventPicker = false
                            },
                            onDismiss = { showEventPicker = false },
                        )
                    }
                }
            }

            if (uiState.started) {
                HorizontalDivider()
                if (uiState.beaconTiming) {
                    // Column 1 is the start events as ever; column 2 is who is in range and has not started, nearest first.
                    Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        EntryLogList(
                            entries = uiState.entries,
                            onEntryClick = { onEditEntry(it.id) },
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                            clickGuard = listClickGuard,
                        )
                        VerticalDivider(modifier = Modifier.padding(horizontal = 4.dp))
                        NearbyUnstartedColumn(uiState.nearbyUnstarted, modifier = Modifier.weight(0.8f).fillMaxHeight())
                    }
                } else {
                    EntryLogList(
                        entries = uiState.entries,
                        onEntryClick = { onEditEntry(it.id) },
                        modifier = Modifier.weight(1f),
                        clickGuard = listClickGuard,
                    )
                }
            }
        }
    }
}

/** Beacon timing at Start, column 2: the bibs whose beacons are in range and who have not started, nearest first. */
@Composable
private fun NearbyUnstartedColumn(nearby: List<NearbyStartUi>, modifier: Modifier = Modifier) {
    Column(modifier = modifier) {
        Text("Nearby, not started (${nearby.size})", style = MaterialTheme.typography.labelMedium)
        if (nearby.isEmpty()) {
            Text("None in range.", style = MaterialTheme.typography.bodySmall)
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                items(nearby, key = { it.beaconNumber }) { runner ->
                    Text(
                        "%03d".format(runner.bibNumber) + "  ·  %.1fm".format(runner.distanceMeters),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }
}
