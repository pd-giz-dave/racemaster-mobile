# The Mule BLE protocol

How phones exchange race records over Bluetooth LE, and how the RaceMaster web app joins in as a
client. Code: `mule/MuleGattProfile.kt` (UUIDs, constants, framing), `mule/MuleMessages.kt` (message
types), `mule/PeripheralSyncService.kt` (the serving side), `mule/MulePullClient.kt` and
`mule/MuleSyncEngine.kt` (the pulling side). Raw radio access goes through the `:ble` process (see
`ble/README.md`). Tuning values are in `mule/MuleTuning.kt`; see `docs/tuning-constants.md`.


Every device (Time, Bibs, and Mule alike) runs `PeripheralSyncService`, which advertises one
GATT service (`MuleGattProfile.SERVICE_UUID`) so any nearby Mule can discover and pull from it
with zero pairing/operator involvement. This is what lets data recorded on an isolated phone out
on the course get back to race control, potentially hopping through several Mule phones along
the way — and it's also what the RaceMaster web app's own `js/mule-ble.js` (in the sibling
`~/racemaster` repo) speaks as a client, connecting directly to a phone over Web Bluetooth to act
as a "sink" with no internet involved. **A wire-shape change here needs a matching change there**
— see that file's own doc comment, which mirrors this one.

Twelve characteristics on that one service; the first four (below) are the Mule relay pull, the other eight are listed in "Later characteristics" at the end. There is also a scan-response payload advertised alongside
it (see "Advertised identity" below). `mule/MuleGattProfile.kt` defines every UUID and constant named
below, and `mule/MuleMessages.kt` the message types (`DeviceInfo`, `PullRequest`, `AckPayload`, …):

| Characteristic | Direction | Carries |
|---|---|---|
| `DEVICE_INFO` | central reads | One JSON `DeviceInfo` — this device's own `deviceId`/`raceLabel`/`lastLineNumber`/`deviceName`, plus `relayCount` (see below) |
| `CONTROL` | central writes | One JSON `PullRequest` — what to stream back over `DATA` next |
| `DATA` | peripheral notifies | A chunked, notified JSON array (`SyncRecord[]` or `RelayManifestEntry[]`, depending on the `PullRequest` that triggered it) |
| `ACK` | central writes | One JSON `AckPayload` per batch — which `recordUuid`s were received, and whether this puller is itself a genuine sink |

**`DEVICE_INFO` is a single, unchunked GATT read** — bounded by the ATT protocol's own hard
512-byte attribute value cap (`MuleGattProfile.MAX_SAFE_CHUNK_SIZE_BYTES`), which nothing can
serve a larger value past. This is why it only ever reports `relayCount` (a plain `Int`), never
the actual list of what's being relayed — seed a phone with data pulled from more than a
handful of other devices and an embedded list would blow straight through that cap with no way
to recover. The real list only ever travels over `DATA`, on demand.

**Advertised identity — a scan-response payload, read without ever connecting.** Alongside the
bare service UUID (all the primary advertisement carries), `PeripheralSyncService.startAdvertising`
also sends a second, legacy scan-response packet built by
`MuleGattProfile.encodeAdvertisedIdentity`: this device's `deviceName` and `lastLineNumber`,
packed into Bluetooth manufacturer-specific data (`ADVERTISING_MANUFACTURER_ID`) under a small
magic-number/format-version header so a decoder can always fail safe (return `null`, never throw)
against a truncated read, an old peer's advertisement predating this payload, or a future format
version. `MuleGattProfile.decodeAdvertisedIdentity` (used by `MulePullClient`) reads this straight off an already-scanned
`Advertisement` — no GATT connect involved. **This is a cheap, non-authoritative hint, never a
substitute for a real `DEVICE_INFO` read** — the `shouldConnect` gate (`mule/MuleSyncPolicy.kt`, called by `MuleSyncEngine`) uses it purely
to decide *whether* a real connect is worth attempting this tick (skipped only when the advertised
counter is unchanged from what was last actually confirmed, and even then only until a periodic
`VERIFY_INTERVAL` backstop forces a real check regardless — see that gate's own doc for why: a
relay manifest change is never reflected in this payload at all). Every other field
(`deviceId`/`relayCount`, and `lastLineNumber` itself once actually used) still
only ever comes from a genuine `DEVICE_INFO` read.

Replacing the old "connect and read `DEVICE_INFO` from every visible device, every
`RECOMMENDED_POLL_INTERVAL_MS`, unconditionally" loop with this gate is what this whole payload
exists for — that unconditional load (every peer, every ~5s, on top of already
simultaneously scanning and advertising and running a GATT server on one radio) is what the field
evidence behind this redesign pointed at, both this app's own `PeripheralSyncService` and the OS
Bluetooth daemon crash-restarting under it. The advertise/scan settings were relaxed to match
(`ADVERTISE_MODE_LOW_POWER`/`ADVERTISE_TX_POWER_MEDIUM` in `PeripheralSyncService`,
`SCAN_MODE_BALANCED` in `MulePullClient` — both were previously the aggressive LOW_LATENCY/HIGH
end of their respective scales).

