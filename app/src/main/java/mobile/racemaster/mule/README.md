# mule

Mule Mode: a "mule" phone moves race records between phones and the server. It scans for nearby
phones over BLE, pulls their unsynced records, relays them onward, pushes them to the server and sends
back confirmations. Every phone also runs the peripheral side so a mule can pull from it, whichever
screen it is on.

## Structure

**Protocol**

| File | Role |
|---|---|
| `MuleGattProfile.kt` | The GATT profile both sides share: UUIDs, advertisement layout, chunk framing and the encode/decode helpers. Wire constants, not tuning. |
| `MuleMessages.kt` | The message types carried over that profile: DeviceInfo, pull request, ack, relay manifest entry, peer hello/since/resend, sync record, progress payload. |
| `SyncRecordMapping.kt` | Maps a ledger line to the wire/server record shape. |

**Peripheral side (every phone)**

| File | Role |
|---|---|
| `PeripheralSyncService.kt` | Foreground service: advertises, serves DeviceInfo/pull/ack/hello, and hosts the BLE wedge detection. Inbound GATT writes go through `handleWrite`, which routes to one `handle…Write` method per characteristic. Declared in the manifest as `.mule.PeripheralSyncService`. |
| `PeripheralSyncPolicy.kt` | Pure decisions the service makes (own-origin test, sink-confirmed origins, response cache, progress chunk reassembly, self-destruct on connect failures). |
| `AdvertisingRefreshCoalescer.kt` | Turns bursts of "identity changed" into one advertising restart. |

**Central side (the mule)**

| File | Role |
|---|---|
| `MulePullClient.kt` | BLE central: connect, read DeviceInfo, pull pages, ack; address-rotation and held-link handling. |
| `MulePullPolicy.kt` | Pure helpers for it: request keys, ack batching, DeviceInfo decoding, spent-address and retry-advertisement rules, phase-timeout exceptions. |
| `MuleSyncEngine.kt` | The engine: scan, first-sighting resolve, periodic per-peer visits (one at a time), push loop, server polling. |
| `MuleSyncPolicy.kt` | Pure decisions for it: whether to connect to a peer, paging, splitting a server push into bounded chunks, relay-row filtering and dedup, confirmed-line bookkeeping, and `serverCheckDue` (a race with every row confirmed is only re-checked against the server every few minutes, to save mobile data). |
| `DiscoveredDevice.kt` | One scanned peer as the engine tracks it. |
| `MuleFailureMessages.kt` | The operator-facing text for connect, subprocess and push failures. |
| `MuleRepository.kt` | Orchestration over the pull client, the local database and the server client. |
| `MuleTransfers.kt` | `TransferTracker`: what is transferring right now (a Bluetooth visit's pull / progress send, the server push, the server fetch), one slot each; `transferRows` turns that, the server/WiFi transfer log and the WiFi requests in flight into the three fixed Bluetooth / server / WiFi rows on the Mule screen (always present, so nothing around them moves). |
| `ResilientScanCollect.kt` | Collect-with-retry helper for the shared scan. |

**Data and UI**

`PulledRecordEntity` / `PulledRecordDao` (records pulled from other phones), `KnownDeviceEntity` /
`KnownDeviceDao` (devices ever seen), `MuleModeScreen` / `MuleModeViewModel`, `SetupOptionsScreen`.

A device in the Mule screen's list is red while it still has data this Mule has not pulled (or cannot be reached), orange once
everything is pulled but some has not yet gone to a sink, and green once all of it has (`DeviceSyncStage` in `DiscoveredDevice.kt`;
the unpushed count comes from `PulledSourceSummary`).

`MuleTuning.kt` holds the timeouts, intervals and thresholds; see `docs/tuning-constants.md` for how
they depend on each other.

## Connections

Uses `ble` (radio), `serversync` (HTTP), `entrylog`, `progress`, `race`, `settings`, `platformstatus`,
`uikit`. `peersync` and `beacons` reuse its scan and GATT profile.

Tests (each pure policy file is tested through its own functions): `MuleSyncEngineTest`, `MulePullClientTest`, `MuleRepositoryTest`, `MuleGattProfileTest`,
`MuleGattProfileChunkFramingTest`, `PeripheralSyncServiceTest`, `AdvertisingRefreshCoalescerTest`,
`SyncRecordMappingTest`; instrumented `KnownDeviceDaoTest`, `PulledRecordDaoTest`.
