package mobile.racemaster.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import mobile.racemaster.entrylog.HistoryAction
import mobile.racemaster.util.generateDeviceName

@Serializable
data class ServerSetupDraft(val url: String, val username: String, val password: String)

// What the operator has typed/picked into Setup Race before Save — kept separate from a real
// RaceEntity (which doesn't exist yet at this point) so the form survives navigating away and
// back (e.g. via Setup Device) without losing progress, same sticky-draft convention
// ServerSetupDraft above already established for the Setup Server form.
@Serializable
data class SetupRaceDraft(val name: String = "", val location: String = "", val mode: String? = null)

// Capped so History picker menus stay a manageable length and DataStore doesn't accumulate an
// unbounded JSON blob over a device's lifetime — most-recent-first, oldest entries drop off.
private const val MAX_HISTORY_ENTRIES = 20

// Offered in the Location field's history dropdown even before the operator has ever typed
// one — the common finish/start/checkpoint/pen/close stations, in course order (TODO.md:
// "amalgamate Bibs, Count and Close modes" — "Pen"/"Close" are Bibs-valid locations ahead of that
// amalgamation actually changing what Bibs Mode's own screen does at them). See locationHistory's
// own doc.
private val DEFAULT_LOCATIONS = listOf("Pen", "Start") + (1..9).map { "CP$it" } + listOf("Finish", "Close")

// See SettingsRepository.raceStaleAfterDays's own doc.
const val DEFAULT_RACE_STALE_AFTER_DAYS = 2

// See SettingsRepository.pingIntervalSeconds's own doc.
const val DEFAULT_PING_INTERVAL_SECONDS = 60

// See SettingsRepository.bibsAutoSaveAction's own doc. Not `const` — an enum reference isn't a
// Kotlin compile-time constant the way the Int defaults above are.
val DEFAULT_BIBS_AUTO_SAVE_ACTION: HistoryAction = HistoryAction.FINISH

// See SettingsRepository.bibSpeechVoice's own doc. No inherent reason to prefer one — picked
// FEMALE only so the setting has *some* deterministic value before an operator ever touches it.
val DEFAULT_BIB_SPEECH_VOICE: BibVoice = BibVoice.FEMALE

// See SettingsRepository.beaconIdentifyDistanceMeters's own doc — deliberately tight (TODO.md's
// own point 2: "much tighter at registration" than race-time detection) so IdentifyFobScreen
// doesn't accidentally read a neighbouring beacon in a box/cluster of them.
const val DEFAULT_BEACON_IDENTIFY_DISTANCE_METERS = 0.5

