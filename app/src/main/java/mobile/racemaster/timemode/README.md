# timemode

Time Mode: the stopwatch at the finish. The operator starts the clock and taps Split as runners
finish; each split is a ledger row with its elapsed time. Bibs Mode phones record the bibs, and the
two are matched by split number.

## Structure

| File | Role |
|---|---|
| `TimeModeRepository.kt` | Thin wrapper over `entrylog.EntryLogModeEngine`; adds start and stop of the stopwatch. |
| `TimeModeViewModel.kt` / `TimeModeScreen.kt` | The live screen: clock, Split, Undo, Reset. |
| `EditSplitScreen.kt` / `EditSplitViewModel.kt` | Edit a single split's note. |
| `SplitRow.kt` | One live-list line. |
| `ElapsedTimeFormat.kt` | Elapsed-time display formatting. |

## Connections

Uses `entrylog`, `race`, `settings`, `platformstatus`, `serverstatus`, `uikit`, `util`.

Instrumented test: `TimeModeRepositoryTest`.
