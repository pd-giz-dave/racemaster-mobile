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
| `PeerEntries.kt` | The paired phone's entries listed beside this phone's own (read-only, tagged with its name, interleaved by time), the combined "N bibs so far" count, and the peer's finished bibs for the outstanding list. |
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
with note `no-beacon`; a second column lists nearby bibs that have not started. GO acts on this phone's own newest start (or
mass-start marker), from the keypad or the volume/clicker keys, once per entry. It writes a `GO` row (`entrylog/GoNote.kt`: names
this phone and the entry's root line, timed when it was pressed) and re-stamps the entry to that time (an edit echo, in the same
transaction). The paired phone's entries are only reflected here: they can neither be GO'd from this phone nor mask this phone's own
staged start (`ownGoCandidate` takes no paired-phone input). Rows at Start show `staged` until a GO row naming them (this phone's own,
or the author's, reflected) exists, then `GO ✓`.

Tests: `BibValidationTest`, `PeerEntriesTest`, `BibSpeakerTest`, `StartBeaconPolicyTest`; instrumented `BibsModeRepositoryTest`.
