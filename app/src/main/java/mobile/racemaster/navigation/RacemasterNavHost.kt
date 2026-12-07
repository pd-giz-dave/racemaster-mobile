package mobile.racemaster.navigation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import mobile.racemaster.data.db.entity.HistoryMode
import mobile.racemaster.data.settings.AppMode
import mobile.racemaster.ui.beacon.BeaconProgrammerScreen
import mobile.racemaster.ui.beaconidentify.IdentifyFobScreen
import mobile.racemaster.ui.beaconops.BeaconOperationsScreen
import mobile.racemaster.ui.beaconops.RangeCalibrationScreen
import mobile.racemaster.ui.bibsmode.BibsModeDispatcher
import mobile.racemaster.ui.closemode.CloseModeScreen
import mobile.racemaster.ui.components.LocalBackIsHome
import mobile.racemaster.ui.editentry.EditEntryScreen
import mobile.racemaster.ui.help.HelpScreen
import mobile.racemaster.ui.modepicker.ModePickerScreen
import mobile.racemaster.ui.modepicker.NameDeviceScreen
import mobile.racemaster.ui.modepicker.SetupDeviceScreen
import mobile.racemaster.ui.mulemode.MuleModeScreen
import mobile.racemaster.ui.mulemode.LocalServerSetupScreen
import mobile.racemaster.ui.mulemode.MuleServerSetupScreen
import mobile.racemaster.ui.mulemode.SetupOptionsScreen
import mobile.racemaster.ui.racedetails.RaceDetailsScreen
import mobile.racemaster.ui.racehistory.MuleSourceDetailScreen
import mobile.racemaster.ui.racehistory.PeerActivityDetailScreen
import mobile.racemaster.ui.racehistory.ProgressDetailScreen
import mobile.racemaster.ui.racehistory.RaceHistoryDetailScreen
import mobile.racemaster.ui.racehistory.RaceHistoryScreen
import mobile.racemaster.ui.racesetup.SetupRaceScreen
import mobile.racemaster.ui.timemode.EditSplitScreen
import mobile.racemaster.ui.timemode.TimeModeScreen
import java.net.URLDecoder

