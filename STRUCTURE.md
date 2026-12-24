# STRUCTURE.md

A map of the codebase for "where do I go to change X". It is deliberately short: every package has
its own `README.md` listing its files and what each is for, so this file only explains how the
packages fit together.

## The big picture

A single-module Gradle Android app (`:app`), Kotlin, UI in Jetpack Compose. Everything a phone
records lives first in a local SQLite database (Room) and reaches the rest of the world three ways:

- **Bluetooth LE** to other phones ("Mule Mode", and the faster same-mode "peer sync"), and to the
  RaceMaster web app acting as a data sink.
- **HTTP** to the RaceMaster server (Ktor client).
- **WiFi** from the phone's own embedded HTTP server, for the web app on a laptop.

Code is organised **by feature**, not by layer. Each feature is one flat package,
`mobile.racemaster.<feature>`, holding its screen, ViewModel, repository, DAO, entity and tuning
constants together. Inside a feature the usual flow still applies:

```
Screen (Composable)  ->  ViewModel  ->  Repository  ->  DAO / Room
  draws, forwards         UI state,       business         queries
  user actions            user intent     rules
```

The layering rule: screens, ViewModels, services and the local server call repositories, never a raw
DAO. Business rules (numbering, what counts as "in progress", sync bookkeeping) live in repositories.

Three things are not request-driven and run for the life of the process, independent of which screen
is open: the Mule engine (`mule/MuleSyncEngine`), the peer-sync engine (`peersync/PeerSyncEngine`)
and the foreground services (`mule/PeripheralSyncService`, `localserver/LocalServerService`).
Screens such as `MuleModeScreen` are thin views over them, not their owners.

Raw Bluetooth runs in a **separate Android process** (`:ble`, `ble/BleHardwareService`), reached
through AIDL, so a wedged Bluetooth stack can be killed without taking the app down. See
`ble/README.md`.

Wiring is manual dependency injection (no Hilt/Koin/Dagger): `di/AppContainer.kt` builds every
singleton lazily and ViewModels fetch it through `appContainer()`.

## The packages

All under `app/src/main/java/mobile/racemaster/`. Each has a `README.md`.

**Recording modes**

| Package | What it is |
|---|---|
| `timemode` | Time Mode: the finish-line stopwatch and splits. |
| `bibsmode` | Bibs Mode: bib entry at a location; routes to Count or Close Mode when the location is Pen or Close. |
| `countmode` | Count Mode: pre-start headcount at the Pen, with a paired partner phone. |
| `closemode` | Close Mode: post-race beacon collection. |
| `entrylog` | The shared ledger every mode records into, its fold/undo/edit logic and shared list UI. |

**Race and device**

| Package | What it is |
|---|---|
| `race` | The race (name, location, mode), its setup and details screens. |
| `progress` | The server's race-wide progress file (expected runners, bibs). |
| `modepicker` | Home screen and device setup (name, options). |
| `racehistory` | Browse races, progress files and pulled records held on the device. |
| `settings` | DataStore settings and the `AppMode` enum. |
| `battery`, `help` | Battery health line; in-app help. |

**Connectivity**

