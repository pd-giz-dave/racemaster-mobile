# bibsmode

Bibs Mode: recording finishers' bib numbers (and, at checkpoints, passes) against the race. It is
the app's general "entry at a location" mode. The Pen (Count) and Close locations are Bibs locations
too, and `BibsModeDispatcher` routes the single Bibs route to the right screen by the race's current
location.

## Structure

| File | Role |
|---|---|
| `BibsModeRepository.kt` | Thin wrapper over `entrylog.EntryLogModeEngine`; adds `startBibsMode`. |
| `BibsModeViewModel.kt` / `BibsModeScreen.kt` | The live screen: keypad, current-segment list, header info. |
| `BibsModeDispatcher.kt` | Entry point for the Bibs route; hands off to Count or Close Mode by location. |
| `BibValidation.kt` | Duplicate detection within a device and across devices (a bib has two independent slots). |
| `BibSpeaker.kt` | Speaks a recorded bib aloud, digit by digit, in a chosen voice. |
| `DigitKeypad.kt` | The numeric keypad. |
| `BibEntryRow.kt` | One live-list line: split number, bib, type, note. |

## Connections

Entries are rows in the shared ledger owned by `entrylog`. Uses `race`, `settings`, `peersync`
(same-location phones converge), `platformstatus`, `uikit`, `util`.

Tests: `BibValidationTest`, `BibSpeakerTest`; instrumented `BibsModeRepositoryTest`.
