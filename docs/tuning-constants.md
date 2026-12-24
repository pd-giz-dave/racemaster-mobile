# Tuning constants — where they live

Tuning values (timeouts, intervals, thresholds, retry counts, size caps) are kept next to the feature
that owns them, in one `<Feature>Tuning.kt` per feature. Values that more than one feature must
agree on live in a shared object. Each value keeps its field-evidence comment (the measurement or
incident that set it) directly above it, so read the comment before changing the number.

Nothing here is a setting: these are compile-time constants. User-visible settings live in
`settings/SettingsRepository.kt` and are persisted in DataStore.

## Shared (several features must agree)

| Object | File | Holds |
|---|---|---|
| `BleTuning` | `ble/BleTuning.kt` | Native connect timeout (6 s), radio-state poll (3 s), scan retry delay (3 s), scan-session refresh (90 s), requested MTU (517). Used by both the main process and the `:ble` process. |
| `DetectionTuning` | `beacons/DetectionTuning.kt` | Close-range distance gate (3.0 m), RSSI smoothing alpha (0.15), live-list recompute interval (300 ms), re-sighting gap (60 s: how long after a bib's last Pass at a checkpoint it may be recorded there again, for an out-and-back course; also the window inside which two Passes count as one visit in the duplicate check). Used by Count Mode, Close Mode, the checkpoint engine and the fob tools. |

## Per feature

| Object | File | Covers |
|---|---|---|
| `MuleTuning` | `mule/MuleTuning.kt` | Pull client timeouts and retry counts, address-reuse windows, sync-engine intervals and drop thresholds, peripheral-service caches and wedge detection, records per server push request (150). |
| `ProgressTuning` | `progress/ProgressTuning.kt` | Records per Bluetooth progress page (20), pages per visit (25), authors reported in `DeviceInfo.progressVector` (3), server fetch rounds (40). The web app's `js/progress-delivery.js` has the matching page sizes. |
| `LocalServerTuning` | `localserver/LocalServerTuning.kt` | Records per reply to a web-app history pull over WiFi (150), and how long a held "wait" request is kept open when nothing new is written (default 10 s, bounds 1-25 s). |
| `PeerSyncTuning` | `peersync/PeerSyncTuning.kt` | Partner link reuse window, presence timeout, pull cadence and jitter, collision backoff, pick-missing grace, and the start-of-mode crowd check's settle and pairing waits (shared by Count and Bibs Mode). |
| `BleHardwareTuning` | `ble/BleHardwareTuning.kt` | `:ble` process: scan-silence/stall detection, connect settle delay, read/write/chunk timeouts, advertising restart and liveness, and the stale-state sweep (`STALE_INBOUND_LINK_IDLE`, `HELD_CONNECTION_MAX_AGE`, `CONNECT_LEASE_MAX_HOLD`). |
| `BeaconTuning` | `beacons/BeaconTuning.kt` | Fob client timeouts and settle delays, reconnect-after-apply, fob list staleness. |
| `CountModeTuning` | `countmode/CountModeTuning.kt` | Visibility window, walked-away detection and snooze. |
| `CloseModeTuning` | `closemode/CloseModeTuning.kt` | Beacon staleness, result display, the gap a just-closed beacon is ignored for, and how stale the web app's WiFi contact may be before the warning shows. |
| `BibsModeTuning` | `bibsmode/BibsModeTuning.kt` | How long a beacon stays "here" at the Start line (beacon timing). |
| `PlatformStatusTuning` | `platformstatus/PlatformStatusTuning.kt` | Connect-health window and warning thresholds, advertising failure threshold, log size cap. |
| `ModePickerTuning` | `modepicker/ModePickerTuning.kt` | Mule-presence recompute and staleness. |
| `AppUpdateTuning` | `appupdate/AppUpdateTuning.kt` | How long after the server is first seen online the one automatic update check runs (20 s), the cap on one APK download (15 min), and how often download progress is redrawn (every 256 KB). |
| `ClockSyncTuning` | `clocksync/ClockSyncTuning.kt` | The most uncertainty a clock may have and still be called synced (400 ms, which sets how long a sample stays good together with the assumed drift of 50 ppm), the slowest ping round trip still used (3 s) and the smallest correction applied (50 ms). The sample comes from the `ServerStatusTuning.POLL_INTERVAL` ping. |
| `ServerStatusTuning` | `serverstatus/ServerStatusTuning.kt` | Server ping poll interval (60 s) and how long an accepted login is trusted before the authenticated probe repeats (5 min). |

## Deliberately not here

- **Wire and protocol constants** stay with their protocol: `mule/MuleGattProfile.kt` (UUIDs, chunk
  sizes, advertisement layout, mode codes) and `beacons/DxCp27Protocol.kt` (fob frame layout). They
  are not tunable; changing one breaks compatibility with other phones or the fob.
- **Setting defaults** (`DEFAULT_*` in `settings/SettingsRepository.kt`) are tied to DataStore keys.
- **Android identifiers and codes** (`TAG`, notification/channel IDs, status codes, `ERROR_*`).
- **Audio** (`util/Beeper.kt`, `util/ClickSound.kt`).
- A few UI-only values that exist once and mean nothing outside their screen. Both
  `IdentifyFobViewModel` and `RangeCalibrationViewModel` keep their own `STALE_AFTER_MILLIS`; they
  have the same name but are tuned separately.

## Values that depend on each other

These relationships are what break silently when one number changes. Where a constant has a
dependency, its comment says so.

- **Connect path (mule):** `BleTuning.NATIVE_CONNECT_TIMEOUT` bounds the native connect inside the
  `:ble` process; `MuleTuning.CONNECT_OUTER_SLACK` is added on top of it (`CONNECT_OUTER_TIMEOUT`) for
  the main process's outer bound, so the `:ble` side's clean timeout fires first and the outer one stays a backstop.
- **Pull nesting:** one pull call is bounded by `MuleTuning.PULL_TIMEOUT` (15 s). One device's whole
  connect + device-info retries (~30 s worst case) + pull is bounded by `PeerSyncTuning.PULL_PEER_TIMEOUT`
  (60 s) for peer sync, and by `MuleTuning.OVERALL_TICK_TIMEOUT` (90 s) for a Mule sync tick. Both were
  sized from the inner values, so changing an inner timeout means revisiting them.
  `MuleTuning.OBSERVE_TIMEOUT_SLACK` keeps the main-process timeout firing before the `:ble`
  process's own bound.
- **Held link (mule/peersync):** `SPENT_ADDRESS_REUSE_WINDOW` (Mule) and
  `PARTNER_LINK_REUSE_WINDOW` (peer sync) decide how long an idle link is trusted. A peer's address
  changes after every connection it takes, so both interact with the scan's address-rotation tracking.
- **Progress paging (progress/mule):** `ProgressTuning.BLE_PAGE_RECORDS` (~3 KB a page) is what
  `MuleTuning.PROGRESS_DELIVERY_TIMEOUT` (15 s) must cover as one page, and `MuleTuning.MAX_PROGRESS_PAYLOAD_BYTES`
  (64 KB) must stay above it. `ProgressTuning.MAX_REPORTED_AUTHORS` is sized so the worst-case
  `DeviceInfo` still fits one read at `BleTuning.REQUESTED_MTU` (`MulePullClientTest` checks it).
- **Scan lifetime:** `BleTuning.SCAN_SESSION_REFRESH_INTERVAL` (90 s) must stay well under the point
  where Android degrades a long scan; `BleHardwareTuning.SCAN_MAX_AGE` must stay under Android's
  30-minute scan downgrade.
- **Count Mode walked-away:** `WALKED_AWAY_SNOOZE_MILLIS` (how long "Stay" holds off a re-ask) is
  deliberately longer than `WALKED_AWAY_QUIET_MILLIS` (the silence needed before asking at all).
- **Bluetooth adapter reset (mule):** `MuleTuning.ADAPTER_RESET_ESCALATION_WINDOW` (10 min) must exceed the
  watchdog's repeat interval while a wedge persists (~3 min: `TRANSFER_WEDGE_STREAK_THRESHOLD` failed pulls),
  or the second firing is never seen as a repeat. `ADAPTER_RESET_MIN_INTERVAL` (15 min) must exceed the
  `PlatformStatusTuning.ADAPTER_OFF_TIMEOUT + ADAPTER_ON_TIMEOUT` (50 s) a reset can take.
  `MuleTuning.GATT_SERVER_OPEN_WEDGE_MILLIS` (60 s) is how long the ADVERTISE trigger takes to fire again after a
  `:ble` restart, so it too must stay well under `ADAPTER_RESET_ESCALATION_WINDOW`.
- **Scan-gap reset (all roles):** `MuleTuning.SCAN_GAP_DEGRADED_MEAN` (8 s) must stay above the stall length of a healthy stack
  (3-5 s measured) and below where Count Mode's false "Left the pen?" and pull timeouts begin (~12 s). `SCAN_GAP_WINDOW` (10 min)
  is judged in two halves, each needing `SCAN_GAP_MIN_STALLS_PER_HALF` stalls, so it also sets the earliest the trigger can fire
  after a reset; it must stay shorter than `ADAPTER_RESET_MIN_INTERVAL` (15 min) so the interval, not the window, is the limit.
- **Mobile data (server calls):** the SIMs in the fleet are capped, so server traffic is kept to deltas plus a slow trickle.
  `MuleTuning.SERVER_RECONCILE_BACKSTOP` (5 min) is how often a race whose rows are all confirmed is still asked about
  (status + generations GETs); a race with an unconfirmed row is asked on every push tick (~5 s), so it must stay far above
  that tick. `MuleTuning.PROGRESS_POLL_INTERVAL` (60 s) and `ServerStatusTuning.POLL_INTERVAL` (60 s) are each one GET per
  tick; `ServerStatusTuning.AUTH_RECHECK_INTERVAL` (5 min) bounds how stale the banner's "Online" login can be. With Server sync off the status poll makes no request at all (state PAUSED). WiFi to the
  web app never touches mobile data.
- **Transfer wedge streak (mule):** `MuleTuning.TRANSFER_OTHER_PEER_SUCCESS_WINDOW` (10 min) is how recently a
  different peer must have completed a pull for one peer's failures not to count toward `TRANSFER_WEDGE_STREAK_THRESHOLD`.

How these are enforced:

- **Derived in code** where one value is exactly another plus padding: `MuleTuning.CONNECT_OUTER_TIMEOUT`
  is `BleTuning.NATIVE_CONNECT_TIMEOUT + CONNECT_OUTER_SLACK`, and `MuleTuning.OBSERVE_OUTER_TIMEOUT` is
  `PULL_TIMEOUT + OBSERVE_TIMEOUT_SLACK`. Change an input and the bound moves with it.
- **Asserted by `TuningInvariantsTest`** (`app/src/test/.../TuningInvariantsTest.kt`) where a value is a
  headroom choice rather than a sum: the per-peer pull bound and the Mule tick bound must exceed
  what they wrap, scan replacement must stay under Android's 30-minute downgrade, the walked-away
  snooze must exceed its quiet period, and the pick-missing grace must exceed the presence timeout.
  A failing test means a number changed without revisiting what was sized from it.
- **Comment only:** the held-link windows (`SPENT_ADDRESS_REUSE_WINDOW`, `PARTNER_LINK_REUSE_WINDOW`)
  interact with address rotation, which has no numeric invariant to test; their comments carry it.
