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
| `DigitKeypad.kt` | The numeric keypad; its bottom-right key is GO at the Start location, blank elsewhere (no backspace — C clears). |
| `StartBeaconPolicy.kt` | Beacon timing at Start: the check that a bib's beacon is in range, the nearest-first "nearby, not started" list, and the tracker of audible beacons. |
| `BibsModeTuning.kt` | How long a beacon stays "here" at the Start line. |
| `BibEntryRow.kt` | One live-list line: split number, bib, type, note. |

## Connections

Entries are rows in the shared ledger owned by `entrylog`. Uses `race`, `settings`, `peersync`
(same-location phones converge; at Start and Finish the screen first runs `awaitCrowdCheck`, and peer rows are
folded with `foldPeerRows`), `progress` (timing method and bib-beacon pairing), `mule` (the shared beacon scan),
`beacons`, `platformstatus`, `uikit`, `util`.

## Start location with beacon timing

When the race's timing method is `Beacons` and the phone is at Start: the phone scans for beacons; a typed bib
whose beacon is not in range is refused (nothing recorded) with a "Start anyway" override that records the start
with note `no-beacon`; a second column lists nearby bibs that have not started. GO re-stamps the last start (or
mass-start marker) to now as an edit echo, once per entry, from the keypad or the volume/clicker keys.

Tests: `BibValidationTest`, `BibSpeakerTest`, `StartBeaconPolicyTest`; instrumented `BibsModeRepositoryTest`.
