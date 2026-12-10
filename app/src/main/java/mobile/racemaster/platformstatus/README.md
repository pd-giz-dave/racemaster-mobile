# platformstatus

What the phone itself says about Bluetooth, Location and the BLE connection log, and the status lines
that show it. This is about the platform, not the race.

## Structure

| File | Role |
|---|---|
| `BluetoothStateRepository.kt` | Radio on/off polling, the last Bluetooth transaction time, rolling connect-attempt health, advertising failures and the wedge streak. |
| `LocationStateRepository.kt` | Whether the system Location toggle is on. With it off, Android silently drops every BLE scan result, so this is surfaced to the operator. |
| `BleConnectionLog.kt` | The diagnostic file (`files/ble-connection-log.txt`, capped at 2 MiB) that every BLE component logs into. New BLE diagnostics go through this, not plain `Log`. |
| `BtPollingStatusLine.kt` | The "Last BT transaction" line, and under it the one-line "Last server/WiFi transfer" summary. |
| `DataTransferLog.kt` | Every server and WiFi transfer that moved records: how many were offered and how many were new to the receiver (the rest are repeats, which the delta rule says never happen), the latest per channel, a running repeat total, and what is in flight. Held by `BluetoothStateRepository.dataTransfers`. |
| `BleAutoRecoveryStatusLine.kt` | Banner for the automatic Bluetooth recovery. |
| `PlatformStatusTuning.kt` | Connect-health window and thresholds. |

## Connections

Used widely for status display and by every BLE component for logging. Depends on `ble`, `mule`,
`serverstatus`, `settings`, `di`.

Tests: `BleConnectionLogTest`, `ConnectHealthTest`, `ConnectWedgeStreakTest`,
`DominantFailurePeerTest`.
