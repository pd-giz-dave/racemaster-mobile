# battery

Shows how healthy this phone's battery is, on the Mode Picker and setup screens. Android has no API
for a phone's rated capacity or a trustworthy health figure, so this samples the battery itself and
compares it against a built-in table of rated capacities per phone model.

## Structure

| File | Role |
|---|---|
| `BatteryRepository.kt` | Samples the battery and rolls the samples into a `BatteryStatus`. |
| `BatteryCapacityDatabase.kt` | Rated full-battery capacity per phone model (µAh). |
| `BatteryOptimization.kt` | Whether the app is exempt from Doze / app-standby (needed for long races). |
| `BatteryStatusViewModel.kt` | Thin Compose-lifecycle adapter over the repository. |
| `BatteryStatusLine.kt` | The read-only status line composable. |

## Connections

Depends on `di` (the container supplies the repository). Used by `modepicker`.