class SettingsRepository(
    private val dataStore: DataStore<Preferences>,
) {
    private object Keys {
        val APP_MODE = stringPreferencesKey("app_mode")
        val MULE_SYNC_ENABLED = booleanPreferencesKey("mule_sync_enabled")
        val ACTIVE_RACE_ID = longPreferencesKey("active_race_id")
        val DEVICE_ID = stringPreferencesKey("device_id")
        val DEVICE_NAME = stringPreferencesKey("device_name")
        val SERVER_BASE_URL = stringPreferencesKey("server_base_url")
        val AUTH_TOKEN = stringPreferencesKey("auth_token")
        val AUTH_USERNAME = stringPreferencesKey("auth_username")
        val AUTO_SYNC_STOPPED = booleanPreferencesKey("auto_sync_stopped")
        val BLUETOOTH_OFF = booleanPreferencesKey("bluetooth_off")
        val SERVER_SYNC_OFF = booleanPreferencesKey("server_sync_off")
        val PEER_SYNC_OFF = booleanPreferencesKey("peer_sync_off")
        val BLUETOOTH_LOGGING_ENABLED = booleanPreferencesKey("bluetooth_logging_enabled")
        val LOCAL_SERVER_OFF = booleanPreferencesKey("local_server_off")
        val LOCAL_SERVER_TOKEN = stringPreferencesKey("local_server_token")
        val DRAFT_SERVER_URL = stringPreferencesKey("draft_server_url")
        val DRAFT_USERNAME = stringPreferencesKey("draft_username")
        val DRAFT_PASSWORD = stringPreferencesKey("draft_password")
        val RACE_NAME_HISTORY = stringPreferencesKey("race_name_history")
        val LOCATION_HISTORY = stringPreferencesKey("location_history")
        val DRAFT_RACE_NAME = stringPreferencesKey("draft_race_name")
        val DRAFT_RACE_LOCATION = stringPreferencesKey("draft_race_location")
        val DRAFT_RACE_MODE = stringPreferencesKey("draft_race_mode")
        val SERVER_CREDENTIAL_HISTORY = stringPreferencesKey("server_credential_history")
        val PEER_PROGRESS_VECTORS = stringPreferencesKey("peer_progress_vectors")
        // Key string itself is unchanged from when this was server-sync-specific (see
        // raceStaleAfterDays's own doc) — renaming it would silently reset every existing
        // install's setting back to the default on upgrade for no benefit.
        val RACE_STALE_AFTER_DAYS = intPreferencesKey("server_sync_max_age_days")
        val PING_INTERVAL_SECONDS = intPreferencesKey("ping_interval_seconds")
        val BIBS_AUTO_SAVE_ACTION = stringPreferencesKey("bibs_auto_save_action")
        val SPEAK_BIBS_ALOUD = booleanPreferencesKey("speak_bibs_aloud")
        val BIB_SPEECH_VOICE = stringPreferencesKey("bib_speech_voice")
        val BEACON_IDENTIFY_DISTANCE_METERS = doublePreferencesKey("beacon_identify_distance_meters")
    }

    private val json = Json { ignoreUnknownKeys = true }

    // runCatching rather than a plain AppMode.valueOf(it) — this key used to also hold "MULE"
    // (back when Mule was a 4th value of this same enum; see AppMode's own doc and
    // muleSyncEnabled below), which is no longer a member and would otherwise throw
    // IllegalArgumentException on every read for any device that still has it persisted,
    // crashing the app on launch rather than just falling back to "no mode".
    val appMode: Flow<AppMode?> = dataStore.data.map { prefs ->
        prefs[Keys.APP_MODE]?.let { raw -> runCatching { AppMode.valueOf(raw) }.getOrNull() }
    }

    // Independent of, and freely combinable with, appMode above — whether this phone also
    // scans for and pulls data from nearby devices, regardless of which (if any) of Time/Bibs/CP
    // it's itself recording. Lets a single phone at the finish line both record its own race and
    // relay a second, internet-less phone's data on to the server — the scenario Mule Mode used
    // to require a dedicated phone for, back when it was one of four mutually-exclusive AppMode
    // values instead of this separate flag. See MuleSyncEngine.startBluetoothStateLoop (the
    // scanning/pulling gate) and PeripheralSyncService's advertisedInMule (the BLE advertisement
    // marker) for where this actually takes effect.
    //
    // Falls back to the pre-migration signal (the legacy APP_MODE key literally holding the
    // string "MULE") whenever this key has never been explicitly written — a device already
    // sitting in the old exclusive Mule Mode keeps muling after upgrading, without needing a
    // one-shot migration step of its own; the very first explicit setMuleSyncEnabled call (from
    // either turning it on or off) permanently switches this flow onto the new key.
    val muleSyncEnabled: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[Keys.MULE_SYNC_ENABLED] ?: (prefs[Keys.APP_MODE] == "MULE")
    }

    val activeRaceId: Flow<Long?> = dataStore.data.map { prefs -> prefs[Keys.ACTIVE_RACE_ID] }

    suspend fun setAppMode(mode: AppMode) {
        dataStore.edit { prefs -> prefs[Keys.APP_MODE] = mode.name }
    }

    // RaceRepository.stopMode's own counterpart write — clears this device-wide cached setting
    // back to "no mode" (appMode reads null once the key is simply absent, same as a fresh
    // install) rather than leaving it pointing at whatever mode was just stopped, which would
    // otherwise mislead PeripheralSyncService's own advertised mode byte and
    // AppEntryViewModel's last-mode auto-forward into still announcing/resuming a mode the race
    // no longer has selected.
    suspend fun clearAppMode() {
        dataStore.edit { prefs -> prefs.remove(Keys.APP_MODE) }
    }

    suspend fun setMuleSyncEnabled(enabled: Boolean) {
        dataStore.edit { prefs -> prefs[Keys.MULE_SYNC_ENABLED] = enabled }
    }

    suspend fun setActiveRaceId(id: Long) {
        dataStore.edit { prefs -> prefs[Keys.ACTIVE_RACE_ID] = id }
    }

    // Also the in-session counterpart RaceRepository.deleteRace/requestDeleteRace call when the
    // race they just deleted was the operator's own selected one, so Time/Bibs Mode's own
    // activeRaceId-driven state doesn't keep dangling on a now-nonexistent raceId for the rest
    // of this process's life — clears appMode right alongside it, not just activeRaceId: a mode
    // with no race behind it is never meaningful (every mode is chosen via Setup Race, always
    // in the context of a specific race — see RaceRepository.recordModeStart, the only place
    // appMode is ever set), so leaving it set is always stale, never "legitimately still in that
    // mode." A previous version of this function left appMode alone on the theory that the
    // operator was "still legitimately in whichever mode they were in" — confirmed in the field
    // to be wrong: no mode screen actually handles a null race, so the app launched straight
    // into a blank, non-functional one with no race ever set up (see AppEntryViewModel's own
    // startup check, which also repairs a phone already stuck in that state from before this
    // fix). A destructive Room migration (schema version bump with no explicit Migration, see
    // RacemasterDatabase) wipes every race the same way but leaves all of this DataStore-backed
    // state untouched, since it's an entirely separate storage mechanism — without this, the app
    // would silently resume into a mode screen referencing a race that no longer exists
    // (crashing the moment any action button hits it) in that case too. Login state (server URL,
    // auth token) is deliberately left alone — neither a deleted race nor a local data wipe
    // invalidates who you're logged in as.
    suspend fun clearStaleSessionState() {
        dataStore.edit { prefs ->
            prefs.remove(Keys.ACTIVE_RACE_ID)
            prefs.remove(Keys.APP_MODE)
        }
    }

    // Identifies this phone (not any particular race) to Mule/sync — generated once on first
    // access and persisted, since Room's local autoincrement ids collide once records from
    // multiple phones are merged.
    suspend fun getOrCreateDeviceId(): String {
        var deviceId: String? = null
        dataStore.edit { prefs ->
            deviceId = prefs[Keys.DEVICE_ID] ?: java.util.UUID.randomUUID().toString().also {
                prefs[Keys.DEVICE_ID] = it
            }
        }
        return requireNotNull(deviceId)
    }

    // The human-facing counterpart to deviceId — memorable ("clever-cricket") rather than a
    // UUID, since this is what an operator reads out loud or picks out of a list of nearby
    // phones. Generated once on first access (same get-or-create pattern as deviceId above),
    // then freely renamable by the operator via setDeviceName.
    val deviceName: Flow<String?> = dataStore.data.map { prefs -> prefs[Keys.DEVICE_NAME] }

    suspend fun getOrCreateDeviceName(): String {
        var deviceName: String? = null
        dataStore.edit { prefs ->
            deviceName = prefs[Keys.DEVICE_NAME] ?: generateDeviceName().also {
                prefs[Keys.DEVICE_NAME] = it
            }
        }
        return requireNotNull(deviceName)
    }

    suspend fun setDeviceName(name: String) {
        dataStore.edit { prefs -> prefs[Keys.DEVICE_NAME] = name }
    }

    // See LocalServerRepository/LocalHttpServer's own doc — a SEPARATE token from authToken
    // below (the remote server's own login session): this one gates the new local HTTP server
    // anyone on the same dongle-provided WiFi can otherwise reach, and must never double as (or
    // leak) this phone's real server credentials. Short and typeable (base32-ish, no 0/O/1/I/L
    // to avoid misreads) rather than a raw UUID, since the operator may have to read it off this
    // phone's screen and type it into a laptop by hand with no internet to paste it over.
    suspend fun getOrCreateLocalPairingToken(): String {
        var token: String? = null
        dataStore.edit { prefs ->
            token = prefs[Keys.LOCAL_SERVER_TOKEN] ?: generateLocalPairingToken().also {
                prefs[Keys.LOCAL_SERVER_TOKEN] = it
            }
        }
        return requireNotNull(token)
    }

    // The text MuleRepository keeps of what it last knew each peer held of its race's progress (see
    // MuleRepository.peerProgressVector): opaque here, so the format belongs to its owner. Saved so a
    // restart does not leave the relay manifest with no vector for a peer, which makes a web app send
    // the peer's whole log again.
    suspend fun loadPeerProgressVectors(): String? = dataStore.data.first()[Keys.PEER_PROGRESS_VECTORS]

    suspend fun savePeerProgressVectors(text: String) {
        dataStore.edit { prefs -> prefs[Keys.PEER_PROGRESS_VECTORS] = text }
    }

    // "Regenerate token" setup-screen action — any laptop that had the old value saved now
    // needs re-pairing, an accepted, deliberate consequence of this operator-initiated action.
    suspend fun regenerateLocalPairingToken(): String {
        val fresh = generateLocalPairingToken()
        dataStore.edit { prefs -> prefs[Keys.LOCAL_SERVER_TOKEN] = fresh }
        return fresh
    }

    // Independent kill switch for the local WiFi server, same bluetoothOff/serverSyncOff
    // convention below — lets an operator turn this specific feature off without touching
    // Bluetooth or remote-server sync.
    val localServerOff: Flow<Boolean> = dataStore.data.map { prefs -> prefs[Keys.LOCAL_SERVER_OFF] ?: false }

    suspend fun setLocalServerOff(off: Boolean) {
        dataStore.edit { prefs -> prefs[Keys.LOCAL_SERVER_OFF] = off }
    }

    val serverBaseUrl: Flow<String?> = dataStore.data.map { prefs -> prefs[Keys.SERVER_BASE_URL] }
    val authToken: Flow<String?> = dataStore.data.map { prefs -> prefs[Keys.AUTH_TOKEN] }

    // The account a successful login actually confirmed, distinct from serverSetupDraft.username
    // (what the operator last *typed*, sticky across failed attempts too) — see
    // setServerSession's own doc for the field report this fixes: with no separately-tracked
    // "who is this token actually for", the app banner could only ever report reachability, not
    // which account was live, so a stale or unintended login (e.g. a debug build's auto-filled
    // default account) looked identical to the one the operator actually meant to use.
    val authUsername: Flow<String?> = dataStore.data.map { prefs -> prefs[Keys.AUTH_USERNAME] }

    suspend fun setServerSession(baseUrl: String, token: String, username: String) {
        dataStore.edit { prefs ->
            prefs[Keys.SERVER_BASE_URL] = baseUrl
            prefs[Keys.AUTH_TOKEN] = token
            prefs[Keys.AUTH_USERNAME] = username
        }
    }

    // The "reset to no server" counterpart to setServerSession above — for the Setup Server
    // form's own "Clear server" action (see MuleServerSetupViewModel.clearServer), which resets
    // both this confirmed session and the sticky draft back to nothing, distinct from just
    // cancelling out of an in-progress edit. Sync simply stops (MuleRepository.pushToServer
    // already requires a non-null baseUrl/token) rather than needing any explicit "log out"
    // server-side call — there's no server-side session to invalidate, only this device's own
    // locally-remembered one.
    suspend fun clearServerSession() {
        dataStore.edit { prefs ->
            prefs.remove(Keys.SERVER_BASE_URL)
            prefs.remove(Keys.AUTH_TOKEN)
            prefs.remove(Keys.AUTH_USERNAME)
        }
    }

    // What the operator last typed into the Setup Server form — kept separate from the
    // confirmed session above (serverBaseUrl/authToken, only updated on a *successful*
    // login) so the form stays sticky even after a failed attempt (e.g. a password typo),
    // letting the operator just fix the one field rather than retyping everything. Persisted
    // the same way the auth token already is; this app has no encrypted-storage story yet,
    // and a saved password here is no more sensitive than the long-lived bearer token it
    // sits next to.
    val serverSetupDraft: Flow<ServerSetupDraft> = dataStore.data.map { prefs ->
        ServerSetupDraft(
            url = prefs[Keys.DRAFT_SERVER_URL].orEmpty(),
            username = prefs[Keys.DRAFT_USERNAME].orEmpty(),
            password = prefs[Keys.DRAFT_PASSWORD].orEmpty(),
        )
    }

    suspend fun saveServerSetupDraft(url: String, username: String, password: String) {
        writeServerSetupDraft(url, username, password)
        addServerCredentialToHistory(url, username, password)
    }

    // Restores the sticky draft to a specific earlier state (e.g. whatever it held before the
    // operator started editing this time) without logging a new attempt to serverCredentialHistory
    // — unlike saveServerSetupDraft above, a revert isn't itself something the operator typed
    // and submitted. Exists for Cancel after a failed "Save & Log In": that failure still
    // updates the draft (see saveServerSetupDraft's own doc — sticky-on-failure is deliberate,
    // for a quick in-place retry), but if the operator cancels out instead of retrying, that
    // half-edited/bad state must not be left behind masking the credentials actually still
    // active for sync — see MuleServerSetupScreen's own Cancel handling.
    suspend fun revertServerSetupDraft(url: String, username: String, password: String) {
        writeServerSetupDraft(url, username, password)
    }

    private suspend fun writeServerSetupDraft(url: String, username: String, password: String) {
        dataStore.edit { prefs ->
            prefs[Keys.DRAFT_SERVER_URL] = url
            prefs[Keys.DRAFT_USERNAME] = username
            prefs[Keys.DRAFT_PASSWORD] = password
        }
    }

    // Every url/username/password combination ever submitted on the Setup Server form (see
    // saveServerSetupDraft above, which records one of these on every attempt regardless of
    // whether the login itself succeeds — same as the sticky draft it's saved alongside),
    // most-recent-first — lets MuleServerSetupScreen offer each field's own history dropdown,
    // and derive "picking this URL/username also fills in its last-used
    // username+password/password" (see HistoryTextField) without a separate lookup table:
    // distinctBy(url) / distinctBy(username) over this same list already yields each one's
    // most recent full combination, since the list itself is already most-recent-first.
    val serverCredentialHistory: Flow<List<ServerSetupDraft>> = dataStore.data.map { prefs ->
        decodeList(prefs[Keys.SERVER_CREDENTIAL_HISTORY])
    }

    private suspend fun addServerCredentialToHistory(url: String, username: String, password: String) {
        val trimmedUrl = url.trim()
        val trimmedUsername = username.trim()
        if (trimmedUrl.isEmpty() && trimmedUsername.isEmpty() && password.isEmpty()) return
        dataStore.edit { prefs ->
            val current = decodeList<ServerSetupDraft>(prefs[Keys.SERVER_CREDENTIAL_HISTORY])
            val entry = ServerSetupDraft(trimmedUrl, trimmedUsername, password)
            // Re-submitting the same url+username combo (e.g. a corrected password after a
            // typo'd login) replaces its old entry and moves it back to the front, rather than
            // leaving a stale duplicate behind.
            val deduped = current.filterNot { it.url == trimmedUrl && it.username == trimmedUsername }
            prefs[Keys.SERVER_CREDENTIAL_HISTORY] = json.encodeToString((listOf(entry) + deduped).take(MAX_HISTORY_ENTRIES))
        }
    }

    // Every race name ever saved from the Race Details form (both a brand-new race and a
    // rename), most-recent-first — lets that form's Race name field offer a history dropdown.
    // Picking one only ever fills the name field itself (see RaceDetailsScreen/HistoryTextField)
    // — course/first bib/runner count are unrelated to a race's name and stay exactly as
    // already entered.
    val raceNameHistory: Flow<List<String>> = stringHistoryFlow(Keys.RACE_NAME_HISTORY)

    suspend fun addRaceNameToHistory(name: String) = addToStringHistory(Keys.RACE_NAME_HISTORY, name)

    // Every location ever saved from the Race Details form, most-recent-first, followed by
    // [DEFAULT_LOCATIONS] (only once each — a default the operator has since typed for real
    // graduates to the top of the real history instead of being listed twice) — same
    // independent-field behavior as raceNameHistory above: picking one only
    // ever fills the location field itself.
    val locationHistory: Flow<List<String>> = stringHistoryFlow(Keys.LOCATION_HISTORY, DEFAULT_LOCATIONS)

    suspend fun addLocationToHistory(location: String) = addToStringHistory(Keys.LOCATION_HISTORY, location)

    // Setup Race's own sticky draft — see [SetupRaceDraft]'s own doc. runCatching for the same
    // reason [appMode] above uses it: a stored mode string that no longer names a real AppMode
    // value must degrade to "nothing chosen yet", never crash the app on launch.
    val setupRaceDraft: Flow<SetupRaceDraft> = dataStore.data.map { prefs ->
        SetupRaceDraft(
            name = prefs[Keys.DRAFT_RACE_NAME].orEmpty(),
            location = prefs[Keys.DRAFT_RACE_LOCATION].orEmpty(),
            mode = prefs[Keys.DRAFT_RACE_MODE]?.let { raw -> runCatching { AppMode.valueOf(raw) }.getOrNull() }?.name,
        )
    }

    suspend fun saveSetupRaceDraft(name: String, location: String, mode: AppMode?) {
        dataStore.edit { prefs ->
            prefs[Keys.DRAFT_RACE_NAME] = name
            prefs[Keys.DRAFT_RACE_LOCATION] = location
            if (mode != null) prefs[Keys.DRAFT_RACE_MODE] = mode.name else prefs.remove(Keys.DRAFT_RACE_MODE)
        }
    }

    // RaceRepository.abandonRaceSetup's own doc — walking Reset all the way back to a race's
    // very first segment reverts this device to "no race set up", which must include wiping the
    // Setup Race form's own sticky draft, not just activeRaceId: left behind, the very next visit
    // to Setup Race would silently re-offer the just-abandoned race's own name/location/mode as
    // if it were still a fresh, unsaved draft, defeating the whole point of the reversion.
    suspend fun clearSetupRaceDraft() {
        dataStore.edit { prefs ->
            prefs.remove(Keys.DRAFT_RACE_NAME)
            prefs.remove(Keys.DRAFT_RACE_LOCATION)
            prefs.remove(Keys.DRAFT_RACE_MODE)
        }
    }

    private fun stringHistoryFlow(key: Preferences.Key<String>, defaults: List<String> = emptyList()): Flow<List<String>> =
        dataStore.data.map { prefs ->
            val stored = decodeList<String>(prefs[key])
            stored + defaults.filterNot { it in stored }
        }

    private suspend fun addToStringHistory(key: Preferences.Key<String>, value: String) {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return
        dataStore.edit { prefs ->
            val current = decodeList<String>(prefs[key])
            prefs[key] = json.encodeToString((listOf(trimmed) + current.filterNot { it == trimmed }).take(MAX_HISTORY_ENTRIES))
        }
    }

    private inline fun <reified T> decodeList(raw: String?): List<T> =
        raw?.let { runCatching { json.decodeFromString<List<T>>(it) }.getOrNull() }.orEmpty()

    // Explicit operator on/off switch for the background auto-sync loop, independent of
    // whether it's otherwise "armed" (logged in).
    val autoSyncStopped: Flow<Boolean> = dataStore.data.map { prefs -> prefs[Keys.AUTO_SYNC_STOPPED] ?: false }

    suspend fun setAutoSyncStopped(stopped: Boolean) {
        dataStore.edit { prefs -> prefs[Keys.AUTO_SYNC_STOPPED] = stopped }
    }

    // Independent of autoSyncStopped above (which only pauses this device's own pull/push
    // loop) and of serverSyncOff below — this takes the whole Mule *radio* presence down: no
    // scanning, no advertising, not answerable by any other Mule over BLE. For an operator who
    // wants this phone to genuinely stop participating in device-to-device sync (e.g. to rule
    // it out while troubleshooting a crowded BLE environment), independent of whether it's
    // still pushing to the server.
    val bluetoothOff: Flow<Boolean> = dataStore.data.map { prefs -> prefs[Keys.BLUETOOTH_OFF] ?: false }

    suspend fun setBluetoothOff(off: Boolean) {
        dataStore.edit { prefs -> prefs[Keys.BLUETOOTH_OFF] = off }
    }

    // The server-sync counterpart to bluetoothOff above — stops pushing to (and checking
    // status from) the server, independent of whether BLE device-to-device sync keeps
    // running. Lets an operator pause server connectivity specifically (e.g. no signal, or
    // deliberately keeping data local for now) without also taking down discovery/relay to
    // other nearby Mules, and vice versa.
    val serverSyncOff: Flow<Boolean> = dataStore.data.map { prefs -> prefs[Keys.SERVER_SYNC_OFF] ?: false }

    suspend fun setServerSyncOff(off: Boolean) {
        dataStore.edit { prefs -> prefs[Keys.SERVER_SYNC_OFF] = off }
    }

    // Kill switch for the whole fast same-mode peer-sync feature — independent of
    // bluetoothOff/serverSyncOff above, and of muleSyncEnabled below (this feature runs via its
    // own mobile.racemaster.peersync.PeerSyncEngine, entirely independent of Mule Mode — see
    // that class's own doc). See PeerSyncEngine.computeOwnContextFlow's own doc for exactly what
    // this gates: with it on, this device's own convergence group is forced to null, which in one
    // place cuts off peer discovery, the LOW_LATENCY scan switch and accelerated pull cadence that
    // follow from a detected peer, and merging a same-group peer's rows into PeerSeenRecordEntity
    // — ordinary relay-to-server Mule syncing is completely unaffected. Cheap insurance for the
    // radio-contention tradeoff LOW_LATENCY reintroduces, accepted up front rather than pre-tuned.
    val peerSyncOff: Flow<Boolean> = dataStore.data.map { prefs -> prefs[Keys.PEER_SYNC_OFF] ?: false }

    suspend fun setPeerSyncOff(off: Boolean) {
        dataStore.edit { prefs -> prefs[Keys.PEER_SYNC_OFF] = off }
    }

    // TODO.md: "add a bluetooth logging option (similar to the web-app, default off) so
    // connection issues can be viewed and resolved (so not relying on the logcat buffer that can
    // overflow)" — gates BleConnectionLog.log (routine connect/pull/advertise trace) the same way
    // the web app's own racemaster-ble-logging localStorage flag gates js/mule-ble.js's bleLog;
    // BleConnectionLog.warn (a genuine connect/collision failure) bypasses this entirely, same as
    // that file's bleError always prints regardless of the toggle. Off by default — this is a
    // diagnostic aid turned on only while actively chasing a connection issue, not a standing cost.
    val bluetoothLoggingEnabled: Flow<Boolean> = dataStore.data.map { prefs -> prefs[Keys.BLUETOOTH_LOGGING_ENABLED] ?: false }

    suspend fun setBluetoothLoggingEnabled(enabled: Boolean) {
        dataStore.edit { prefs -> prefs[Keys.BLUETOOTH_LOGGING_ENABLED] = enabled }
    }

    // General "how long is a race worth still chasing" cutoff, shared by every sync path
    // rather than each having its own: bounds MuleRepository.pushToServer's own per-tick
    // reconciliation (see its own doc) to only races Mule has touched within this many days —
    // without a cutoff, every sync attempt re-checks the server's stored state for every race
    // label this device has ever held, forever, which is the deliberate trade that catches a
    // server-side file disappearing (see MuleSyncEngine.pushIfNeeded's own doc) but has no
    // reason to keep re-checking a race that wrapped up days ago. Also bounds what
    // PeripheralSyncService is willing to relay onward to another Mule (see its own
    // freshRelayManifest) — a race this stale has no reason to keep being offered to every
    // passing Mule either. Originally server-sync-specific (hence the unchanged DataStore key
    // above) and only exposed on the Setup Server form; generalized to cover BLE relay too and
    // moved to the general Options screen (SetupOptionsScreen) once it started governing more
    // than just the HTTP push path.
    val raceStaleAfterDays: Flow<Int> =
        dataStore.data.map { prefs -> prefs[Keys.RACE_STALE_AFTER_DAYS] ?: DEFAULT_RACE_STALE_AFTER_DAYS }

    suspend fun setRaceStaleAfterDays(days: Int) {
        dataStore.edit { prefs -> prefs[Keys.RACE_STALE_AFTER_DAYS] = days }
    }

    // How often a mode with nothing else happening writes a PING heartbeat row (see that
    // action's own doc) — 0 means the heartbeat is disabled entirely, nothing is ever written.
    // Mirrors raceStaleAfterDays' own plumbing exactly, just with a >= 0 floor instead of >= 1
    // (0 is a real, meaningful value here, not an error).
    val pingIntervalSeconds: Flow<Int> =
        dataStore.data.map { prefs -> prefs[Keys.PING_INTERVAL_SECONDS] ?: DEFAULT_PING_INTERVAL_SECONDS }

    suspend fun setPingIntervalSeconds(seconds: Int) {
        dataStore.edit { prefs -> prefs[Keys.PING_INTERVAL_SECONDS] = seconds }
    }

    // Which HistoryAction a bib's 3rd digit auto-saves as by default (see
    // BibsModeViewModel.onDigit's own doc) — operator-settable from Bibs Mode's own compact
    // selector rather than buried in Setup Options, since it's consulted on every entry.
    // runCatching + fallback to DEFAULT_BIBS_AUTO_SAVE_ACTION, same reasoning as appMode above:
    // a value held under a HistoryAction that's since been renamed/removed must degrade to the
    // default, never crash the app on launch.
    val bibsAutoSaveAction: Flow<HistoryAction> = dataStore.data.map { prefs ->
        prefs[Keys.BIBS_AUTO_SAVE_ACTION]?.let { raw -> runCatching { HistoryAction.valueOf(raw) }.getOrNull() }
            ?: DEFAULT_BIBS_AUTO_SAVE_ACTION
    }

    suspend fun setBibsAutoSaveAction(action: HistoryAction) {
        dataStore.edit { prefs -> prefs[Keys.BIBS_AUTO_SAVE_ACTION] = action.name }
    }

    // Whether BibsModeViewModel.onDigit speaks a bib aloud, digit-by-digit, instead of just
    // beeping, once a 3rd digit commits it (see that function's own doc and BibSpeaker's own
    // doc for how). On by default, with DEFAULT_BIB_SPEECH_VOICE (FEMALE) below — an operator at
    // a noisy finish line who finds it impractical (TODO.md's own original concern) can still
    // switch it off from Setup Options.
    val speakBibsAloud: Flow<Boolean> = dataStore.data.map { prefs -> prefs[Keys.SPEAK_BIBS_ALOUD] ?: true }

    suspend fun setSpeakBibsAloud(enabled: Boolean) {
        dataStore.edit { prefs -> prefs[Keys.SPEAK_BIBS_ALOUD] = enabled }
    }

    // Which gendered voice speakBibsAloud above uses — see BibVoice's own doc. runCatching +
    // fallback to DEFAULT_BIB_SPEECH_VOICE, same reasoning as appMode/bibsAutoSaveAction above:
    // a value held under a BibVoice that's since been renamed/removed must degrade to the
    // default, never crash the app on launch.
    val bibSpeechVoice: Flow<BibVoice> = dataStore.data.map { prefs ->
        prefs[Keys.BIB_SPEECH_VOICE]?.let { raw -> runCatching { BibVoice.valueOf(raw) }.getOrNull() }
            ?: DEFAULT_BIB_SPEECH_VOICE
    }

    suspend fun setBibSpeechVoice(voice: BibVoice) {
        dataStore.edit { prefs -> prefs[Keys.BIB_SPEECH_VOICE] = voice.name }
    }

    // Registration-desk threshold IdentifyFobScreen filters a detected race beacon's own
    // BeaconScanDecoder.estimateDistanceMeters against (see docs/beacon-detection-plan.md §5) —
    // deliberately tighter than the not-yet-built race-time beaconMaxDistanceMeters (TODO.md
    // point 2's "much tighter at registration"), so reading one specific fob out of a box/
    // cluster of them doesn't pick up its neighbour instead. No SetupOptionsScreen control yet
    // (phase 3's own job, once real field testing has a value worth exposing) — fixed at
    // DEFAULT_BEACON_IDENTIFY_DISTANCE_METERS for now, same "constant first, setting later if it
    // turns out to need per-race tuning" posture as e.g. BeaconScanEngine's own GONE_SILENT_MS.
    val beaconIdentifyDistanceMeters: Flow<Double> =
        dataStore.data.map { prefs -> prefs[Keys.BEACON_IDENTIFY_DISTANCE_METERS] ?: DEFAULT_BEACON_IDENTIFY_DISTANCE_METERS }

    suspend fun setBeaconIdentifyDistanceMeters(meters: Double) {
        dataStore.edit { prefs -> prefs[Keys.BEACON_IDENTIFY_DISTANCE_METERS] = meters }
    }
}

// Excludes 0/O/1/I/L — see getOrCreateLocalPairingToken's own doc for why this needs to survive
// being read off a phone screen and hand-typed, with no clipboard to paste it over once there's
// no internet to sync one. 8 characters from this 31-symbol alphabet is ~39 bits of entropy —
// not cryptographic, but enough that casual guessing by someone else on the same dongle WiFi
// isn't feasible within a single race's timeframe, which is all this needs to resist.
private const val LOCAL_PAIRING_TOKEN_ALPHABET = "23456789ABCDEFGHJKMNPQRSTUVWXYZ"

private fun generateLocalPairingToken(): String =
    (1..8).map { LOCAL_PAIRING_TOKEN_ALPHABET.random() }.joinToString("")
