# BLE field lessons

Bugs found on real phones whose cause is not obvious from the code, kept here so the code comments
can stay short. Each entry says what was seen, why, and what the code does about it; the code points
back here by heading. Add an entry when a fix needs a story to be understood. Evidence usually came
from `ble-connection-log.txt` (see `platformstatus/BleConnectionLog.kt`) compared side by side
across the two phones.

## Stale pairing candidates

**Seen.** A phone that left its mode screen with Home or Back kept showing up as a pairing candidate
in every other nearby phone's picker. Then a second instance: a phone sitting on Mode Picker that had
never opened Count or Bibs Mode this app session did the same.

**Why.** Leaving a mode screen deliberately leaves `appMode` and `activeRaceId` untouched (the mode is
resumable), so `PeripheralSyncService` kept advertising the identical group identity. The "is a mode
screen driving peer sync" flag defaulted to `true`, so a phone that had never been told otherwise
advertised its persisted race and mode as a normal candidate.

**Code.** `peerSyncScreenActive` in `PeripheralSyncService` mirrors `PeerSyncEngine.setActive` and
defaults to `false`, as the engine's own flag does. While false, `buildScanResponseData` blanks the
advertised race label and location, so the group id encodes as 0, which `PeerGroupDetector` already
treats as "no real group, never matched". No wire change or format-version bump was needed.

## Advertising suppression gating

**Seen.** First, a phone sat on Mode Picker for 6+ minutes after Stop still broadcasting its pre-stop
race and location. Second, after the pick hint was added to the broadcast, the first mutual pick
between two phones was not broadcast promptly.

**Why.** Suppression (holding the advertising address steady, see `AdvertisingRefreshCoalescer`)
existed to protect the fast repeated GATT connect to a confirmed partner. It was keyed off
`sameGroupPeerNearby` alone. Once a device went inactive there was no connect left to protect, but a
same-group peer is nearly always still nearby at a pen, so the "blank my stale identity" refresh was
suppressed indefinitely. Gating on `peerSyncScreenActive` too did not fix the second case: both are
already true the instant two phones first auto-pick each other, which suppressed exactly the refresh
that broadcasts that first pick.

**Code.** `recomputeSuppression` suppresses only when `sameGroupPeerNearby && peerSyncScreenActive &&
isPaired`, so suppression starts only once there is a real connect to protect and every pick change
during the brief Undecided negotiation broadcasts immediately.

## Pick and pair ordering race

**Seen.** One phone reached Paired and stayed there; the other sat at Undecided for 18+ minutes,
although its own scanner detected the first phone the whole time.

**Why.** `PeerSyncEngine.ownPick` and `confirmedPartnerId` were observed in two separate collectors.
Both change in the same detection tick, but two independently scheduled coroutines give no ordering
guarantee. When `isPaired`'s `SuppressionChanged` reached the actor loop's queue before `ownPick`'s
`IdentityChanged` for the same transition, the broadcast froze on the old pick hint (0, "no pick").
Once suppressed, `AdvertisingRefreshCoalescer.nextCheckDelayMillis` never fires again however long
something is pending, and nothing else would flip `isPaired` back to release it. The other side's
scanner then saw a phone permanently reporting no pick and could never confirm the pairing. The
"pairing outcome changed" trace in `ble-connection-log.txt` on each side, compared side by side, is
what caught it.

**Code.** One collector observes both values together, sends `IdentityChanged` (if `ownPick` changed
since the last one) and only then calls `recomputeSuppression`, so the order is guaranteed by program
order, not by two schedulers.

## Library initialisers do not run in the :ble process

**Seen.** The `:ble` process crashed and restarted in a tight bind loop: the first scan threw
`UninitializedPropertyAccessException` from inside Kable, and later the same exception from
`com.juul.tuulbox.coroutines.TuulboxCoroutinesInitializerKt.getApplicationContext` the first time that
library's adapter-state flow was touched after a cold start.

**Why.** Kable and tuulbox take their `Context` from androidx.startup `Initializer`s registered through a
manifest `<provider>`. A component with no explicit `android:process` is only instantiated in the app's
default process, so in `:ble` they never run. Fixing Kable did not fix tuulbox: it is a separate `lateinit`
in a different library.

