# appupdate

In-app software update for the sideloaded race phones. The phone asks the server it is logged in to whether a newer build of **its own
build type** is published, shows what changed, and only after the user confirms downloads it (about 20 MB) and hands it to Android's
installer. Debug (`mobile.racemaster.debug`) and release (`mobile.racemaster`) are separate apps because a debug-signed APK can never
update a release-signed one, so each only ever asks for its own kind (`AppUpdatePolicy.variantFor`).

The server side is `server/routes/app-updates.js` in the racemaster repo (`/api/app/latest`, `/api/app/whats-new`,
`/api/app/download/:variant`, all bearer-authenticated); what it serves is put there by `scripts/publish-app-releases.sh`.

## Structure

| File | Role |
|---|---|
| `AppUpdateRepository.kt` | The state machine (Idle, Checking, UpToDate, NoBuild, Available, Downloading, Ready, Failed), the one automatic check per app start (only when the server is ONLINE, never while Server sync is off), the manual check, the confirmed download. |
| `AppUpdatePolicy.kt` | Pure rules: which build type to ask for, what counts as newer (higher `versionCode`), when the automatic check may run, size formatting. |
| `AppUpdateTuning.kt` | Startup check delay, download timeout, progress step. |
| `AppUpdateViewModel.kt` | Bridge between the UI and the process-wide repository. |
| `UpdateControl.kt` | The "Software update" section and its dialog (what's new, size, metered warning, Download button). Used by Setup Options (always) and the Mode Picker (only when there is something to act on). |
| `AppInstall.kt` | Hands the verified APK to the package installer through the FileProvider (`cache/updates/`), and opens "install unknown apps" when it is not yet allowed. |

## Behaviour worth knowing

- Nothing is downloaded until the user taps Download, and nothing is installed until they tap Install and confirm in Android's installer.
- The download is checked against the size and SHA-256 the server announced, and kept only if both match.
- Installing restarts the app, which stops Bluetooth, the Mule and peer services and any timing in progress. The dialog only opens from
  Options or the Mode Picker, never over a recording screen; the banner just shows a passive "↑ vX.Y.Z".
- States say what really happened: a server with no build for this build type is `NoBuild`, never "up to date", and missing release
  notes are shown as unavailable, not as "nothing changed".

## Connections

Uses `serversync` (`MuleSyncClient`), `settings` (server URL and token), `serverstatus` (the ONLINE gate), `help` (`VersionNotes`).
Shown from `modepicker`, `mule` (Setup Options) and `serverstatus` (banner marker). Tuning: `docs/tuning-constants.md`.
