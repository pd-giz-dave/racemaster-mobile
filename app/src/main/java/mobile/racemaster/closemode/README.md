# closemode

Close Mode: the post-race beacon tidy-up. The operator walks the course; each beacon in range is
listed nearest-first, and tapping its Close button connects, reads its battery and powers it off (no confirmation). Each closed
beacon is recorded in the ledger so the race has a record of what was collected and at what charge.

## Structure

| File | Role |
|---|---|
| `CloseModeScreen.kt` / `CloseModeViewModel.kt` | Live list of nearby and already-closed beacons, close action and result display. |
| `CloseModeRepository.kt` | Reads and writes CLOSE rows (`beacon=<n> battery=<pct>` in the row's note). |
| `CloseModePolicy.kt` | `ClosedBeaconGate` (a just-closed beacon is ignored for a minimum gap) and the web-app-over-WiFi check. |
| `CloseModeTuning.kt` | Beacon staleness, result-display timing, re-appear gap and WiFi staleness. |

## Connections

Reached through `bibsmode`'s dispatcher when the race location is "Close". Uses the beacon client and
detection policy from `beacons`, the ledger from `entrylog`, plus `localserver` (web app WiFi status), `race`, `settings`, `uikit`.

Tests: `CloseModeRepositoryTest`, `CloseModePolicyTest`.
