# mule

Mule Mode: a "mule" phone moves race records between phones and the server. It scans for nearby
phones over BLE, pulls their unsynced records, relays them onward, pushes them to the server and sends
back confirmations. Every phone also runs the peripheral side so a mule can pull from it, whichever
screen it is on.

## Structure

**Protocol**

| File | Role |
|---|---|
| `MuleGattProfile.kt` | The GATT profile both sides share: UUIDs, advertisement layout, DeviceInfo, pull/ack/relay messages, chunk framing. Wire constants, not tuning. |
| `SyncRecordMapping.kt` | Maps a ledger line to the wire/server record shape. |

**Peripheral side (every phone)**

| File | Role |
|---|---|
| `PeripheralSyncService.kt` | Foreground service: advertises, serves DeviceInfo/pull/ack/hello, and hosts the BLE wedge detection. Declared in the manifest as `.mule.PeripheralSyncService`. |
| `AdvertisingRefreshCoalescer.kt` | Turns bursts of "identity changed" into one advertising restart. |

**Central side (the mule)**

| File | Role |
|---|---|
| `MulePullClient.kt` | BLE central: connect, read DeviceInfo, pull pages, ack; address-rotation and held-link handling. |
| `MuleSyncEngine.kt` | The engine: scan, first-sighting resolve, periodic per-peer visits (one at a time), push loop, server polling. |
| `MuleRepository.kt` | Orchestration over the pull client, the local database and the server client. |
| `ResilientScanCollect.kt` | Collect-with-retry helper for the shared scan. |

**Data and UI**

`PulledRecordEntity` / `PulledRecordDao` (records pulled from other phones), `KnownDeviceEntity` /
`KnownDeviceDao` (devices ever seen), `MuleModeScreen` / `MuleModeViewModel`, `SetupOptionsScreen`.

`MuleTuning.kt` holds the timeouts, intervals and thresholds; see `docs/tuning-constants.md` for how
they depend on each other.

## Connections

Uses `ble` (radio), `serversync` (HTTP), `entrylog`, `progress`, `race`, `settings`, `platformstatus`,
`uikit`. `peersync` and `beacons` reuse its scan and GATT profile.

Tests: `MuleSyncEngineTest`, `MulePullClientTest`, `MuleRepositoryTest`, `MuleGattProfileTest`,
`MuleGattProfileChunkFramingTest`, `PeripheralSyncServiceTest`, `AdvertisingRefreshCoalescerTest`,
`SyncRecordMappingTest`; instrumented `KnownDeviceDaoTest`, `PulledRecordDaoTest`.
