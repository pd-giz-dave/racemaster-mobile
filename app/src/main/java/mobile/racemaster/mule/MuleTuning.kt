package mobile.racemaster.mule

import mobile.racemaster.ble.BleTuning
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

internal object MuleTuning {
    // Added on top of BleTuning.NATIVE_CONNECT_TIMEOUT for connectTo's outer bound only. BleHardwareService's
    // connect bounds just the native connect at BleTuning.NATIVE_CONNECT_TIMEOUT, then adds its own settle delay
    // (2s) and MTU negotiation, plus any wait for the single connect permit — so with the same
    // 10s here the outer bound routinely raced a slow-but-successful connect (a field log shows
    // a connect succeeding after 9285ms) and gave up on it. Giving the subprocess's own clean
    // timeout room to fire first makes it the ordinary failure report; this one stays a
    // backstop. A timeout here also now abandons the subprocess-side request (see
    // BleSubprocessConnection.connect), so it can't leak the connect gates either way.
    val CONNECT_OUTER_SLACK = 6_000.milliseconds

    // connectTo's outer bound: the subprocess's own native connect timeout plus the slack above, so
    // the subprocess's clean timeout always fires first. Derived, so changing either input moves
    // this with it. Deliberately independent of MuleGattProfile.RECOMMENDED_POLL_INTERVAL_MS (see
    // that constant's own doc): these bound how long a real connect handshake may take, a
    // hardware-bound concern unrelated to how often the sync loop re-polls.
    val CONNECT_OUTER_TIMEOUT = BleTuning.NATIVE_CONNECT_TIMEOUT + CONNECT_OUTER_SLACK

    // How long after a connection to an address the idle link BleHardwareService keeps open can
    // still be trusted to be up (a held link is reused by the next call within a tick, in ~3ms).
    // Past it, the address counts as used up — see [isAddressSpent].
    val SPENT_ADDRESS_REUSE_WINDOW = 10_000.milliseconds

    // How long to wait for a peer's new address before dialing a used-up one anyway. The scan
    // normally delivers the re-advertised address within ~0.2–1.7s of the connection (measured).
    val SPENT_ADDRESS_GRACE = 4_000.milliseconds

    val SPENT_ADDRESS_POLL = 250.milliseconds

    // How long a failed dial keeps its address treated as abandoned — see addressFailedAtMillis.
    val FAILED_ADDRESS_WINDOW = 30_000.milliseconds

    val SCAN_HEALTH_LOG_INTERVAL = 30_000.milliseconds

    val CONNECT_QUEUE_LOG_THRESHOLD = 250.milliseconds

    const val ADDRESS_HISTORY_MAX = 256

    const val ADDRESS_SET_MAX = 1024

    const val ADDRESS_HISTORY_TTL_MILLIS = 10 * 60_000L

    val PULL_TIMEOUT = 15_000.milliseconds

    // Bounds readDeviceInfo's own MTU negotiation + characteristic read, once connected —
    // deliberately its own independent budget, not shared with BleTuning.NATIVE_CONNECT_TIMEOUT above; see
    // that function's own doc for the regression this separation fixes.
    val READ_TIMEOUT = 10_000.milliseconds

    // Bounds the first GATT operations on a freshly connected link — the device-info read, the
    // peer hello write, the peer-since read: each a few bytes that complete in ~1s when the link
    // is healthy. Seen live: on one phone the stack stalled (scanning included) for the whole
    // 10s these used to be given, then the exchange failed anyway; ending a stalled link in 4s
    // instead gives the stall less time to blind the scan and the retry sooner.
    val FIRST_OPERATION_TIMEOUT = 4_000.milliseconds

    // Bounds a single WithResponse write's wait for the peripheral's GATT response —
    // see the two call sites' own docs for why this can't just fall under PULL_TIMEOUT.
    val ACK_WRITE_TIMEOUT = 10_000.milliseconds

