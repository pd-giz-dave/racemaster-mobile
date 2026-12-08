# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project state

This is an actively-developed Android app (package `mobile.racemaster`) for race timing, 
with local SQLite persistence, a BLE mesh sync feature between phones ("Mule Mode"), 
and HTTP sync to a companion Node.js server. Code is organised by feature (one flat package per 
feature under `mobile.racemaster`, each with a `README.md`); inside a feature the flow is 
Screen (Compose) → ViewModel → Repository → Room DAO. DI is a hand-rolled manual container 
(no Hilt/Koin/Dagger), with Jetpack Navigation-Compose, Ktor for HTTP, and Kable for BLE central/scanning. 
See `STRUCTURE.md` for the package map and "where do I change X" table, the per-package `README.md` 
files for each package's files, `docs/mule-ble-protocol.md` for the BLE protocol, 
`docs/tuning-constants.md` for where tuning values live, and `TODO.md` for open work. Treat 
structural decisions already reflected in the code (module layout, DI approach, navigation) as 
established convention, not open — any change to them should be deliberate, not incidental.

## Commands

All commands run from the repo root using the Gradle wrapper.

- Build debug APK: `./gradlew assembleDebug`
- Build release APK: `./gradlew assembleRelease`
- Run unit tests (JVM, `app/src/test`): `./gradlew testDebugUnitTest`
- Run a single unit test class: `./gradlew testDebugUnitTest --tests "mobile.racemaster.ExampleUnitTest"`
- Run instrumented tests (`app/src/androidTest`, requires a connected device/emulator): `./gradlew connectedDebugAndroidTest`
- Lint: `./gradlew lint`
- Full check (lint + tests): `./gradlew check`
- Local Mule/server testing against `localhost` (no manual per-session setup): 
  every debug build/install and `connectedDebugAndroidTest` run automatically starts the racemaster 
  server at `/home/dave/racemaster` (if it isn't already running) and `adb reverse`s port 3000 to 
  every connected device — see the `devServer` task dependency in `app/build.gradle.kts` and 
  `scripts/dev-server.sh`. Run `./gradlew devServer` / `./gradlew stopDevServer` 
  (or `scripts/dev-server.sh` / `scripts/stop-dev-server.sh` directly) to start or stop it by hand; 
  it's detached from Gradle so it keeps running across builds until stopped or rebooted. A debug 
  build's Setup Server screen self-fills `http://127.0.0.1:3000` / `mobiletest` on a fresh install 
  (see `DEV_SERVER_*` in `app/build.gradle.kts` — empty in release builds). Cleartext HTTP to 
  `127.0.0.1`/`localhost` is permitted in debug builds only 
  (`app/src/debug/res/xml/network_security_config_debug.xml`).

## Architecture

- Single Gradle module: `:app`. `settings.gradle.kts` and `build.gradle.kts` (root) hold no other modules today.
- Dependency versions and plugin aliases are centralized in `gradle/libs.versions.toml` (the Gradle 
  version catalog) and referenced from `app/build.gradle.kts` via `libs.*` — add new dependencies 
  there rather than hardcoding coordinates in the module build file.
- Package-by-feature: everything for one feature (screen, ViewModel, repository, DAO, entity, tuning 
  constants, tests mirrored under `src/test`) lives in one flat package, `mobile.racemaster.<feature>`, 
  under `app/src/main/java/mobile/racemaster/`. Shared code is in `uikit` (theme and small composables), 
  `util`, `settings`, `platformstatus`, `navigation` and `di`. New code goes in the feature that owns it; 
  add a package only for a genuinely new feature, with a `README.md`.
- UI is Jetpack Compose (Material 3) with Navigation-Compose (`navigation/RacemasterNavHost.kt`, 
  `Routes.kt`). Entry point `MainActivity.kt` and `RacemasterApplication.kt` sit at the package root. 
  Theming (`Color.kt`, `Theme.kt`, `Type.kt`) lives in `uikit`.
- DI is hand-rolled, not a framework: `di/AppContainer.kt` defines an `AppContainer` interface of 
  lazily-constructed repositories, implemented by `DefaultAppContainer`; ViewModels resolve it via 
  `di/ViewModelFactorySupport.kt`'s `CreationExtras.appContainer()` extension and a 
  `companion object Factory` per ViewModel.
- Persistence is Room plus DataStore-Preferences for settings (`settings/SettingsRepository.kt`, 
  JSON-serialized via kotlinx.serialization). The `@Database` class stays in `data/db/` (the exported 
  schema directory is keyed by its full name); entities and DAOs live in their feature packages. A 
  schema bump needs an explicit `Migration` in `ALL_MIGRATIONS` — release builds fail rather than wipe.
- Networking is Ktor (`serversync/MuleSyncClient.kt`) talking to the companion racemaster server's 
  bearer-token HTTP API; BLE sync ("Mule Mode", `mule/`) uses Kable for the central/scanning role 
  (`MulePullClient.kt`) and raw `android.bluetooth` GATT-server/advertiser APIs plus a foreground 
  `Service` for the peripheral/hosting role (`PeripheralSyncService.kt`). Raw Bluetooth runs in a 
  separate `:ble` process (`ble/`, AIDL under `src/main/aidl`), so both ends are always one build.
- Tuning values (timeouts, intervals, thresholds) live in each feature's `<Feature>Tuning.kt`, with 
  shared ones in `ble/BleTuning.kt` and `beacons/DetectionTuning.kt`; wire/protocol constants stay in 
  `MuleGattProfile.kt` and `DxCp27Protocol.kt`. Read the comment above a value before changing it; 
  dependencies between values are listed in `docs/tuning-constants.md`.
- `minSdk = 26`, `targetSdk`/`compileSdk = 37`; Kotlin and AGP versions are in `gradle/libs.versions.toml`.
