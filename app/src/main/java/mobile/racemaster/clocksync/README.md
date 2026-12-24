# clocksync

The app's own corrected clock. Race timing needs every phone to agree on the time of day to well under a second, but Android only
corrects a phone's clock when it is **more than 5 s** out (and only polls once a day), and adb cannot set it. Measured on the
XCover 4s: three "synced" phones were +2.7 s, +2.5 s and -0.9 s from the server. So each phone keeps a measured offset from the
server's clock and applies it to every timestamp it records.

## How it works

- The server's `GET /api/ping` also returns `nowMs`, its clock. `MuleSyncClient.ping` takes monotonic instants (`SystemClock.elapsedRealtime()`)
  either side of the request, and `ServerStatusRepository`'s existing 60 s poll hands each healthy ping to `AppClock.offer`: no extra
  request, none while Server sync is off (that phone is simply "not synced").
- One exchange says true time was `nowMs` at the midpoint of the exchange, +/- half the round trip (assuming the request and the reply took
  equally long). `ClockSyncPolicy` keeps the best: a fresh tight sample replaces an aged one, a loose one never replaces a tighter one, and a
  new sample within 50 ms of the held value does not move the clock (it only refreshes the uncertainty), so the clock does not wobble.
- `AppClock.nowMillis()` is the anchor plus the monotonic time since, so Android stepping the system clock cannot disturb it. Its uncertainty
  grows with age at an assumed drift (`ASSUMED_DRIFT_PPM`). It is "synced" only while the uncertainty is within 400 ms, so any two synced
  phones agree within the 1 s target. Beyond that it says "out of date"; with no sample at all (or after a reboot) it says "not synced"
  and returns the phone's own clock. Nothing is blocked either way: the operator is told, in red.
- The anchor is saved to `filesDir/clock_anchor.txt` with the boot count, so a restart (a software update restarts the app) keeps it, and a
  reboot (the monotonic clock restarts) drops it.

## Rules

- **Never call `System.currentTimeMillis()` in main-process code: use `AppClock.nowMillis()`.** `AppClockUsageTest` fails the build otherwise.
  The one exception is the `:ble` process (`BleHardwareService`, `ConnectLease`), which has no synced clock and uses the raw one only for its
  own internal timers; everything it reports is stamped in the main process on arrival.
- A duration that spans the clock's very first correction is off by that correction once (up to a few seconds); nothing relies on that.

## Files

| File | Role |
|---|---|
| `AppClock.kt` | The process-wide clock (`nowMillis`, `status`, `offer`, `init`) and `ClockAnchorStore` (the saved anchor). |
| `ClockSyncPolicy.kt` | Pure rules and types (`ClockSample`, `ClockAnchor`, `ClockStatus`): sample to anchor, uncertainty with age, which sample to keep, status, wording. |
| `ClockSyncTuning.kt` | Synced threshold (400 ms), assumed drift (50 ppm), unusable round trip (3 s), step (50 ms). |
| `ClockStatusLine.kt` / `ClockStatusViewModel.kt` | The status line on the Mode Picker, Setup Device and Options (Options adds what the correction is doing). |

## Limits

- The phone must reach the server (mobile data, or WiFi to the web app) at least once within roughly two hours (at 50 ppm) before the race.
  A GPS fix is the natural second source that works with no signal; not built yet.
- The reference is the server host's clock, so that host must be NTP-synced. If it is wrong, every phone is consistently wrong: still
  within 1 s of each other, but not of the web app's own start time.
- The real drift of the phones' monotonic clocks has not been measured yet; `ASSUMED_DRIFT_PPM` is a conservative guess.

Tests: `ClockSyncPolicyTest`, `AppClockTest`, `AppClockUsageTest`, `PingClockSampleTest`.
