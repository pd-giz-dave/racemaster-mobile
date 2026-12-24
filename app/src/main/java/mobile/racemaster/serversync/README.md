# serversync

The phone's link to the companion Racemaster server: HTTP client, and the device-wide server URL and
login setup. Turning server sync off is a supported configuration; a phone can then be reached only
by a mule or over the local WiFi server.

## Structure

| File | Role |
|---|---|
| `MuleSyncClient.kt` | Ktor client for the server's bearer-token API: login and auth check, ping (which also returns the server's clock, see `clocksync`), sync status and generations, record push, progress, race adoption, available races, and the software-update calls (`getAppLatest`, `getAppWhatsNew`, the verified streaming `downloadApk`). Also the request/response types and `PingOutcome`. |
| `MuleServerSetupScreen.kt` / `MuleServerSetupViewModel.kt` | Device-wide server URL and login form (reached from Setup Server). |

## Connections

Used by `mule`, `serverstatus`, `progress`, `localserver`. Debug builds self-fill the dev server
address (see `CLAUDE.md`).