    // Bounds deliverProgressPayload's own multi-chunk write loop for ONE page of progress
    // (ProgressTuning.BLE_PAGE_RECORDS records, ~3 KB: about 8 writes of MAX_SAFE_CHUNK_SIZE_BYTES),
    // which takes more individual writes than a single ack batch ever would, so this covers one whole
    // page rather than being shared with ACK_WRITE_TIMEOUT's own single-write budget. A visit sends
    // several pages, each with its own timeout.
    val PROGRESS_DELIVERY_TIMEOUT = 15_000.milliseconds

    // Bounds deliverAnnouncedRaces' own single write — a connect-plus-one-write, not a
    // multi-chunk loop, so this stays well under PROGRESS_DELIVERY_TIMEOUT's own budget.
    val ANNOUNCED_RACES_DELIVERY_TIMEOUT = 10_000.milliseconds

    // Bounds exchangePeerData's own push-direction writeChunksPaced call (initial batch or
    // one resend batch) — same shape as PROGRESS_DELIVERY_TIMEOUT's own reasoning: a whole
    // multi-chunk transfer, not a single write.
    val PUSH_DELIVERY_TIMEOUT = 15_000.milliseconds

    // Padding added on top of this file's own outer withTimeout (PULL_TIMEOUT) whenever it
    // also has to be passed as BleSubprocessConnection.observeUntilMarker/observeUntilQuiet's
    // own timeoutMillis — keeps this file's own withTimeout the one that actually fires in
    // the ordinary "nothing ever arrives" case (producing a real TimeoutCancellationException
    // this file can catch and wrap as MulePhaseTimeoutException), with BleHardwareService's
    // own bound only as a defensive backstop slightly behind it.
    val OBSERVE_TIMEOUT_SLACK = 2_000.milliseconds

    // The timeout passed down to the :ble process for an observe-until-marker/quiet call: this
    // file's own PULL_TIMEOUT plus the slack above, so this process's withTimeout fires first.
    val OBSERVE_OUTER_TIMEOUT = PULL_TIMEOUT + OBSERVE_TIMEOUT_SLACK

    // See readDeviceInfo's own doc for why this retry exists and why both of these are kept
    // small — 3 total attempts (matching the web app's own DEVICE_INFO_ATTEMPTS) with a
    // short pause between them, not this app's much longer inter-device intervals.
    const val READ_DEVICE_INFO_ATTEMPTS = 3

    val READ_DEVICE_INFO_RETRY_DELAY = 1_500.milliseconds

    /** A device-info read that took at least this long is logged even when it succeeded. */
    val SLOW_DEVICE_INFO_LOG_THRESHOLD = 1_500.milliseconds

    // See readDeviceInfoOnce's own doc at its call site — the fix that actually worked, after
    // a per-address reconnect cooldown mirroring the web app's own RECONNECT_COOLDOWN_MS was
    // tried and reverted here (see the same doc) as a real regression: this app's own
    // multiple-reconnects-to-the-same-peer-per-tick pattern doesn't tolerate a human-paced
    // web-app cooldown value. Also used by pull()'s own ack write, right after
    // collectChunkedResponse's own control write + notification wait — confirmed live as the
    // exact same underlying issue (a write immediately following prior GATT activity on the
    // connection, not something specific to a read preceding a write), once readDeviceInfo's
    // own case was fixed and real traffic exercised this second, previously-unprotected spot.
    val INTER_OPERATION_SETTLE_DELAY = 2_000.milliseconds

    // exchangePeerData's own pull-direction settle heuristic: PEER_PULL_DATA_CHARACTERISTIC_UUID
    // chunks arrive as plain fire-and-forget notifications (no indication, no per-chunk ack —
    // see that characteristic's own doc), so unlike collectChunkedResponse's own
    // END_OF_STREAM_MARKER wait, there's no single event that reliably means "every chunk that's
    // coming has arrived." Polling for no further growth in what's been received for this long,
    // once totalChunks is already known from an earlier chunk, is the same kind of
    // no-progress-means-done heuristic PeripheralSyncService.checkStalledChunkStreams already
    // uses server-side, just client-side and far shorter (that one exists to time out a genuinely
    // stuck stream after many seconds; this one just needs to be comfortably longer than the gap
    // between two chunks sent back-to-back over a healthy connection).
    val PEER_STREAM_QUIET_PERIOD = 400.milliseconds

