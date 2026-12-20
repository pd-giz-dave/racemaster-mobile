# settings

Persistent device settings and the app's recording-mode type.

## Structure

| File | Role |
|---|---|
| `SettingsRepository.kt` | DataStore-backed settings (JSON-serialised): device name and id (defaults derived from `ANDROID_ID`, so an uninstall does not change them; a name the operator typed is lost on uninstall), active race, server URL and login, form drafts and value histories, the Bluetooth / server-sync / peer-sync / local-server off switches, auto-sync stop, bib speech options, beacon identify distance, race staleness and ping interval. Setting defaults (`DEFAULT_*`) live here, tied to the DataStore keys. |
| `AppMode.kt` | The recording mode, `TIME` or `BIBS`, plus the mappings from mode and location to the ledger's mode family. Pen and Close are Bibs locations. |
| `BibVoice.kt` | The voice choice for the bib speaker. |

## Connections

Depends on `entrylog` and `util`. Used by nearly every feature.

Instrumented test: `SettingsRepositoryTest`.
