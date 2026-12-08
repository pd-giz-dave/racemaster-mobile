package mobile.racemaster.battery








/** Rated/design full-battery capacity per phone model, in µAh — needed because Android has no API
 *  for this (see [BatteryRepository]'s own doc: [android.os.BatteryManager] only reports the
 *  battery's *current* state). The one thing that looked like a workaround,
 *  `/sys/class/power_supply/battery/charge_full`, turned out to be a static per-driver constant,
 *  not a real reading — and confirmed **permission-denied outright**, even to the `shell` user,
 *  on both a Samsung Galaxy XCover7 (Android 16) and a Xiaomi Mi 9 SE (Android 10) when actually
 *  tested live, so it's not something later/other phones joining the fleet can fall back on
 *  either. There is no reliable device-side source for this number at all — it has to be
 *  maintained by hand.
 *
 *  **Deliberately a plain hand-maintained table, not a live scrape of some spec site** —
 *  researched and ruled out: GSMArena is the one source with good coverage, but has no API and
 *  actively dislikes scraping; every unofficial wrapper found is small/unmaintained; and this
 *  field app needs to work fully offline anyway, where a wrong or unreachable scrape would
 *  silently corrupt a health reading rather than just not show one. A rated capacity also never
 *  changes once a phone ships, so there's nothing to keep in sync after the one-time lookup —
 *  unlike (say) a currency rate, this is a fact that only needs recording once per model, not
 *  re-fetched. See TODO.md for this decision's own context.
 *
 *  **Keyed on [android.os.Build.MODEL]** (the exact model number, e.g. "SM-G390F"), matching how
 *  spec sites publish it — not [android.os.Build.DEVICE]'s internal codename (e.g. "xcover4lte"),
 *  which rarely appears on a spec page at all. A phone whose model isn't in this table reads as a
 *  `null` health estimate (see [BatteryRepository.sampleOnce]) — "health not available on this
 *  device" to the operator — never a guessed/wrong number.
 *
 *  **To add a new model**: search "<model name> GSMArena battery" (or the manufacturer's own spec
 *  page) for its rated/typical capacity in mAh, multiply by 1000 for µAh, and add one line below
 *  — `Build.MODEL` on the actual phone is the authoritative key (check via Setup Device/adb, not
 *  guessed from the marketing name) since it doesn't always match the public model number. */
object BatteryCapacityDatabase {
    // mAh × 1000 = µAh, matching BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER's own unit.
    private val RATED_CAPACITY_UAH: Map<String, Long> = mapOf(
        // Samsung Galaxy XCover4 — this fleet's own phones. 2800mAh, Samsung's published spec.
        "SM-G390F" to 2_800_000L,
        // Samsung Galaxy XCover7 — 4050mAh confirmed via Samsung's own regional spec pages and
        // GSMArena (a pre-launch FCC filing had shown 3950mAh/25W charging, but the final retail
        // spec is 4050mAh/15W — use the retail figure).
        "SM-G556B" to 4_050_000L,
        // Xiaomi Mi 9 SE — 3070mAh, GSMArena/Kimovil/YugaTech all agree.
        "Mi 9 SE" to 3_070_000L,
    )

    fun ratedCapacityUAhFor(model: String): Long? = RATED_CAPACITY_UAH[model]
}