    // How much startAutoSyncLoop's own steady-state tick is randomized by, each and every
    // iteration — see that function's own doc for why. Deliberately narrower than
    // FIRST_SIGHTING_JITTER below (12.5% of a 5s interval is ~625ms either way): this fires
    // forever for the whole lifetime of every phone's own engine, not just once per newly-
    // discovered device, so a wide swing here would itself become a standing source of
    // schedule variance on top of everything else already competing for this radio. Only
    // widen this after real field evidence shows the current spread isn't enough, not
    // preemptively — this loop's timing has a documented history of causing real crashes
    // when tuned too aggressively (see MulePullClient.sharedConnectSemaphore's own doc).
    const val AUTO_SYNC_JITTER_FRACTION = 0.125

    // How often startProgressPollLoop() above hits the server directly for progress —
    // matches the racemaster web app's own default background-poll cadence
    // (getServerPollIntervalSeconds() in js/mobile-files-shared.js) purely for symmetry, not
    // because anything here requires the two to agree. Deliberately much coarser than
    // AUTO_SYNC_INTERVAL: this is a plain HTTP request against the configured server, not a
    // BLE radio operation competing with this engine's own scan/connect budget.
    val PROGRESS_POLL_INTERVAL = 60_000L.milliseconds

    // How long a race whose every row is already confirmed on the server goes without pushToServer()
    // asking the server what it holds (its status and generations GETs). A race with anything
    // unconfirmed is checked on every push tick regardless. This is only the backstop that notices a
    // server which lost its copy, or a row the web app acked over WiFi that never reached the server,
    // so it can be slow; it exists because those GETs cost mobile data whether or not anything changed.
    val SERVER_RECONCILE_BACKSTOP = 5.minutes

    // How often startPingLoop() above re-checks whether any started mode has gone quiet
    // long enough to need a heartbeat — deliberately much finer-grained than
    // SettingsRepository.pingIntervalSeconds' own default (60s), so a shorter configured
    // interval still gets reasonable resolution. A plain local DB check, not a network or BLE
    // operation, so a short interval here costs nothing worth budgeting against.
    val PING_CHECK_INTERVAL = 10_000L.milliseconds

    // The periodic backstop behind shouldConnect's version-gate: even a device whose
    // advertised counter never seems to move still gets a real GATT connect+DeviceInfo
    // read this often, so (a) a relay manifest change — never reflected in the advertised
    // counter at all, see shouldConnect's own doc — is still eventually noticed, and (b) a
    // scan-response payload this device somehow never manages to read (a flaky chipset, an
    // older peer build predating this payload) doesn't leave that peer stuck relying solely
    // on `decoded == null`'s own fail-safe forever. Worst-case end-to-end propagation for a
    // relayed origin is therefore roughly 2x this value (one interval for the relaying
    // mule's own manifest to be re-checked, one more for whatever's pulling from *that*
    // mule to notice) — an accepted latency tradeoff against the BLE stack load this whole
    // gate exists to remove.
    val VERIFY_INTERVAL = 60.seconds

    // The interval shouldConnect uses instead of VERIFY_INTERVAL when a device is owed a
    // sink-confirmation relay — shorter, so that doesn't sit for up to a full minute, but
    // still a real interval (not "every tick") — see shouldConnect's own doc for why an
    // unconditional every-tick force was a field-confirmed regression in a multi-phone mesh.
    val CONFIRMATION_RELAY_INTERVAL = 15.seconds

