# racehistory

Browsing what the phone holds: this device's races, progress files, records pulled from other phones
and peer activity. Each item type has a read-only detail view, and stale items can be deleted.

## Structure

| File | Role |
|---|---|
| `RaceHistoryScreen.kt` / `RaceHistoryViewModel.kt` | The list, with item types (race, progress, peers, pulled sources) and deletion of stale items. |
| `RaceHistoryDetailScreen.kt` / `RaceHistoryDetailViewModel.kt` | A race's full archived history. |
| `ProgressDetailScreen.kt` / `ProgressDetailViewModel.kt` | A race's progress file. |
| `MuleSourceDetailScreen.kt` / `MuleSourceDetailViewModel.kt` | Records pulled from one source device. |
| `PeerActivityDetailScreen.kt` / `PeerActivityDetailViewModel.kt` | A peer's activity history. |
| `ItemTypeBadge.kt` | Small icon identifying the item type. |

## Connections

Uses `entrylog`, `race`, `mule`, `peersync`, `bibsmode`, `uikit`, `help`.

Tests: `RaceHistoryScreenTest`, `RaceHistoryViewModelTest`; instrumented
`RaceHistoryDetailViewModelTest`.
