# race

The race a phone records against: its name, location and mode, its numbering, and its setup screens.
Also the race summary block shown above every recording screen.

## Structure

| File | Role |
|---|---|
| `RaceEntity.kt`, `RaceDao.kt` | The race table and its queries. |
| `RaceRepository.kt` | Starting, switching and deleting races (with pending-delete tracking), mode start/stop and open segments, history and line-sync queries, adopting a race identity. |
| `RaceLabels.kt`, `RaceNameValidation.kt` | Building and validating a race's stored label (also its server folder key). |
| `LocationValidation.kt`, `LocationField.kt` | Location format rules (for example CP1, CP2-Bridge) and the shared field. |
| `RaceProgress.kt` | Whether a set of entries counts as real activity. |
| `RaceStaleness.kt` | The one cutoff rule for "old" races. |
| `SetupRaceScreen.kt` / `SetupRaceViewModel.kt` | Create the race, or pick one announced online. |
| `RaceDetailsScreen.kt` / `RaceDetailsViewModel.kt` | "Move": edit name, location and mode of the existing race. |
| `RaceProgressSummary.kt` | The shared device/race/location/progress/sync block. |

## Connections

Uses `entrylog`, `settings`, `platformstatus`, `serverstatus`, `help`, `uikit`. Used by every mode.

Tests: `RaceLabelsTest`, `RaceNameValidationTest`, `RaceProgressTest`, `LocationValidationTest`;
instrumented `RaceRepositoryTest`.