**Code.** `BleHardwareService.onCreate` calls `KableInitializer().create(...)` and
`TuulboxCoroutinesInitializer().create(...)` by hand. Any new library that initialises itself through
androidx.startup needs the same treatment before the `:ble` process uses it.

## Sticky service restarts without permission

**Seen.** Revoking the Bluetooth permissions in system Settings while `PeripheralSyncService` was running
put the app in a crash loop until something re-granted a permission.

**Why.** The service is `START_STICKY`, so the OS restarts it after the process dies and calls `onCreate()`
directly, with none of the permission gating the app's own start paths have. `startForeground()` with the
connected-device type then throws `SecurityException` when no Bluetooth permission is held.

**Code.** `onCreate` re-checks the permissions and calls `stopSelf()` if any is missing. The operator notices
through Setup Device's Bluetooth status row, and re-granting restarts the service normally.

## The ack response follows the work

**Seen.** Sink acknowledgements were unreliable, and one Mule-to-server-app sync stalled until Bluetooth was
manually toggled off and on.

**Why.** The central treats a successful ack write as licence to stop re-offering that ack's
`sinkConfirmedOrigins`. A response sent before `markSynced` ran left a window where a crash or disconnect
silently lost a confirmation the central believed delivered. The opposite failure: the central's ack
`write()` blocks until the response arrives, so if `markSynced` threw or hung (a DB stall), no response was
sent and the puller waited until the OS tore the connection down.

**Code.** `handleAckWrite` sends the response only after `markSynced` has finished, nothing blocking while it
waits (the response is just sent later, which is ordinary for a write-with-response). The response is in a
`finally`, with `MuleTuning.MARK_SYNCED_TIMEOUT` bounding the work, so it is always sent.

## Chunk size follows the negotiated MTU, capped

**Seen.** Truncation corruption on the receiving side; separately, a whole-app crash.

**Why.** A fixed chunk size larger than the un-negotiated default MTU (23 bytes) is silently cut off by the
BLE stack in transit. The negotiated MTU is not a safe bound on its own either: Android does not guarantee
it matches the request, and a large enough value produced a chunk over the hard 512-byte GATT attribute limit,
where `notifyCharacteristicChanged` throws uncaught and takes the app down.

**Code.** `sendChunked` sizes chunks to the negotiated MTU minus the 3-byte ATT header, capped at
`MuleGattProfile.MAX_SAFE_CHUNK_SIZE_BYTES`, in one place shared by every response path.

## Scan flow dies when the radio goes off

**Seen.** Two failures with the same cause. A fresh phone whose Bluetooth had never been on crashed the whole
process on first subscription. Worse, turning the radio off mid-scan stopped every nearby beacon and peer
being seen, silently, until the app was force-stopped.

**Why.** Kable's `advertisements` flow throws `UnmetRequirementException` when the OS radio is off, at first
subscription and mid-stream. The throw happens inside `shareIn`'s upstream collector in `MulePullClient`'s own
scope, not in any caller's scope, so a caller's `try/catch` never sees it and the scope has no handler.
Callers checking `BluetoothStateRepository.isEnabled()` before subscribing prevents only the first case.
Mid-scan, the throw ends `shareIn`'s upstream for good: it relaunches only on a 0-to-1 subscriber transition,
which never happens again for process-lifetime engines, and the shared flow just stops emitting.

**Code.** `retryWhen` on the shared flow keeps the upstream alive so turning Bluetooth back on recovers every
subscriber. Each engine also gates its subscription on `isEnabled()` and on `bluetoothOff` (see
`SettingsRepository.bluetoothOff`: no scanning, no advertising). Unsubscribing, not just discarding results, is
what lets the real native scan tear down.

## Connect budgets are per phase

**Seen.** After an optional ack write was added to `readDeviceInfo`, even the plain read, which used to succeed
reliably, failed every time on a marginal link.

**Why.** The connect, read and ack write shared one combined budget sized before the ack write existed. The
extra step pushed the total past it often enough to fail everything.

