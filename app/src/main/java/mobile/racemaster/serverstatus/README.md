# serverstatus

Whether the Racemaster server is reachable, shown as a banner and status line. Unreachable is treated
as offline (worth retrying); a rejected login is reported differently.

## Structure

| File | Role |
|---|---|
| `ServerStatusRepository.kt` | Polls a ping and interprets the outcome into a status. Each healthy ping's server time also goes to `clocksync/AppClock`. |
| `AppBanner.kt` / `AppBannerViewModel.kt` | The always-visible banner above every screen, composed once in `MainActivity`. |
| `ServerStatusLine.kt` | The "Server: Online (seen HH:MM)" line. |
| `ServerStatusTuning.kt` | Poll interval and how long an accepted login is trusted before it is probed again (the poll is mostly the tiny ping; see `AuthProbeMemory`). |

## Connections

Uses `serversync` (the ping), `settings`, `di`, `uikit`.

Tests: `ServerStatusRepositoryTest`.