    // How long after a visit to a peer the link it left open is still worth reusing to hand it a sink
    // confirmation the moment the web app's ack arrives (see MuleSyncEngine's confirmation kick). The
    // peer's link was measured surviving ~20 s after a pull; the ack normally lands 1-5 s after it. Past
    // this the revisit dials the peer's current address like any other visit. Longer than
    // SPENT_ADDRESS_REUSE_WINDOW on purpose: that is the default for visits that carry no such hint.
    val CONFIRMATION_LINK_WINDOW = 15.seconds

    // How long a visit that just pulled records waits, link still open, for a sink to confirm them (the web app's
    // ack, or the server push's confirming round) so the confirmation goes back in the same visit. A leaf drops an
    // idle link after about 11 s, so a revisit queued behind the rest of the tick found it gone and paid a
    // cold ~12 s connect: with server sync on, a confirmation landed 26-32 s after the pull instead of ~3 s.
    // Typical confirmation arrives in 2-4 s; this bounds the wait when a sink is slow or gone.
    val SINK_CONFIRMATION_WAIT = 6.seconds

    // See refreshDeviceInfo's own doc for why first-sighting connects need to be spread
    // out even with MulePullClient.sharedConnectSemaphore already bounding how many run at
    // once, app-wide.
    val FIRST_SIGHTING_JITTER = 2.seconds

    // See autoPullIfArmed's own doc for why this ceiling exists at all.
    val OVERALL_TICK_TIMEOUT = 90.seconds

    val UNREACHABLE_DROP_THRESHOLD = 60.minutes

    val UNRESOLVED_DROP_THRESHOLD = 2.minutes

    // A single missed BLE read is ordinary noise (see DiscoveredDevice's doc comment) —
    // this many *consecutive* misses (roughly this many AUTO_SYNC_INTERVAL ticks) before
    // a device is actually flagged unreachable/shown red.
    const val UNREACHABLE_FAILURE_THRESHOLD = 3

    /** Records per page when a Mule pulls a source's backlog. A page of this size is ~40 notification
     *  chunks — comfortably inside what one BLE link delivers before the pull window closes. Seen live:
     *  with no cap, a Mule that had fallen ~1,150 lines behind asked for them all in one 294-chunk
     *  stream, which stalled around chunk 210 and was abandoned every visit; the Mule's position never
     *  advanced, so the backlog only grew and nothing ever reached the web app. See also
     *  PullRequest.maxRecords's own doc. */
    const val MULE_PULL_PAGE_RECORDS = 150

    /** Pages fetched in one visit, so one source with a huge backlog can't hold the link (and the rest
     *  of the tick) for ever — the next visit carries on from where this one stopped. */
    const val MULE_PULL_MAX_PAGES_PER_VISIT = 20

    /** Records in one HTTP request when pushing to the server. TCP resends lost packets on a live
     *  connection, but a connection that dies mid-request does not resume: the whole request is sent
     *  again, so on a weak mobile signal the odds of losing a transfer grow with how long it takes.
     *  Real device files average ~156 bytes a record, so 150 is ~23 KB — seconds even on a poor link —
     *  where an unbounded first push of a long race (~8,600 records, ~1.3 MB in the largest test race)
     *  could fail every time. The server keeps a request whole or not at all and merges by line number,
     *  so a chunk that landed stays landed and the next status check resumes after it. Matches
     *  MULE_PULL_PAGE_RECORDS in size, not in cause. See [splitPushIntoChunks]. */
    const val SERVER_PUSH_CHUNK_RECORDS = 150

    /** The least time between saves of the remembered peer progress vectors (see
     *  [MuleRepository.peerProgressVector]). They change on every visit; only the latest state needs to
     *  survive a restart, so saves are conflated and spaced out. The most a restart can lose is what
     *  changed in this window, and the next DeviceInfo read of each peer restores that. */
    val PEER_VECTOR_SAVE_INTERVAL = 2.seconds