@Composable
fun RacemasterNavHost(modifier: Modifier = Modifier) {
    val appEntryViewModel: AppEntryViewModel = viewModel(factory = AppEntryViewModel.Factory)
    val startDestinationState by appEntryViewModel.startDestinationState.collectAsStateWithLifecycle()

    when (startDestinationState) {
        is StartDestinationState.Loading -> {
            Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        }

        is StartDestinationState.Ready -> {
            val navController = rememberNavController()

            // No back-press guard, no screen pinning: both were tried and both caused real
            // disruption on actual hardware (a system confirmation dialog interrupting race
            // start, and the OS kicking the user to the home/lock screen when a race stops).
            // Exiting mid-race is now just relying on the operator's own discipline.
            //
            // The mode picker is always the actual navigation root AND always where a cold app
            // launch actually lands, even when a mode is already active for the current race —
            // this used to auto-forward straight into that mode via a one-time LaunchedEffect,
            // but that made every phone's app launch itself the moment of re-entering peer
            // sync's pairing negotiation, including the moment it opens. Confirmed live as a
            // real bug when several phones happened to launch at close to the same time (e.g.
            // right after setting up a race): a multi-way pairing tie that the peer-sync mesh
            // can't always resolve cleanly, since nothing ties phones' launch timing together
            // closely enough to avoid being a toss-up which 2 (if any) end up paired. The
            // operator tapping the picker's own "Start <mode>" button — inherently a deliberate,
            // one-at-a-time action, not a coincidence of several phones' launches — doesn't have
            // that problem in practice.
            // Whether Back from the current screen would only land on Mode Picker — the same place
            // Home goes. ScreenTopBar drops its Back icon then (TODO.md: "only show the back icon
            // if its destination differs from home").
            val currentEntry by navController.currentBackStackEntryAsState()
            val backIsHome = currentEntry != null &&
                navController.previousBackStackEntry?.destination?.route == Routes.MODE_PICKER
            CompositionLocalProvider(LocalBackIsHome provides backIsHome) {
                NavHost(navController = navController, startDestination = Routes.MODE_PICKER, modifier = modifier) {
                    composable(Routes.MODE_PICKER) {
                        ModePickerScreen(
                            onModeSelected = { mode ->
                                navController.navigate(mode.toRoute()) {
                                    popUpTo(Routes.MODE_PICKER) { inclusive = false }
                                }
                            },
                            onSetupRaceNeeded = { navController.navigate(Routes.SETUP_RACE) },
                            onMuleModeSelected = { navController.navigate(Routes.MULE_MODE) },
                            onMuleSetupNeeded = { navController.navigate(Routes.SETUP_OPTIONS) },
                            onReviewPastRaces = { navController.navigate(Routes.RACE_HISTORY) },
                            onHelp = { navController.navigate(Routes.HELP) },
                            onSetupDevice = { navController.navigate(Routes.SETUP_DEVICE) },
                            onBeaconOperations = { navController.navigate(Routes.BEACON_OPERATIONS) },
                        )
                    }
                    composable(Routes.BEACON_OPERATIONS) {
                        BeaconOperationsScreen(
                            onDone = { navController.popBackStack() },
                            onHome = { navController.navigateHome() },
                            onCheck = { navController.navigate(Routes.IDENTIFY_FOB) },
                            onClose = { navController.navigate(Routes.CLOSE_BEACONS) },
                            onSetupRace = { navController.navigate(Routes.SETUP_RACE) },
                            onProgram = { navController.navigate(Routes.PROGRAM_BEACONS) },
                            onRangeCalibration = { navController.navigate(Routes.RANGE_CALIBRATION) },
                        )
                    }
                    composable(Routes.CLOSE_BEACONS) {
                        CloseModeScreen(
                            onHome = { navController.navigateHome() },
                            onEditRace = { raceId -> navController.navigate(Routes.raceDetails(raceId)) },
                        )
                    }
                    composable(Routes.RANGE_CALIBRATION) {
                        RangeCalibrationScreen(
                            onDone = { navController.popBackStack() },
                            onHome = { navController.navigateHome() },
                        )
                    }
                    composable(Routes.HELP) {
                        HelpScreen(onBack = { navController.popBackStack() }, onHome = { navController.navigateHome() })
                    }
                    composable(Routes.SETUP_DEVICE) {
                        SetupDeviceScreen(
                            onDone = { navController.popBackStack() },
                            onHome = { navController.navigateHome() },
                            onSetupName = { navController.navigate(Routes.NAME_DEVICE) },
                            onSetupServer = { navController.navigate(Routes.MULE_SERVER_SETUP) },
                            onOptions = { navController.navigate(Routes.SETUP_OPTIONS) },
                            onSetupRace = { navController.navigate(Routes.SETUP_RACE) },
                            onLocalServerSetup = { navController.navigate(Routes.LOCAL_SERVER_SETUP) },
                        )
                    }
                    composable(Routes.IDENTIFY_FOB) {
                        IdentifyFobScreen(
                            onDone = { navController.popBackStack() },
                            onHome = { navController.navigateHome() },
                        )
                    }
                    composable(Routes.NAME_DEVICE) {
                        NameDeviceScreen(
                            onDone = { navController.popBackStack() },
                            onHome = { navController.navigateHome() },
                        )
                    }
                    composable(Routes.SETUP_RACE) {
                        SetupRaceScreen(
                            onDone = { navController.popBackStack() },
                            onHome = { navController.navigateHome() },
                            onModeStarted = { mode ->
                                navController.navigate(mode.toRoute()) {
                                    popUpTo(Routes.MODE_PICKER) { inclusive = false }
                                }
                            },
                        )
                    }
                    composable(
                        route = Routes.SETUP_OPTIONS_PATTERN,
                        arguments = listOf(navArgument("fromMule") { type = NavType.BoolType; defaultValue = false }),
                    ) { backStackEntry ->
                        val fromMule = backStackEntry.arguments?.getBoolean("fromMule") ?: false
                        SetupOptionsScreen(
                            onDone = { navController.popBackStack() },
                            onHome = { navController.navigateHome() },
                            // See SetupOptionsScreen's own onMuleModeEnabled doc — pops Options off
                            // the back stack (same as Cancel/onDone would) on the way to the
                            // dashboard, rather than leaving it sitting underneath, so Back from
                            // there lands on the Mode Picker like every other mode's own screen does.
                            onMuleModeEnabled = {
                                navController.navigate(Routes.MULE_MODE) {
                                    popUpTo(Routes.MODE_PICKER) { inclusive = false }
                                }
                            },
                            // Only wired when fromMule (see Routes.setupOptions/SetupOptionsScreen's
                            // own onMuleModeDisabled doc) — pops both this screen and the now-idle
                            // Mule Mode dashboard underneath it in one go, landing back on the
                            // already-existing Mode Picker instance rather than pushing a fresh one.
                            onMuleModeDisabled = {
                                if (fromMule) navController.popBackStack(Routes.MODE_PICKER, false)
                            },
                        )
                    }
                    composable(Routes.TIME_MODE) {
                        TimeModeScreen(
                            onHome = { navController.navigateHome() },
                            onEditSplit = { splitId -> navController.navigate(Routes.editSplit(splitId)) },
                            onEditRace = { raceId -> navController.navigate(Routes.raceDetails(raceId)) },
                        )
                    }
                    composable(Routes.BIBS_MODE) {
                        BibsModeDispatcher(
                            onHome = { navController.navigateHome() },
                            onEditRace = { raceId -> navController.navigate(Routes.raceDetails(raceId)) },
                            onEditEntry = { entryId -> navController.navigate(Routes.editEntry(entryId)) },
                        )
                    }
                    composable(
                        route = Routes.EDIT_SPLIT,
                        arguments = listOf(navArgument("splitId") { type = NavType.LongType }),
                    ) { backStackEntry ->
                        val splitId = backStackEntry.arguments?.getLong("splitId") ?: return@composable
                        EditSplitScreen(
                            splitId = splitId,
                            onSaved = { navController.popBackStack() },
                            onCancel = { navController.popBackStack() },
                            onHome = { navController.navigateHome() },
                        )
                    }
                    composable(
                        route = Routes.EDIT_ENTRY,
                        arguments = listOf(navArgument("entryId") { type = NavType.LongType }),
                    ) { backStackEntry ->
                        val entryId = backStackEntry.arguments?.getLong("entryId") ?: return@composable
                        EditEntryScreen(
                            entryId = entryId,
                            onSaved = { navController.popBackStack() },
                            onCancel = { navController.popBackStack() },
                            onHome = { navController.navigateHome() },
                        )
                    }
                    composable(Routes.MULE_MODE) {
                        MuleModeScreen(
                            onHome = { navController.navigateHome() },
                            // fromMule=true — see Routes.setupOptions/SetupOptionsScreen's own
                            // onMuleModeDisabled doc for what this enables once there.
                            onOptions = { navController.navigate(Routes.setupOptions(fromMule = true)) },
                        )
                    }
                    composable(Routes.MULE_SERVER_SETUP) {
                        MuleServerSetupScreen(
                            onDone = { navController.popBackStack() },
                            onHome = { navController.navigateHome() },
                        )
                    }
                    composable(Routes.LOCAL_SERVER_SETUP) {
                        LocalServerSetupScreen(
                            onDone = { navController.popBackStack() },
                            onHome = { navController.navigateHome() },
                        )
                    }
                    composable(Routes.PROGRAM_BEACONS) {
                        BeaconProgrammerScreen(
                            onDone = { navController.popBackStack() },
                            onHome = { navController.navigateHome() },
                        )
                    }
                    composable(
                        route = Routes.RACE_DETAILS,
                        arguments = listOf(navArgument("raceId") { type = NavType.LongType }),
                    ) { backStackEntry ->
                        val raceId = backStackEntry.arguments?.getLong("raceId") ?: return@composable
                        RaceDetailsScreen(
                            existingRaceId = raceId,
                            // A mode-only-or-unchanged relocate pops back onto the same mode screen
                            // as always — it's still showing the right race, live. A mode-CHANGING
                            // relocate instead lands on Mode Picker (same idiom RaceHistoryScreen's
                            // own onRaceResumed already uses) rather than popping back onto the mode
                            // screen just left — that screen has no way to know its race switched to
                            // a different mode out from under it (see RaceDetailsScreen's own
                            // onSaved doc), so staying there would strand the operator looking at a
                            // stale screen with no path to the new mode but backing out manually.
                            onSaved = { modeChanged ->
                                if (modeChanged) navController.popBackStack(Routes.MODE_PICKER, false)
                                else navController.popBackStack()
                            },
                            onCancel = { navController.popBackStack() },
                            onHome = { navController.navigateHome() },
                        )
                    }
                    composable(Routes.RACE_HISTORY) {
                        RaceHistoryScreen(
                            onBack = { navController.popBackStack() },
                            onRaceSelected = { raceId -> navController.navigate(Routes.raceHistoryDetail(raceId)) },
                            onMuleSourceSelected = { raceLabel, sourceDeviceId ->
                                navController.navigate(Routes.muleSourceDetail(raceLabel, sourceDeviceId))
                            },
                            onProgressSelected = { raceId -> navController.navigate(Routes.progressDetail(raceId)) },
                            onPeerActivitySelected = { peer ->
                                navController.navigate(
                                    Routes.peerActivityDetail(
                                        peer.raceGroupId, peer.mode, peer.originDeviceId, peer.raceLabel, peer.originDeviceName,
                                    ),
                                )
                            },
                            // Resuming a past race lands back on the Mode Picker (not straight into
                            // a mode) — the operator picks whichever mode that race was recording
                            // in, same as landing there for any other already-active race; see
                            // RaceHistoryViewModel.resumeRace's own doc.
                            onRaceResumed = { navController.popBackStack(Routes.MODE_PICKER, false) },
                            onHome = { navController.navigateHome() },
                        )
                    }
                    composable(
                        route = Routes.RACE_HISTORY_DETAIL,
                        arguments = listOf(navArgument("raceId") { type = NavType.LongType }),
                    ) { backStackEntry ->
                        val raceId = backStackEntry.arguments?.getLong("raceId") ?: return@composable
                        RaceHistoryDetailScreen(
                            raceId = raceId,
                            onBack = { navController.popBackStack() },
                            onHome = { navController.navigateHome() },
                        )
                    }
                    composable(
                        route = Routes.PROGRESS_DETAIL,
                        arguments = listOf(navArgument("raceId") { type = NavType.LongType }),
                    ) { backStackEntry ->
                        val raceId = backStackEntry.arguments?.getLong("raceId") ?: return@composable
                        ProgressDetailScreen(
                            raceId = raceId,
                            onBack = { navController.popBackStack() },
                            onHome = { navController.navigateHome() },
                        )
                    }
                    composable(
                        route = Routes.MULE_SOURCE_DETAIL,
                        arguments = listOf(
                            navArgument("raceLabel") { type = NavType.StringType },
                            navArgument("sourceDeviceId") { type = NavType.StringType },
                        ),
                    ) { backStackEntry ->
                        val encodedRaceLabel = backStackEntry.arguments?.getString("raceLabel") ?: return@composable
                        val encodedSourceDeviceId = backStackEntry.arguments?.getString("sourceDeviceId") ?: return@composable
                        MuleSourceDetailScreen(
                            raceLabel = URLDecoder.decode(encodedRaceLabel, "UTF-8"),
                            sourceDeviceId = URLDecoder.decode(encodedSourceDeviceId, "UTF-8"),
                            onBack = { navController.popBackStack() },
                            onHome = { navController.navigateHome() },
                        )
                    }
                    composable(
                        route = Routes.PEER_ACTIVITY_DETAIL,
                        arguments = listOf(
                            navArgument("raceGroupId") { type = NavType.StringType },
                            navArgument("mode") { type = NavType.StringType },
                            navArgument("originDeviceId") { type = NavType.StringType },
                            navArgument("raceLabel") { type = NavType.StringType },
                            navArgument("originDeviceName") { type = NavType.StringType },
                        ),
                    ) { backStackEntry ->
                        val encodedRaceGroupId = backStackEntry.arguments?.getString("raceGroupId") ?: return@composable
                        val mode = backStackEntry.arguments?.getString("mode")?.let { HistoryMode.valueOf(it) } ?: return@composable
                        val encodedOriginDeviceId = backStackEntry.arguments?.getString("originDeviceId") ?: return@composable
                        val encodedRaceLabel = backStackEntry.arguments?.getString("raceLabel") ?: return@composable
                        val encodedOriginDeviceName = backStackEntry.arguments?.getString("originDeviceName") ?: return@composable
                        PeerActivityDetailScreen(
                            raceGroupId = URLDecoder.decode(encodedRaceGroupId, "UTF-8"),
                            mode = mode,
                            originDeviceId = URLDecoder.decode(encodedOriginDeviceId, "UTF-8"),
                            raceLabel = URLDecoder.decode(encodedRaceLabel, "UTF-8"),
                            originDeviceName = URLDecoder.decode(encodedOriginDeviceName, "UTF-8"),
                            onBack = { navController.popBackStack() },
                            onHome = { navController.navigateHome() },
                        )
                    }
                }
            }
        }
    }
}