**Code.** Connect (`connectTo`), read (`MuleTuning.READ_TIMEOUT`) and each ack batch
(`MuleTuning.ACK_WRITE_TIMEOUT`) each get their own budget, so each phase fails on its own merits.

## A second connect right after a disconnect fails

**Seen.** A `readDeviceInfo` connect followed moments later by a separate connect to the same peripheral to
relay a confirmation failed at the connect step every time, always at the native connect timeout, while the
read's own connect kept succeeding fast.

**Why.** Some BLE stacks evidently cannot or will not accept a second incoming connection from the same central
right after the previous one from it disconnected. The exact cause was not isolated.

**Code.** An owed confirmation is delivered on the same connection as the routine DeviceInfo read
(`sinkConfirmedOrigins` on `readDeviceInfo`, with `pullerDeviceId` required alongside it), not on a separate
reconnect.

## Settle between GATT operations

**Seen.** The Sony-Mule investigation: an ack write following the DeviceInfo read reliably timed out, and later
the pull's ack write ("Auto-pull failed: timed out acking") did the same.

**Why.** Three rounds. (1) No delay: the write timed out. (2) A general post-connect settle plus a per-address
reconnect cooldown, mirroring the web app: neither helped, and the cooldown was a regression, because this app
reconnects to the same peer several times in one tick (unlike the human-paced web app), so a 10 s cooldown per
reconnect compounded until whole ticks exceeded `OVERALL_TICK_TIMEOUT` and healthy devices were reported
unreachable. Reverted. (3) Reordering the write ahead of the read: the write then succeeded and the read
failed instead, with `GattRequestRejectedException` ("device is busy, a previous request is still in
progress"). That settled it: the problem was never time since connect or since a prior disconnect, but issuing
a second GATT operation too soon after the first one's completion, whichever operation it is.

**Code.** `MuleTuning.INTER_OPERATION_SETTLE_DELAY` is applied between consecutive GATT operations on one
connection (`readDeviceInfoOnce` before the ack, `pull` before its ack write), and only when there is a batch
to send. Kept deliberately generous: the cost is a barely noticeable pause, the alternative is the failure.

## Two phones dialling each other collide

**Seen.** Every status-133 central-connect failure in peer sync lined up, to the millisecond, with that same
remote address landing on this device's own GATT server (`onServerConnectionState status=0`) in Android's
`gatt_api.cc` log, across real two- and three-phone sessions.

**Why.** A controller cannot establish both directions of a link between the same two devices at once; one
side wins and the other fails. With each engine's pull loop on an uncoordinated ~1 s plus jitter cadence, two
phones polling each other collide often, and a third phone adds more pairs.

**Code.** A randomised cooldown after a failed pull, applied independently by each side (no clock sync needed),
doubling per consecutive failure against the same peer (`PeerBackoffState`) so colliding pairs fan their
retries apart geometrically.

## One shared timeout across peers

**Seen.** With a second nearby phone (the first real three-phone field test), connects failed in a way that read
as BLE hardware flakiness. Android's raw stack log showed `GATT_CancelConnect` firing within milliseconds to
~2 s of a fresh `GATT_Connect`, far too fast for a real link-layer failure.

**Why.** An earlier 20 s `PULL_TICK_TIMEOUT` wrapped the loop over every nearby peer in one `withTimeout`. That
was fine with one peer (all two-phone testing ever exercised), but `readDeviceInfo`'s own worst case already
exceeded it for a single struggling peer, so with two peers the first one's retries ate the budget and whatever
connect was in flight for the other was cancelled mid-handshake.

**Code.** `PeerSyncTuning.PULL_PEER_TIMEOUT` bounds one peer's whole pull (connect, device-info retries, the
pull itself) separately for each peer, sized like `MuleTuning.OVERALL_TICK_TIMEOUT`. `TuningInvariantsTest`
asserts it exceeds one connect plus one pull.

## Stale GATT links pile up and nothing closes them

