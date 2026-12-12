# Mule sync field lessons

Bugs in the Mule sync logic (what to pull, push and confirm, and when) found in real use, kept here so the code
comments can stay short. Same format as `ble-field-lessons.md`, which covers the Bluetooth path itself. Code
comments point here by heading.

## Loops that start together stay in step

**Seen.** A standing risk rather than a captured failure: several operators start Mule Mode within moments of
each other right before a race.

**Why.** Every phone runs its own loop on the same `AUTO_SYNC_INTERVAL`. Loops settle into whatever relative
phase they started in and never drift apart, because nothing re-randomises a fixed repeated delay, so their
scan, advertise and GATT activity keeps landing on the same instant, tick after tick.

**Code.** The delay is re-randomised on every iteration in `MuleSyncEngine`, not once at startup (two loops that
began in phase would still be in phase after one jittered wait). `MuleTuning.FIRST_SIGHTING_JITTER` applies the
same idea to a newly discovered device's first connect.

## Push must not wait for pull

**Seen.** A phone that was also recording its own data showed its new rows unconfirmed (red) for "at least a
minute", while rows relayed from other phones, acked over BLE by a different path, confirmed quickly.

**Why.** The push to the server was the last step of the pull loop. With several peers visible,
`pullAllVisibleDevices` can run for tens of seconds (connects are serialised, capped by
`OVERALL_TICK_TIMEOUT`), so push waited a full pull cycle to run and then another to confirm what it had sent
(`pushToServer` only marks synced what that round's status check independently confirms).

**Code.** The push runs on its own loop at the same jittered cadence, independent of pulling. It is a plain
HTTP round trip with no radio contention, so it has no reason to wait.

The manual "Force sync" had the same shape (pull everything, then push) and now runs the push alongside the
pull too, with a second push pass afterwards only if the pull stored something. Peers themselves stay
serial (`visitGate`): the phone has one connect slot, so overlapping Bluetooth visits only evict each other's
links.

## A confirmation must reach its source

**Seen.** Two mules that both relayed the same leaf's data, and also pulled from each other, never delivered a
sink confirmation to the leaf that recorded the line.

**Why.** Each marked the confirmation "relayed" as soon as it had told the other mule, so each believed its job
done while the leaf never received it.

**Code.** In `MuleRepository.pullFrom` the "needs relaying" flag is retired only when the ack went to the source
device itself (`requestOriginDeviceId == null`, a direct pull). A relay pull's ack still carries the
`sinkConfirmedOrigins`, so the intermediate mule can relay them onward, but this device keeps offering them.

## Stale server status after a race is superseded

**Seen.** Two cases. A server holding leftover data from an earlier race that used the same label as a fresh
one. And a race adopted into a label where the device had earlier deleted a race, which the server refused every
~5 s, for ever.

**Why.** The server's reported `status` can describe a different history than the one about to be sent. For a
device's own race a status above our highest line number is impossible (nobody knows more of our lines than we
do), so it is leftover from a superseded race. And when the server holds a different generation (its `NewRace`
timestamp differs), its line cursor describes someone else's lines: the delta past it lacked this generation's
own `NewRace` and was refused (the deleted race's tombstone as line 1 made every push start at line 2).

**Code.** In `MuleRepository`, either condition makes `recordsDueForDevices` bypass the delta filter and send
everything, so the server sees the `NewRace` and replaces (or, for an older relayed copy, refuses) properly.
The first version keyed the bypass off the local `NewRace` row's `syncedAtMillis` still being null. That
deadlocks: bypassing keeps what was just sent equal to the whole history, so the "only mark synced what the
status check confirms" rule can never fire, so `syncedAtMillis` is never set, so the bypass never turns off.
Comparing the server's reported status has no such problem: once the push replaces the server's file, the
status drops to at most our own maximum and the bypass stops by itself.

## A best-effort failure must stay visible

**Seen.** After the confirmation ack inside `readDeviceInfo` was made best-effort, confirmations quietly stopped
reaching leaf devices with no sign on screen.

**Why.** Making the failure non-fatal also swallowed the fact that it had happened, so a still-broken relay
became invisible instead of merely non-fatal.

**Code.** The ack is best-effort because a device stays in the owed set until an ack genuinely lands (so a
failure is retried on a later reconnect) and must not cost the read already in hand. It stops at the first
failed batch, since a write that hung on this connection will hang again. `onAckFailure` reports the failure to
the caller instead of only logging it.

## A relay that is behind is not a reset race

**Seen.** zingy-brook, holding about 2,500 of mighty-bunting's records pulled directly, lost all of them every few
minutes and pulled them again, 150 at a time, from line 7051. The next time it relayed through humble-ibis the
cycle began again.

**Why.** humble-ibis's relay manifest reported a lower last line for mighty-bunting than zingy-brook already
held, because humble-ibis copies it on its own schedule. A direct read that reports less than our cursor means the
source's race was reset, so the relay leg used the same rule and pulled from line 0. That batch contained the
origin's NewRace marker, which replaces everything held for the source (see `storePulledRecords`), so the rows
pulled directly were deleted. Rows not yet pushed to a server are lost if the origin then leaves range.

**Code.** A relay pull always continues from the cursor (`relaySince` in `MuleSyncEngine`); only a direct read
resets. A reset race reached only through a relay is picked up once the relay's copy passes the cursor or the
origin is next read directly.

## A confirmation that never arrived must not stay owed

**Seen.** zingy-brook reported 2,578 "unsynced" records although the web app held nearly all of them: 2,550 of
mighty-bunting's lines (7051–9600) sat unconfirmed because the web app's cursor for that origin was already past
them, so it never asked for them again, and an ack that never arrives is never re-sent.

**Why.** Rows re-created after a wipe come back unconfirmed, and a dropped ack leaves its lines owed. Only a
confirmation clears them, and the web app only confirms the lines it newly pulls.

**Code.** The web app's `since` on `GET /api/local/{race}/history` and `/relay/history` is proof it holds everything
up to that line (the Bluetooth path used to do the same from a sink's `sinceLineNumber`; that went when the web app stopped using Bluetooth), so the phone marks
those rows confirmed on that request (`LocalHttpServer.backfillOwnRaceAck` / `backfillRelayAck`). Nothing extra is
sent, and it heals on the web app's next poll. The WiFi ack of the phone's own lines also sets each line's synced
mark now, as the Bluetooth ack always did.

## State that restarts must not make wrong

**Announced races.** The web app's race list a phone relays over Bluetooth was written to every peer on every visit.
Each phone now reports a fingerprint of the list it holds in its DeviceInfo (`annKey`, kept short for the single-read size limit), and a peer sends
only when that differs from its own. A phone that restarted reports "" (it holds nothing) and is sent the list again;
an older build also reports "", so it is sent it as before. The list itself stays in memory only, deliberately: the web
app re-announces within a poll, and a saved list could name a race nobody announced this session.

**Manifest version.** `relayManifestVersion` restarted at 0 with the service, and the web app keeps its cached relay
manifest keyed on that value for as long as its page is open. A restart could therefore land on the value it had
cached, with different contents, and the web app would carry on using the old manifest. It now starts from the clock.

**What was already safe.** The relay manifest is read from the saved pulled records, the targeted-progress inbox
and each peer's last-known progress vector are saved, and the web app's cursors live in the browser. None of them
depend on a service having stayed up.

## Measured: a heartbeat took 67 s to turn green

**Seen.** Two Count Mode phones each recorded a heartbeat once a minute, with zingy-brook relaying to the web app over
WiFi. Over 58 heartbeats per leaf, recording to "synced" on the leaf took a median 67 s (p90 about 100 s, worst 188 s):

| Leg | Median | p90 |
|---|---|---|
| leaf records → mule pulls | 31–35 s | 62–66 s |
| mule pulled → web app acks (WiFi) | 3 s | 5 s |
| web app acks → mule delivers the confirmation | 30 s | 38 s |
| delivered → leaf shows it | 0 s | 0 s |

**Why.** Both slow legs are waiting for the mule's next visit to that leaf: visits start a median 20 s apart, and each
takes about 12 s (a 3.5 s connect, then about 6 s for the first read). The confirmation needs a second visit, and that
visit dialed the leaf's *new* address (it re-advertises under one after every connection) from cold, although the link
from the pull was still open on the old one for about 20 s. The leaf had updated its advert within 0.3 s of recording,
yet the mule dialed 38 s later while idle.

**Code.** The web app's ack now wakes the engine at once (`MuleRepository.confirmationOwed` → the confirmation kick),
which revisits that leaf on the link the pull left open (`HeldLink`, `CONFIRMATION_LINK_WINDOW`) with no interval; and
the web app polls the phone every 2 s over WiFi. Every visit now logs what started it (`connectReason`: advert newer,
confirmation due, backstop, ...) and how long its news waited, and the scan logs each advertised-line change, so the
first leg can be traced to its cause from a connection log.

### Follow-up: why the first leg stayed at the 60 s backstop

After the confirmation revisit (below), recording to "synced" fell to a median 43–47 s (p90 65–70 s), and what was left
was the leaf-to-mule leg: every pull was started by the 60 s backstop, none by an advert change, and the mule's stored
view of a leaf stayed ten heartbeats stale.

**Not the cause: the mule holding the leaf's link.** The link is now released once a confirmation has gone over it (or
after `CONFIRMATION_LINK_WINDOW`), and 25 of 25 were released, with no change to the first leg.

**Cause (from the logs, not yet changed in code).** The two leaves are Count Mode phones paired with each other. While
paired, `AdvertisingRefreshCoalescer` suppresses advert refreshes on purpose (a restart gives the phone a new address and
breaks the pair's stable address). The leaf still builds the new payload on every heartbeat (`scan response payload
(... lastLineNumber=N)`), but the `identity updated in place` line that follows never appears: from 19:25 to 20:05, none, on
either leaf, against one a minute (19:15–19:22) while they were not paired. So a paired Count phone's advertised line
number is frozen, and the mule's advert-driven gate cannot see its new lines.

**Open question.** `AdvertisingSet.setAdvertisingData` updates the payload in place with no new address, so the
suppression may only need to cover the stop-and-restart fallback. Whether Count Mode pairing stays stable with in-place
updates still allowed has not been tried.

**Result of allowing in-place updates while suppressed.** `AdvertisingRefreshCoalescer.nextCheckDelayMillis` now takes
`inPlaceUpdateAvailable`, which `BleHardwareService` sets while an advertising set is live: a suppressed phone still
updates what it advertises in place (same address), and only the stop-and-restart path stays blocked. Over 11 heartbeats
per leaf (about 14 minutes), recording to "synced" on a leaf took a median 15–17.5 s (p90 17–21 s), from 42–45 s; every
pull started by "advert newer" (26 of 26) instead of the 60 s backstop. Pairing held: the paired phone still received
17 hellos a minute from one partner address, as before.
