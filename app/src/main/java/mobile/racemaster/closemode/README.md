# closemode

Close Mode: the post-race beacon tidy-up. The operator walks the course; each beacon in range is
listed nearest-first, and tapping one connects, reads its battery and powers it off. Each closed
beacon is recorded in the ledger so the race has a record of what was collected and at what charge.

## Structure

| File | Role |
|---|---|
| `CloseModeScreen.kt` / `CloseModeViewModel.kt` | Live list of nearby and already-closed beacons, close action and result display. |
| `CloseModeRepository.kt` | Reads and writes CLOSE rows (`beacon=<n> battery=<pct>` in the row's note). |
| `CloseModeTuning.kt` | Beacon staleness and result-display timing. |

## Connections

Reached through `bibsmode`'s dispatcher when the race location is "Close". Uses the beacon client and
detection policy from `beacons`, the ledger from `entrylog`, plus `race`, `settings`, `uikit`.

Tests: `CloseModeRepositoryTest`.