    // See startBleWedgeWatchdogLoop's own doc. CHECK_INTERVAL is well under THRESHOLD so the
    // warning fires reasonably promptly once the threshold is actually crossed, rather than
    // adding its own extra delay on top. THRESHOLD itself is deliberately generous (minutes,
    // not seconds, unlike e.g. CountModeViewModel's own CountModeTuning.WALKED_AWAY_QUIET_MILLIS) — long
    // enough that a phone legitimately alone with nothing nearby for a while never trips it,
    // short enough to catch the problem well within a single race rather than after hours,
    // as happened in the field incident this exists to catch.
    val BLE_WEDGE_CHECK_INTERVAL = 5_000.milliseconds

    val BLE_WEDGE_THRESHOLD = 180_000.milliseconds

    const val MAX_SCAN_RESPONSE_ATTEMPTS = 2

    const val MAX_CACHED_RESPONSES = 64

    const val CACHED_RESPONSE_MAX_AGE_MS = 60_000L

    // Defensive cap on pendingProgressBytes — a progress delivery that never sends its
    // terminator (a stalled/aborted write sequence, still connected) can't grow this buffer
    // unboundedly. One delivery is one page of the race's progress log (~3 KB for the 20 records
    // ProgressTuning.BLE_PAGE_RECORDS sends), so this leaves
    // generous headroom above that without having to hold a whole race in memory.
    //
    // Increment 5: lowered from 2_000_000 (and again once progress moved to pages) — re-examined as part of the plan's own flagged
    // "Binder transaction size" risk, but it turns out not to be one for this specific path:
    // every individual PROGRESS_CHARACTERISTIC_UUID write (and therefore every individual
    // BleHardwareService.onGattWriteRequest relay of one) already arrives pre-chunked at
    // MuleGattProfile.MAX_SAFE_CHUNK_SIZE_BYTES (509 bytes) or less by the sender (the web
    // app's own js/mule-ble.js) — this constant only ever bounds how much accumulates across
    // many already-small IPC calls in pendingProgressBytes, never the size of any one of
    // them. Still tightened, purely as a sane upper bound for what this data actually is (see
    // above) rather than a leftover number from before this process split existed.
    const val MAX_PROGRESS_PAYLOAD_BYTES = 64_000

    // Bounds how long a deferred ACK response is allowed to wait on markSynced (a few
    // suspend DB calls) before sending the response anyway — see its own call site's doc
    // for why the response must always eventually go out regardless.
    val MARK_SYNCED_TIMEOUT = 5_000.milliseconds

    // Bounds respondWithCache's compute() phase — see its call site's own doc for why a
    // hang here previously meant the puller got no signal at all, not even a slow one.
    val RESPOND_WITH_CACHE_TIMEOUT = 5_000.milliseconds

    // See startBleWedgeWatchdogLoop's own doc for the field incident these answer to. The streak counts
    // *recorded attempts* (one per MuleSyncEngine readDeviceInfo call, see
    // BluetoothStateRepository.recordConnectAttempt), and each of those is itself up to
    // READ_DEVICE_INFO_ATTEMPTS (3) raw connects of ~5s each — so 5 means ~15 raw failures (~100s) with zero
    // successes anywhere. Was 8 (~24 raw failures, ~150s) checked only every 30s: measured on the
    // "zingy-brook" Mule on 2026-12-04, every wedge episode (9 in 6 hours) then ran 26–55 raw failures —
    // roughly 3 minutes of nothing reaching the web app — before the kill fired. The longest *non*-wedge
    // streak in that same log was 11 raw failures (~4 recorded attempts), so 5 still sits above ordinary
    // RF flakiness.
    const val CONNECT_WEDGE_STREAK_THRESHOLD = 5

    // Pulls that fail in a row with no pull succeeding between, after the DeviceInfo read had worked. One visit's pull is
    // already three attempts' worth of retries deep and visits run about once a minute per peer, so 5 is about five minutes
    // of nothing reaching the web app, well past ordinary RF flakiness (a pull succeeds most visits). Measured wedge,
    // 2026-12-11: every visit's DeviceInfo read worked and its CONTROL write failed, for hours — see
    // BluetoothStateRepository.transferWedgeStreak.
    const val TRANSFER_WEDGE_STREAK_THRESHOLD = 5

