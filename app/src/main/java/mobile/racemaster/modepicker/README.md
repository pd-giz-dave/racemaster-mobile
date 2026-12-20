# modepicker

The home screen and device-level setup: choose a mode, see the current race and its progress, and reach
setup (device name, Bluetooth and server options, Setup Server, Race History, Help).

## Structure

| File | Role |
|---|---|
| `ModePickerScreen.kt` / `ModePickerViewModel.kt` | The home screen with race summary and mode buttons. |
| `SetupDeviceScreen.kt` | The hub every mode reaches device setup through (status summary plus links). |
| `NameDeviceScreen.kt` / `NameDeviceViewModel.kt` | See and rename this phone's memorable identity, which tags every entry it records; "Default Name" fills in the name derived from its Android id (the one a reinstall gives it). |
| `ModePickerTuning.kt` | How often Mule presence is recomputed and when it counts as stale. |

## Connections

Uses `race`, `settings`, `platformstatus`, `serverstatus`, `mule`, `battery`, `entrylog`, `uikit`.
Reached first by `navigation`.
