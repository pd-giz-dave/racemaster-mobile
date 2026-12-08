# navigation

Jetpack Navigation-Compose for the app.

## Structure

| File | Role |
|---|---|
| `Routes.kt` | Every route string and the helpers that build routes with arguments. |
| `RacemasterNavHost.kt` | The graph: wires each route to its screen and ViewModel factory. |
| `AppEntryViewModel.kt` | Decides the start destination (setup versus Mode Picker) from stored settings. |

Bibs Mode has one route; the screen shown for it depends on the race's location (see
`bibsmode.BibsModeDispatcher`).

## Connections

Depends on the screens of nearly every feature, and on `di`. Hosted by `MainActivity`.