    // A failed pull from one peer does not count toward that streak while a DIFFERENT peer completed a pull this recently:
    // a wedged Bluetooth stack fails every peer, so the stack demonstrably works and the failure is that peer's own. Long
    // enough to span a quiet spell between one healthy leaf's pulls (a pull only happens when it has new data), short enough
    // that a real wedge — no pull succeeding anywhere — is still caught within about this window plus the streak time.
    // See BluetoothStateRepository.failureIndicatesStackWedge.
    val TRANSFER_OTHER_PEER_SUCCESS_WINDOW = 600_000.milliseconds

    // How long "the stack would not open a GATT server" must have been failing, unbroken, before the watchdog acts. The
    // advertising retry loop tries every ~3 s, so this is ~20 consecutive failures — well past the few seconds of failures a
    // Bluetooth toggle or `:ble` rebind produces on its own while the stack comes back up. Measured 2026-12-15 on
    // "mighty-bunting": GATT registrations exhausted, openGattServer returned null every 3 s for 2+ hours, nothing noticed it.
    val GATT_SERVER_OPEN_WEDGE_MILLIS = 60_000.milliseconds

    // The scan-gap trigger (see ScanGapMonitor and PeripheralSyncService's watchdog): reset the Bluetooth adapter when the
    // average scan stall stays at or above SCAN_GAP_DEGRADED_MEAN in both halves of SCAN_GAP_WINDOW. Measured 2026-12-15/16 on
    // all three soak phones: the average stall started at ~3 s on a fresh stack and grew 0.4-1 s an hour; Count Mode's false
    // "Left the pen?" prompts and pull timeouts began around 12 s, and a Bluetooth toggle cured it instantly. 8 s is
    // comfortably past a healthy stack (3-5 s) and well short of the 12 s where it hurts, so on the fastest-degrading phone
    // ("mighty-bunting", ~1 s/h) it fires about every 5 hours. 10 minutes holds 100+ stalls at the rates seen (170-200 an
    // hour), so 10 per half (a fifth of what a half normally holds) is a modest floor against a sparse window.
    val SCAN_GAP_DEGRADED_MEAN = 8_000.milliseconds
    val SCAN_GAP_WINDOW = 600_000.milliseconds
    const val SCAN_GAP_MIN_STALLS_PER_HALF = 10

    // Escalation from restarting the `:ble` subprocess to resetting the Bluetooth adapter (see PeripheralSyncService's
    // watchdog and shouldResetBluetoothAdapter). Field-measured on "zingy-brook", 2026-12-14: from about 03:30 every pull's
    // CONTROL write hung and the watchdog restarted `:ble` ~190 times over 8.5 hours without effect, until Bluetooth was
    // switched off and on by hand. The same trigger firing again within the window, with no sign of recovery in between,
    // means the restart did not work. The watchdog fires about every 3 minutes in that state, so 10 minutes always catches
    // the second firing without treating two unrelated incidents an hour apart as one.
    val ADAPTER_RESET_ESCALATION_WINDOW = 600_000.milliseconds

    // A reset takes the radio away for ~10-50 s, and one that did not help will not help a second time any sooner, so a
    // permanently faulty chip must not be toggled round the clock.
    val ADAPTER_RESET_MIN_INTERVAL = 900_000.milliseconds

    // The lower bar when the scan has ALSO gone quiet — see shouldSelfDestructForConnectFailures.
    const val SCAN_SILENT_CONNECT_STREAK_THRESHOLD = 2

    const val SCAN_SILENT_MILLIS = 45_000L

    /** How long a consumer of the shared scan waits before collecting it again after it failed. */
    val SCAN_COLLECT_RETRY_DELAY: Duration = 5.seconds
}