// Mule syncing is no longer part of AppMode (see SettingsRepository.muleSyncEnabled's own doc),
// so it has no route here — this only ever routes a *recording* mode, and Routes.MULE_MODE is
// reached directly via ModePickerScreen's own onMuleModeSelected instead, independent of this.
// Count/Close no longer have their own route either (see AppMode's own doc on the amalgamation)
// — Routes.BIBS_MODE's own BibsModeDispatcher is what picks CountModeScreen/CloseModeScreen/
// Bibs' own keypad UI from here, purely by the race's current location.
private fun AppMode?.toRoute(): String = when (this) {
    AppMode.TIME -> Routes.TIME_MODE
    AppMode.BIBS -> Routes.BIBS_MODE
    null -> Routes.MODE_PICKER
}

// The one general-purpose "jump straight to Mode Picker, skipping whatever's in between"
// helper — generalizes the popBackStack(MODE_PICKER, inclusive=false) idiom already used a few
// places below (onMuleModeDisabled, onRaceResumed, onSaved's mode-changed branch) into something
// every screen's own Home action can call. Mode Picker is always already on the stack under
// every other screen (it's the sole start destination), so this is always a plain pop, never a
// fresh navigate — unlike the old navigateToModePicker() this replaces, which used to wipe the
// entire stack via popUpTo(0), destroying and recreating Mode Picker itself even though it was
// already sitting right there.
private fun NavHostController.navigateHome() {
    popBackStack(Routes.MODE_PICKER, false)
}