**Seen.** After a 4-hour soak (2026-12-11) a Mule stopped pulling from both leaf phones for hours: every visit read
DeviceInfo fine, then its CONTROL write failed (`Write failed: Unknown`) and nothing reached the web app.
`dumpsys bluetooth_manager` on the leaves listed GATT-server connections 2 to 14 hours old, to addresses that had
rotated away long before; the `:ble` process had never been told they ended. The watchdog never fired, because the
successful DeviceInfo reads kept resetting its connect-failure streak.

**Why.** Addresses rotate about once per connection, so a link whose disconnect callback is lost can never be matched
to anything again, and nothing in the app ever closed a link on its own initiative. Whether the leftovers caused the
write failures or merely accompanied them is not established (an HCI snoop would show the real status).

**Code.** `BleHardwareService.startStaleStateSweeper` runs every 30 s in the `:ble` process: it cancels inbound links
silent for 5 minutes, forgets links the stack no longer lists, rebuilds the GATT server if a cancelled link survives,
closes a held reuse connection after a minute and ends connect leases the main process forgot. Decisions are in
`StaleLinkPolicy.kt` (tested). Actions are logged as `[sweep]`. A third watchdog trigger,
`BluetoothStateRepository.transferWedgeStreak`, restarts `:ble` after 5 pulls in a row fail following a good read.

**The sweep must not touch links this process dialed itself.** A link we hold as a central connection (the Count Mode
peer link between two count phones, held for the whole race) can also be listed by the stack as a GATT-server
connection, with no server-side traffic because everything flows the other way. The first sweeper judged it idle and
rebuilt the GATT server every 10 minutes for four hours (mighty-bunting, soak5). `planStaleLinkSweep` now takes the set
of outbound links and never cancels them or counts them towards a rebuild.

## A phone with its screen off stops hearing an unfiltered scan

Android 8.1+ stops delivering results to a scan that has no filters the moment the screen turns off. Measured on
humble-ibis (SM-G390F, Android 9), 2026-12-18: 284 results per 30 s, none within 10 s of the power button, back on wake.
Beacons and peers were unseen while an operator's phone was "off", and Count Mode asked "Left the pen?". Advertising and
GATT sync were not affected (the mule kept pulling).

**Fix.** `BleHardwareService.matchOurAdverts` gives the scan native filters: the Mule service UUID for phones
(`ScanForwardFilter.NATIVE_SERVICE_UUIDS`; the Mule Mode marker UUID always rides in the same packet, so it needs no filter
of its own) and the DX-CP27's vendor service data `0xFEAB` for beacons (`NATIVE_SERVICE_DATA_UUIDS`; Android cannot match a
name prefix such as `RM.NNN±P`, and `0xFEAB` is in every advert the beacon sends). `ScanForwardFilter.isOurs` still runs on
what gets through. The service data is `00` under mask `00`, not null: Android 16 turned a null-data filter into an empty
match-all one. Both Android 9 test phones deliver about 350-550 results per 30 s this way, screen on or off, and a named
beacon (`RM.001-64`) was seen with the screen off. Side effect: the raw stream the stall tracker watches is now only our
adverts, not every device in the room.

**Only on Android 14 and older (`ScanFilterChoice`).** Android 15+ shares a small pool of hardware filter slots between all
apps (30 on the Android 16 SM-G556B, 27 of them held by Samsung's own beacon manager, mcfserver, mcfds and Google Play
Services) and blocks a scan whose filters do not fit (`dumpsys bluetooth_manager`: `Blocked: 3 filters of mobile.racemaster
becuz only 0 slots left`). On witty-warbler the filtered scan worked for 10 minutes with the screen off, then the planned
restart came back blocked and the app's scans delivered nothing at all, unfiltered retries included. Those phones start
unfiltered, as before, so screen-off scanning is **not** solved there. A scan that goes silent for 30 s is retried the
other way (filtered / unfiltered) on every phone. The adapter's `isOffloadedFilteringSupported()` is true on both models,
so the SDK level is the gate. Not yet known: whether Android 10-14 phones with hardware filter pools behave like the 16.

**Open.** The watchdog counts transfer activity as life, so a scan that is dead while the phone still syncs is not flagged.
