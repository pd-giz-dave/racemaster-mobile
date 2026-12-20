# util

Small shared helpers with no feature of their own.

## Structure

| File | Role |
|---|---|
| `RestartableScope.kt` | The start/stop coroutine-scope lifecycle shared by the Mule, peer-sync and beacon engines. |
| `RuntimePermissions.kt` | Bluetooth and notification permission checks, with the SDK-version guards. |
| `AppExit.kt`, `AppRestart.kt`, `ProcessName.kt` | Exit the whole app (all services and the `:ble` process), restart it, and tell which process code is running in. |
| `Beeper.kt`, `ClickSound.kt` | Generated confirmation tone and click sound. |
| `ClockTimeFormat.kt`, `SplitTimeFormat.kt`, `WallClockFormat.kt`, `ExpectedRunnersText.kt` | Time and count text formatting. |
| `DeviceNameGenerator.kt` | Generates a memorable adjective-noun device name, and derives the same name and a UUID device id from a phone's `ANDROID_ID` so a reinstall comes back as the same device. Editing the word lists renames every phone that has not stored its name. |
| `NetworkStatus.kt`, `TickerFlow.kt` | Network state and a periodic flow. |

## Connections

Used everywhere. `AppExit` reaches `mule` and `localserver` to stop their services.

Tests: `ClockTimeFormatTest`, `DeviceNameGeneratorTest`, `SplitTimeFormatTest`,
`RestartableScopeTest`.