| Package | What it is |
|---|---|
| `mule` | BLE mesh sync: GATT profile, pull client, sync engine, the peripheral service. |
| `peersync` | Same-mode peer pair sync (its own engine, built on `mule`'s scan and profile). |
| `ble` | The `:ble` process and its main-process connection; AIDL in `src/main/aidl`. |
| `beacons` | DX-CP27 fob protocol, detection, programmer, identify and range tools. |
| `serversync` | Ktor client for the RaceMaster server; server setup screen. |
| `serverstatus` | Is the server reachable (banner and status line). |
| `clocksync` | The app's corrected clock (`AppClock`): every timestamp is the server's time, measured on each ping, so phones agree to well under a second. |
| `appupdate` | In-app software update: checks the server for a newer build of this same build type, shows what's new, downloads and installs it. |
| `localserver` | The phone's own WiFi HTTP server for the web app. |
| `platformstatus` | Bluetooth/Location state and the shared BLE connection log. |

**Shared**

| Package | What it is |
|---|---|
| `uikit` | Theme and small composables used by several features. |
| `util` | Small helpers (formatters, permissions, beeper, restartable scope, app exit). |
| `navigation` | Routes and the NavHost. |
| `di` | `AppContainer` and ViewModel factory support. |
| `data/db` | The Room `@Database`, converters and SQLite limits. Entities and DAOs live with their features. |

Root files: `MainActivity.kt` (single Activity hosting the Compose tree; keeps the screen on, asks
for the battery-optimisation exemption, forwards HID trigger keys) and `RacemasterApplication.kt`
(builds the container, starts the background services).

Outside `src/main/java`: `src/main/aidl/` (BLE process interfaces), `src/main/assets/bridge/` (the
page the local server serves), `src/main/res/`, `app/schemas/` (Room-exported schemas, generated on a
version bump, never hand-edited), `docs/` (below).

## Dependency shape

Features may depend on each other where the data genuinely crosses (every mode records through
`entrylog`; every BLE feature uses `ble`), but the hubs are deliberate:

- `settings`, `uikit`, `util`, `platformstatus` and `race` are imported widely and import little.
- `mule` is the connectivity hub: `peersync`, `beacons`, `progress` and `localserver` reuse its
  scan, profile and message types.
- `data/db` imports every feature that owns a table (inherent to Room). It stays in `data.db`
  because the exported schema directory is keyed by the class's full name.
- Wire constants stay with their protocol (`mule/MuleGattProfile.kt`, `beacons/DxCp27Protocol.kt`);
  tuning values live in each feature's `<Feature>Tuning.kt`, indexed in `docs/tuning-constants.md`.

## Docs

| File | Content |
|---|---|
| `docs/mule-ble-protocol.md` | The BLE protocol: characteristics, framing, advertised identity, one connection start to finish. A change to the wire shape needs a matching change in the web app's `js/mule-ble.js` (sibling `racemaster` repo). |
| `docs/ble-field-lessons.md` | Bluetooth-path bugs found on real phones whose cause is not obvious from the code (pairing, connects, timeouts, scan, MTU, the `:ble` process), each with what was seen, why, and what the code does about it. Code comments point here by heading. |
| `docs/mule-sync-field-lessons.md` | The same format for Mule sync logic (loop timing, push, confirmations, stale server state). |
| `docs/tuning-constants.md` | Where every tuning value lives and which depend on each other. |
| `docs/architecture-diagrams.md`, `docs/architecture/` | Dated diagram snapshots. They predate the by-feature layout; trust the code and READMEs over them. |
| `docs/beacon-detection-plan.md` | Beacon detection design notes. |
| `docs/release-signing.md` | Signing a release build (the keystore, `keystore.properties`) and what Play Store distribution would need. |
| `docs/xcover4-setup.md` | Locking an XCover 4 down to this app: what `scripts/lockdown-xcover4.sh` does and why it is safe, what adb cannot do, and the manual steps. |
| `TODO.md` | Open work and implementation history. |

## Tests

- `app/src/test/` — plain JVM unit tests (`./gradlew testDebugUnitTest`). The directory tree mirrors
  the main packages; each test sits in the package of the code it covers. Most tests cover the pure
  decision files (`*Policy.kt`, `HistoryFold`, validation, formatting).
- `app/src/androidTest/` — instrumented tests needing a device or emulator
  (`./gradlew connectedDebugAndroidTest`): DAO and repository tests against an in-memory Room
  database, `SettingsRepositoryTest`, and ViewModel tests that need a real database.

## "I want to..." lookups

| I want to... | Look in... |
|---|---|
| Change a screen's layout or buttons | the feature's `*Screen.kt` |
| Change what happens on a tap | the feature's `*ViewModel.kt` |
| Change record/edit/undo/reset rules for Bibs, Count or Close | `entrylog/EntryLogModeEngine.kt` |
| Change stopwatch rules | `timemode/TimeModeRepository.kt` |
| Change duplicate or expected-bib flagging | `bibsmode/BibValidation.kt` |
| Change the Start line's beacon check or nearby list | `bibsmode/StartBeaconPolicy.kt` |
| Change the location format or what a location allows | `race/LocationValidation.kt` |
| Change what a ledger row is or how rows fold into the visible list | `entrylog/HistoryLineEntity.kt`, `HistoryAction.kt`, `HistoryFold.kt` |
| Change the red/orange/green sync cue | `entrylog/LineSyncState.kt`; which acks count as a sink: `mule/PeripheralSyncService.kt` (`markSynced`) |
| Add a database column or table | the feature's entity, bump `version` in `data/db/RacemasterDatabase.kt`, add a `Migration` to `ALL_MIGRATIONS` |
| Change how or when a phone syncs with phones or the server | `mule/MuleSyncEngine.kt` (loop), `MuleSyncPolicy.kt` (decisions), `MuleRepository.kt` (pull and push) |
| Change the phone-to-phone protocol | `mule/MuleGattProfile.kt`, `MuleMessages.kt`, and `docs/mule-ble-protocol.md`; mirror it in the web app |
| Change the server wire format | `mule/SyncRecordMapping.kt`, `serversync/MuleSyncClient.kt` |
| Change pairing between two Count phones | `peersync/PeerPairing.kt`, `PeerSyncEngine.kt` |
| Change beacon detection or the distance gate | `beacons/BeaconScanDecoder.kt`, `DetectionTuning.kt` |
| Change a timeout, interval or threshold | the feature's `<Feature>Tuning.kt` (read the comment above the value first) |
| Change what is remembered across restarts | `settings/SettingsRepository.kt` |
| Add a screen | a route in `navigation/Routes.kt` and a `composable {}` in `RacemasterNavHost.kt` |
| Change theme colours or fonts | `uikit/Color.kt`, `Theme.kt`, `Type.kt` |
| Wire up a new repository | `di/AppContainer.kt` |
| Add a dependency | `gradle/libs.versions.toml`, then `libs.*` in `app/build.gradle.kts` |
| Change the app version | `versionCode`/`versionName` in `app/build.gradle.kts` |
| Update the in-app help | `help/HelpTopics.kt` |
| Write the release notes (What's New, also what the updater shows) | `app/src/main/res/raw/whats_new.json` (newest first; `scripts/bump-and-publish.sh` refuses a version without an entry) |
| Read the time of day / change how phone clocks are kept in step | `clocksync/` (`AppClock.nowMillis()`; never `System.currentTimeMillis()`) |
| Change how the in-app updater checks, downloads or installs | `appupdate/`; the server calls are in `serversync/MuleSyncClient.kt` |
| Publish a build for the updater | `scripts/bump-and-publish.sh`, then `scripts/publish-app-releases.sh` |
