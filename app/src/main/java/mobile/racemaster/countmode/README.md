# countmode

Count Mode: the pre-start headcount at the Pen. Runners' beacons are seen as they enter; the screen
keeps one running count and a list of issued-but-not-yet-seen bibs. Two count phones working the same
race pair up over `peersync` so they share what they have seen.

## Structure

| File | Role |
|---|---|
| `CountModeViewModel.kt` / `CountModeScreen.kt` | The live screen, including "Left the pen?" (walked-away) detection and peer pairing/choice UI. |
| `CountModeUi.kt` | The UI state and row types the screen renders (outstanding and seen beacons, peer activity lines, the too-crowded notice). |
| `CountModeRepository.kt` | Recording COUNT_SEEN / COUNT_EJECTED / COUNT_UNEJECTED rows. |
| `CountStatus.kt` | Reading those rows back: per-beacon status, merging this phone's and its peer's, what has not been re-seen, note parsing. |
| `CountModeTuning.kt` | Pairing timeouts, visibility window, walked-away quiet and snooze times. |

## Connections

Reached through `bibsmode`'s dispatcher when the race location is "Pen". Uses `beacons` (detection,
distance gate), `peersync` (the paired phone), `entrylog`, `mule`, `race`, `platformstatus`,
`serverstatus`, `settings`, `uikit`.

Tests: `CountModeViewModelTest`, `CountModeRepositoryTest` (JVM and instrumented).
