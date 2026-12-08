# ble

The Bluetooth hardware layer. Every raw Bluetooth call (scanning, GATT central connect/read/write,
the GATT server, advertising) runs in a separate Android process (`:ble`) so that a wedged Bluetooth
stack can be killed and restarted without taking the app down. The rest of the app talks to it through
an AIDL interface.

## Structure

| File | Role |
|---|---|
| `BleHardwareService.kt` | The `:ble` process service: hosts all raw Bluetooth operations behind the AIDL commands interface. |
| `BleSubprocessConnection.kt` | Main-process side: owns the one binding to the service and every typed call into it. |
| `BleSubprocessTypes.kt` | The result and event types those calls return, and the binder-safe batching helper. |
| `ConnectLease.kt` | One connect request's claim on the service's two connect gates. |
| `ScanRecovery.kt` | Scan session tracking, health counting and the policy for restarting a stalled or silent scan. |
| `AdvertisementDto.kt`, `ChunkListDto.kt`, `ConnectResultDto.kt` | Parcelables crossing the process boundary. |
| `BleWriteType.kt` | Write-type constants. |
| `BleTuning.kt` | Values both processes must agree on (native connect timeout, radio poll, scan retry/refresh, MTU). |
| `BleHardwareTuning.kt` | Values private to the service (scan-silence detection, settle delays, read/write/chunk timeouts). |

The AIDL interfaces (`IBleHardwareCommands`, `IBleHardwareCallback`) and the parcelable declarations
live in `app/src/main/aidl/mobile/racemaster/ble/`. Both ends of the process boundary must be one
build; the service is declared in the manifest as `.ble.BleHardwareService`.

## Connections

Used by `mule`, `peersync` and `beacons` for all radio access. Depends on `mule` only for the GATT
profile constants and on `util`.

Tests: `BatchedForBinderSafetyTest`, `ConnectLeaseTest`, `ScanRecoveryTest`.
