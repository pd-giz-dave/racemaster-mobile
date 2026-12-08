# beacons

Everything to do with the race's DX-CP27 Bluetooth beacons: detecting them, programming them,
identifying a fob, and measuring signal range. The beacon protocol was reverse-engineered from the
vendor app's own BLE traffic, and the rest of this package builds on it.

## Structure

**Detection**

| File | Role |
|---|---|
| `BeaconScanDecoder.kt` | Recognises a race beacon from its advertisement alone — no connect needed. |
| `BeaconScanEngine.kt` | Auto-records a Bibs entry when a race beacon is reliably detected nearby (checkpoint detection). |
| `DetectionTuning.kt` | Detection policy shared with Count and Close Mode: distance gate, RSSI smoothing, list refresh rate. |

**Programming and protocol**

| File | Role |
|---|---|
| `DxCp27Protocol.kt` | The beacon's GATT configuration protocol: frame layout, slots, authentication. Wire constants, not tuning. |
| `DxCp27Client.kt` | BLE central for one interactive programming session, on its own cached peripheral. |
| `BeaconRepository.kt` | Owns the unified session log and serialises every beacon operation. |
| `BeaconProgrammerScreen.kt` / `BeaconProgrammerViewModel.kt` | List nearby beacons, connect, show and write configuration. |
| `BeaconProgrammerUi.kt` | The screen's state and row types. |

**Tools**

| File | Role |
|---|---|
| `BeaconOperationsScreen.kt` | Hub screen: the five beacon jobs launch from here. |
| `IdentifyFobScreen.kt` / `IdentifyFobViewModel.kt` | Nearest-first list of beacons in range, to find which fob is which. |
| `RangeCalibrationScreen.kt` / `RangeCalibrationViewModel.kt` | Field data-collection: raw RSSI at known distances. |
| `RangeSampleLogger.kt` | Writes range samples to a shareable file. |

`BeaconTuning.kt` holds the fob client's timeouts and settle delays.

## Connections

Uses `ble` (BLE hardware), `mule` (scan advertisements), `settings`, `platformstatus`, `uikit`.
Used by `countmode`, `closemode`, `bibsmode`, `navigation`. Close Mode shares the beacon client to
read a fob's battery and power it down.

Tests: `BeaconScanDecoderTest`, `DxCp27ProtocolTest`, `RangeSampleLoggerTest`.