**`DATA` is where anything of unbounded size travels**, chunked to fit whatever ATT MTU actually
got negotiated (`PeripheralSyncService.sendChunked`/`onMtuChanged`), each chunk sent as its own
notification, terminated by a single `MuleGattProfile.END_OF_STREAM_MARKER` byte — the central
just concatenates notifications until it sees that marker, then JSON-decodes the result
(`MulePullClient.collectChunkedResponse`; `js/mule-ble.js`'s `collectDataStream`/
`pullChunkedArray` mirror this exactly). A `PullRequest` decides what gets streamed:

- `originDeviceId`/`originRaceLabel` both null (the default) → this device's own unsynced
  history since `sinceLineNumber` (`PeripheralSyncService.computeRecordsPayload`).
- Both set → a specific `RelayManifestEntry` this device is relaying on another, genuinely
  different device's behalf (`computeRelayedRecordsPayload`) — this is what lets a Mule relay another
  Mule's already-pulled data on to a third device, not just serve its own race.
- `requestRelayManifest: true` → this device's own current `List<RelayManifestEntry>`
  (`computeRelayManifestPayload`) instead of any records at all. A puller only bothers with this once
  it's seen `DeviceInfo.relayCount > 0` (`MuleSyncEngine.pullAllVisibleDevices`/
  `MulePullClient.pullRelayManifest`; `js/mule-ble.js`'s `pullRelayManifestEntries`) — a leaf
  Time/Bibs phone (always `relayCount == 0`) never pays this extra round trip.

