# localserver

The phone's own embedded HTTP server, for the web app on a laptop over WiFi (for example a dongle
network with no internet). It is the WiFi counterpart of the BLE Mule exchange: the web app pulls this
phone's records, pushes relays and acks, and exchanges progress.

## Structure

| File | Role |
|---|---|
| `LocalHttpServer.kt` | The Ktor server (all interfaces, port 8787) and its route table; bearer-token gated except the bridge page and ping. Ping also names the device, which is how the web app's subnet scan finds a phone. |
| `LocalServerTuning.kt` | Records per history reply (150), so a weak link never has to carry an unbounded transfer. |
| `LocalServerProfile.kt` | Wire shapes for the routes, and the port constant. |
| `LocalServerAuth.kt` | The bearer-token check applied to the gated routes. |
| `LocalPairingToken.kt` | The token itself: derived from the device name (SHA-256 with a salt the web app shares), so the web app's subnet scan can compute it with no typing. Computed per request, so a rename just works. |
| `LocalServerRepository.kt` | Decides when the server should run (on WiFi) and starts/stops it. |
| `LocalServerService.kt` | Foreground service hosting it, a sibling of the BLE peripheral service. |
| `NsdAdvertiser.kt` | mDNS advertisement so the web app can try `<name>.local`. |
| `AnnouncedRaceRepository.kt` | Race announcements received (from the web app or a peer). |
| `WifiWebAppStatusRepository.kt` | When the web app was last seen over WiFi. |
| `LocalServerSetupScreen.kt` / `LocalServerSetupViewModel.kt` | Says how to join the dongle network and shows the address, port and network name for reference; nothing needs typing into the web app. |

## Connections

Uses `serversync`, `mule`, `progress`, `race`, `settings`, `uikit`. The service is declared in the
manifest as `.localserver.LocalServerService`. Its bridge page is in `app/src/main/assets/bridge/`.

Tests: `AnnouncedRaceRepositoryTest`, `LocalHistoryPageTest`, `LocalPairingTokenTest`.
