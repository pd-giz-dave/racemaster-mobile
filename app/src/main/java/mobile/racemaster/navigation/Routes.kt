package mobile.racemaster.navigation








object Routes {
    const val MODE_PICKER = "mode_picker"
    const val TIME_MODE = "time_mode"
    // Count/Close no longer have their own routes (TODO.md: "amalgamate Bibs, Count and Close
    // modes" — see AppMode's own doc) — this one route now dispatches to CountModeScreen,
    // CloseModeScreen, or Bibs' own keypad UI purely by the race's current location ("Pen",
    // "Close", or anything else), see RacemasterNavHost's own doc for the dispatcher composable.
    const val BIBS_MODE = "bibs_mode"
    const val MULE_MODE = "mule_mode"
    const val RACE_HISTORY = "race_history"
    const val RACE_HISTORY_DETAIL = "race_history_detail/{raceId}"
    const val MULE_SOURCE_DETAIL = "mule_source_detail/{raceLabel}/{sourceDeviceId}"
    const val PEER_ACTIVITY_DETAIL =
        "peer_activity_detail/{raceGroupId}/{mode}/{originDeviceId}/{raceLabel}/{originDeviceName}"
    const val PROGRESS_DETAIL = "progress_detail/{raceId}"
    // Rename-only now (see RaceDetailsScreen's own doc — course/bib fields dropped, creation
    // moved to Setup Race) — always an existing race, no more `mode`/nullable-raceId sentinel.
    const val RACE_DETAILS = "race_details/{raceId}"
    const val HELP = "help"
    const val SETUP_DEVICE = "setup_device"
    const val NAME_DEVICE = "name_device"
    // Below Setup Device's own Options button (see TODO.md's phase 1) — the one place a race
    // now gets created, independent of mode selection.
    const val SETUP_RACE = "setup_race"
    const val MULE_SERVER_SETUP = "mule_server_setup"
    // TODO.md's "Mule mode tweak" — pairing/token/address for the web app's WiFi connection,
    // distinct from MULE_SERVER_SETUP above (the unrelated remote-server login).
    const val LOCAL_SERVER_SETUP = "local_server_setup"

    // Mode Picker's "Beacons" button lands here, not straight on any one operation — see
    // BeaconOperationsScreen's own doc for why a hub beat a 4th top-level button.
    const val BEACON_OPERATIONS = "beacon_operations"
    const val PROGRAM_BEACONS = "program_beacons"
    // Registration-desk read-only utility — see IdentifyFobScreen's own doc. Separate from
    // PROGRAM_BEACONS: that screen programs a beacon, this one just reads an already-programmed
    // one's number back off it.
    const val IDENTIFY_FOB = "identify_fob"
    // Post-race tidy-up (TODO.md's "finish mode") — kept as an ad-hoc shortcut usable regardless
    // of the active race's own mode, alongside BIBS_MODE's own Setup-Race-driven path to the
    // same screen once the race's location is "Close"; both resolve to the same CloseModeScreen
    // (see that screen's own doc).
    const val CLOSE_BEACONS = "close_beacons"
    // TODO.md's "Bluetooth Beacon range estimation" section — see RangeCalibrationScreen's own
    // doc; a data-collection tool, not a race-day operation.
    const val RANGE_CALIBRATION = "range_calibration"

    // Bare path — every existing caller that just wants plain Options (Setup Device's own
    // Options button, the Mode Picker's Mule-off-routes-here flow) keeps navigating here
    // unchanged; fromMule defaults to false via SETUP_OPTIONS_PATTERN's own navArgument.
    const val SETUP_OPTIONS = "setup_options"

    // Registration-only pattern (see RacemasterNavHost's own composable(route = ...) for this) —
    // never navigate() to this string directly, use SETUP_OPTIONS or setupOptions() instead.
    const val SETUP_OPTIONS_PATTERN = "setup_options?fromMule={fromMule}"

    const val EDIT_SPLIT = "edit_split/{splitId}"
    const val EDIT_ENTRY = "edit_entry/{entryId}"

    fun raceHistoryDetail(raceId: Long) = "race_history_detail/$raceId"

    fun progressDetail(raceId: Long) = "progress_detail/$raceId"

    // fromMule=true is what lets Options tell a Disable tap to pop all the way back to the Mode
    // Picker (past both Options and the now-pointless Mule Mode dashboard underneath it) — see
    // SetupOptionsScreen's own onMuleModeDisabled doc. Only MuleModeScreen's own "Options" button
    // navigates here; every other entry point (Setup Device's Options button, the Mode Picker's
    // own Mule-off routing) uses the plain SETUP_OPTIONS constant instead, where a Disable tap
    // stays put — reachable from any mode, disabling shouldn't yank the operator away from
    // whatever they were actually doing there.
    fun setupOptions(fromMule: Boolean) = "setup_options?fromMule=$fromMule"

    // A dedicated screen for editing a single Time Mode split's note — see EditSplitScreen's
    // own doc for why this replaced composing the editor inline over the live splits list.
    fun editSplit(splitId: Long) = "edit_split/$splitId"

    // Bibs Mode's own edit-entry screen (CP Mode used to share this route too, picking its own
    // repository/action-type options via a `mode` arg — removed along with CP Mode itself, see
    // TODO.md: "A rationalisation").
    fun editEntry(entryId: Long) = "edit_entry/$entryId"

    // raceLabel is free-form user text (race names can contain spaces/punctuation), so it
    // must be URL-encoded to travel safely as a nav argument. sourceDeviceId disambiguates
    // between two different physical devices that happen to share the same raceLabel (see
    // PulledRecordDao.PulledSourceSummary's own doc) — encoded too even though today's ids are
    // URL-safe already, for consistency and future-proofing.
    fun muleSourceDetail(raceLabel: String, sourceDeviceId: String) =
        "mule_source_detail/${java.net.URLEncoder.encode(raceLabel, "UTF-8")}/" +
            java.net.URLEncoder.encode(sourceDeviceId, "UTF-8")

    // raceGroupId is an opaque-but-punctuated string (see PeerSyncRepository.groupKey's own
    // doc — colons), so it needs URL-encoding like raceLabel does above; mode's own enum name
    // has no special characters and travels as-is, same as HistoryMode is passed elsewhere.
    fun peerActivityDetail(raceGroupId: String, mode: mobile.racemaster.entrylog.HistoryMode, originDeviceId: String, raceLabel: String, originDeviceName: String) =
        "peer_activity_detail/${java.net.URLEncoder.encode(raceGroupId, "UTF-8")}/${mode.name}/" +
            "${java.net.URLEncoder.encode(originDeviceId, "UTF-8")}/${java.net.URLEncoder.encode(raceLabel, "UTF-8")}/" +
            java.net.URLEncoder.encode(originDeviceName, "UTF-8")

    fun raceDetails(raceId: Long) = "race_details/$raceId"
}