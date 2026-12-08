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
}
