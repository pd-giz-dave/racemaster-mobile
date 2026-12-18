package mobile.racemaster.closemode

internal object CloseModeTuning {
    // Hysteresis for the nearby list (TODO.md: "beacons that are very close drop out of the
    // list briefly") — a beacon is added the instant its first advertisement decodes, but
    // only removed after this much silence, asymmetric on purpose so one missed packet never
    // flickers it out. The shared Kable Scanner (MulePullClient) runs SCAN_MODE_BALANCED, not
    // continuous low-latency scanning — it duty-cycles, and that duty cycle is unrelated to
    // how close a beacon physically is, so even the nearest beacon can occasionally go quiet
    // for several seconds, especially with several beacons all competing for the same scan
    // windows. The previous 8s value was already longer than a single typical duty-cycle gap,
    // but evidently not long enough to absorb the worst case under that contention — raised
    // well past it instead of switching the shared scanner to continuous scanning, which
    // would also raise Bibs/Time's own background battery draw (a separate decision).
    const val STALE_AFTER_MILLIS = 20_000L

    const val RESULT_DISPLAY_MILLIS = 5_000L

    // After a successful close the beacon is ignored for this long (see ClosedBeaconGate): not relisted as nearby and not
    // recorded as re-presented. The beacon takes a moment to stop advertising and the scan delivers late (a stalled scan hands
    // over 10-40 s of held-back results at once), so a shorter gap let it straight back into the list before it had gone
    // quiet. Past the gap, hearing it again is real: it was turned back on. Raise it if closed beacons still come straight back.
    const val REAPPEAR_MIN_GAP_MILLIS = 15_000L

    // The web app polls the phone over WiFi every 30 s by default; no contact for this long (four polls) is shown as "not
    // connected" with the warning that split times will not print reliably.
    const val WEB_APP_WIFI_STALE_AFTER_MILLIS = 120_000L
}
