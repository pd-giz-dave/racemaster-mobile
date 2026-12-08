# progress

A race's "progress": the race-wide file the Racemaster server builds, with one entry per runner (bib,
name, category, course, start and finish time) and a version stamp. It is how a phone learns who is
expected, so it doubles as the bib and course allocation as well as live progress. It arrives from the
server over HTTP, from a mule over BLE, or over the local WiFi server (the same shape on every
transport) and is stored per local race. A mule can also hold a copy addressed to one specific device
to relay on, or to tell that device to adopt the race.

## Structure

| File | Role |
|---|---|
| `ProgressRepository.kt` | Holds and merges what is known per race; computes deltas and targeted payloads. |
| `ProgressEntity.kt`, `ProgressDao.kt` | The stored progress per local race. |
| `TargetedProgressEntity.kt`, `TargetedProgressDao.kt` | Progress held for relay to one target device. |

## Connections

Uses `race`, `mule` (wire payload types), `serversync`. Used by `mule`, `localserver`, `entrylog`.

Tests: `ProgressRepositoryTest`.