`PullRequest.requestKey` (optional — an old-build requester simply gets no benefit) lets the
peripheral recognize a *repeat* of the exact same ask — same puller, same origin, same
`sinceLineNumber` — and replay its already-computed answer instead of redoing the work
(`PeripheralSyncService`'s `recentResponses` cache, seen via `respondWithCache` and
`cacheAfterAnswering` in `mule/PeripheralSyncPolicy.kt`). It's deliberately a deterministic function of who's asking for what
(`computeRequestKey` (`mule/MulePullPolicy.kt`) / `js/mule-ble.js`'s identical `computeRequestKey`), never a
fresh random value — a random key could never collide with itself, so could never actually get
deduped. The cache is invalidated wholesale the instant the underlying data it could answer with
changes (a new `ServingState`, a new relay manifest) — that invalidate-on-change hook is the real
correctness mechanism; a size cap and an absolute age ceiling on top are pure defensive backstops.
This is responder-side work-avoidance for a *repeated* ask (e.g. a requester retrying after a
dropped connection), not a substitute for `recordUuid`-based data dedup — a genuinely different
requester, or the same data reaching a puller via a different peer/route, was already fully
idempotent before this existed (see `MuleRepository.lastPulledLineNumber`'s per-origin delta
cursor) and stays that way regardless of `requestKey`.

**Acking** happens after a `DATA` pull completes: the puller writes one or more `AckPayload`s to
`ACK`, split across as many separate writes as needed to stay under the same 512-byte cap
(`ackBatches` (`mule/MulePullPolicy.kt`) — the write-side analogue of `DATA`'s own notify-side chunking,
since a GATT write has no chunking mechanism of its own to lean on). `AckPayload.sinkConfirmedOrigins` is what
turns a plain "relayed to a mule" (orange) into a genuine "reached a sink" (green) confirmation
(the web app acks over WiFi instead, see `localserver/README.md`; it no longer uses this
characteristic, and an old `isSink` key is ignored) — see `LineSyncState`/`PeripheralSyncService.markSynced` for how that tri-state is decided and
surfaced.

### One connection, start to finish

What one Mule's `MulePullClient.pull`/`pullRelayManifest` call actually does against one
peripheral's `PeripheralSyncService`, in order — the relay-manifest leg only happens at all when
the `DEVICE_INFO` read just before it reported `relayCount > 0`, and the "pull a race" leg
repeats once for this device's own race and again for each relevant `RelayManifestEntry` the
manifest leg returned. **This whole exchange may now not happen at all for a given tick** — see
"Advertised identity" above: `shouldConnect` decides, from the peripheral's
scan-response payload alone, whether even the first `connect()` step below is worth attempting
this tick, rather than every visible peer being connected to unconditionally every tick the way
this diagram's predecessor always was:

```
Central (Mule)                              Peripheral (this device)
──────────────                              ─────────────────────────
connect()                        ─────────▶
read DEVICE_INFO                 ─────────▶
                                  ◀───────── DeviceInfo{relayCount, ...}

  relayCount > 0 → fetch the manifest first:
write CONTROL{requestRelayManifest} ──────▶
                                  ◀───────── notify DATA (chunk)
                                  ◀───────── notify DATA (chunk …)
                                  ◀───────── notify DATA (END_OF_STREAM_MARKER)
  concatenate chunks, decode → RelayManifestEntry[]

  Pull a race — once for this device's own (sinceLineNumber only),
  again per relevant RelayManifestEntry (+ originDeviceId/originRaceLabel):
write CONTROL{PullRequest} ───────────────▶
                                  ◀───────── notify DATA (chunk)
                                  ◀───────── notify DATA (chunk …)
                                  ◀───────── notify DATA (END_OF_STREAM_MARKER)
  concatenate chunks, decode → SyncRecord[]

write ACK{ackedOrigins, sinkConfirmedOrigins} ──▶
                                             markSynced() — tri-state sync colour updates
  (repeat the previous three steps for the next race to pull, if any)

disconnect()                     ─────────▶
```

Three things worth knowing before reading a trace against this: `js/mule-ble.js`'s own
`connectAndVerify`/`pullFromConnectedPhone` walk this exact same sequence as a client (this is
what "matching change there" in this section's own intro means in practice) — the web app has no
`shouldConnect` gate of its own to skip this with, since a Web Bluetooth connection is already
operator-initiated (a click on "Connect to Phone…"), never an automatic background loop the way
the phone-to-phone mesh's `MuleSyncEngine` is; a Mule that's relaying nothing (`relayCount == 0`,
true for every ordinary Time/Bibs phone) simply skips the whole manifest leg — the common case
is two round trips (`DEVICE_INFO` read, one race pull), not four; and on the phone-to-phone mesh
side specifically, most ticks now skip this entire diagram for a given peer — see "Advertised
identity" above.

## Later characteristics

Added after the relay pull above, each with its own KDoc in `MuleGattProfile.kt`:

| Characteristic | Direction | Carries |
|---|---|---|
| `PROGRESS` | central writes | One page-set of the race's progress logs (`ProgressPayload`: `pages` of per-author records, see `docs/progress-log.md`), chunked and terminated like `DATA` but sent as ordinary writes. Written by the web app or by another phone acting as a Mule, a page (about 20 records) at a time from the cursor the receiver reports in `DeviceInfo.progressVector`; can be addressed to one target device or tell it to adopt a race. |
| `ANNOUNCED_RACES` | central writes | A bare, unchunked JSON array of `AvailableRace`: a mule relaying what the web app announced over WiFi. One write is the whole payload. |
| `PEER_HELLO` | dialing peer writes | Peer sync's identity announcement (`PeerHello`), sent right after reading `DEVICE_INFO`. |
| `PEER_SINCE` | dialing peer reads | The peripheral's `PeerSince` reply: what it already holds from that peer. |
| `PEER_PULL_DATA` | peripheral notifies | Peer sync's mirror of `DATA`: a chunked `SyncRecord[]`, each chunk carrying its sequence number and the true total so gaps are detectable. |
| `PEER_PUSH_DATA` | dialing peer writes | The dialing side's own new records, same sequenced chunk framing. |
| `PEER_RESEND` | dialing peer writes | A `ResendRequest` listing missing pull-data chunks. |
| `PEER_PUSH_STATUS` | dialing peer reads | A `PeerPushStatus`: which push chunks the peripheral is missing, so the dialer can resend them. A peripheral cannot initiate a request, which is why this is polled rather than pushed. |

A peer's `SyncRecord`s keep `refLineNumber` (the row an edit echo or undo refers to): the receiver stores it and folds each origin's rows with it (`peersync/PeerRowFold.kt`), so an edited or undone entry is not counted twice. A phone on an older build sends it too but ignores it on receipt, so it sees edits as separate rows.

Peer sync is feedback only. One class, `peersync/PeerRecordExchange`, decides what is sent and what is done with it, for both ends of the link and every mode: each phone sends its own rows (plus rows already sent whose sync state changed since the partner last heard, so the partner shows the author's red/orange/green, plus rows it relays from a third phone) and the receiver merges them for display, read-only. It is not an upstream route: each phone syncs its own rows to a Mule, the web app or the server independently, and the web app de-duplicates and resolves ambiguities. One phone never acts on the other's entries; to change something the partner logged, the operator asks the author and the change reflects back. (An earlier build staged the partner's rows as a source of its own, `<author>~via~<holder>`; current builds delete any left over at startup.) The Count-only status cursors (`sinceCountStatus*`) are no longer sent or read, and older builds' values are ignored.

The `PEER_*` set belongs to `peersync/` (see its README) and is deliberately separate from the relay
characteristics so the web app's client, which speaks only the relay ones, is untouched by it.
`MULE_MODE_MARKER_SERVICE_UUID` is an advertisement-only marker, never a registered service.
