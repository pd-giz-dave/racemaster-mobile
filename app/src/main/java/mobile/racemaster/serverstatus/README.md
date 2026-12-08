# serverstatus

Whether the Racemaster server is reachable, shown as a banner and status line. Unreachable is treated
as offline (worth retrying); a rejected login is reported differently.

## Structure

| File | Role |
|---|---|
| `ServerStatusRepository.kt` | Polls a ping and interprets the outcome into a status. |
| `AppBanner.kt` / `AppBannerViewModel.kt` | The always-visible banner above every screen, composed once in `MainActivity`. |
| `ServerStatusLine.kt` | The "Server: Online (seen HH:MM)" line. |
| `ServerStatusTuning.kt` | Poll interval. |

## Connections

Uses `serversync` (the ping), `settings`, `di`, `uikit`.

Tests: `ServerStatusRepositoryTest`.
