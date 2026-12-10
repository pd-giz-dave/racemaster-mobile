package mobile.racemaster.mule

import kotlinx.serialization.Serializable
import mobile.racemaster.settings.AppMode
import java.util.UUID

/** One other, genuinely different device this one is holding relayable data for — everything
 *  currently in its own `pulled_records` inbox, grouped by true origin (never this device's own
 *  race; a mule's own race is already covered by [DeviceInfo.raceLabel]/[DeviceInfo.lastLineNumber]
 *  directly). Lets a mule-to-mule chain form without a separate sync mechanism: a puller reading
 *  this list treats each entry exactly like a direct leaf pull's own [DeviceInfo] — same
 *  [MuleRepository.lastPulledLineNumber] delta comparison, same resume cursor, just requested via
 *  [PullRequest.originDeviceId] instead of implicitly. [originDeviceId]/[originDeviceName] are the
 *  data's true creator, never the device being connected to right now — that's what keeps origin
 *  identity intact across arbitrary hop depth (see [PeripheralSyncService]'s relay manifest doc).
 *
 *  Fetched as its own separate, chunked pull (see [PullRequest.requestRelayManifest] and
 *  [MulePullClient.pullRelayManifest]) rather than embedded in [DeviceInfo] — a Mule relaying
 *  data for more than a handful of devices could otherwise grow that single-read characteristic
 *  straight past the ATT protocol's own 512-byte attribute value cap, with no way to serve a
 *  larger value at all (unlike this list's own dedicated pull, which streams over the same
 *  chunked-notify DATA characteristic a records pull already uses, so it isn't bounded by that
 *  cap regardless of how many devices are being relayed). */
@Serializable
data class RelayManifestEntry(
    val originDeviceId: String,
    val originDeviceName: String,
    val originRaceLabel: String,
    val lastLineNumber: Long,
    // The progress-log cursor (see [DeviceInfo.progressVector]) this device last read from that origin
    // — what a sender addressing progress to the origin through this relay pages from, since it cannot
    // ask the origin itself. Null when this device never read it (a further hop, or after a restart):
    // the sender then falls back to what it last forwarded. "" means the origin was read and holds
    // nothing. Defaulted so an older peer's manifest still decodes.
    val progressVector: String? = null,
)

@Serializable
data class DeviceInfo(
    val deviceId: String,
    val raceLabel: String,
    // The highest permanent history line number (RaceEntity.nextLineNumber - 1) this device
    // currently holds for its active race — 0 if it holds none. A puller compares this
    // against whatever it's already pulled from this specific device (see
    // MuleRepository.lastPulledLineNumber) to decide whether there's a delta worth pulling,
    // and if so, requests only lines after that point (see PullRequest) — replaces the old
    // unsyncedCount-based "pull everything currently unsynced" model.
    val lastLineNumber: Long,
    val deviceName: String = "",
    // How many other, genuinely different origin devices this device is currently holding
    // relayable data for (its pulled-from-others inbox) — 0 for a device that's never pulled
    // from anyone (an ordinary Time/Bibs/CP phone, or a mule that hasn't relayed anything yet).
    // Just a count, not the manifest itself: see RelayManifestEntry's own doc for why the actual
    // list is fetched via its own separate pull instead of riding along in this single-read
    // characteristic. A puller only bothers with that extra round trip when this is > 0.
    val relayCount: Int = 0,
    // Bumped by PeripheralSyncService.observeRelayManifest() every time the underlying relay
    // manifest genuinely changes content (an origin added/removed, or an existing origin's own
    // lastLineNumber/deviceName advancing) — never on a no-op re-emission with identical
    // content. Lets a puller that already has a cached copy of the manifest (see
    // mule-ble.js's pullFromConnectedPhone) tell "nothing's changed" apart from "the count
    // happens to be the same but the actual membership swapped" (e.g. one origin fully synced
    // away at the same moment a different one started relaying through this device) —
    // relayCount alone can't distinguish those two cases, since it's just a size. Defaulted so
    // a puller running newer code than an old, already-installed peripheral still deserializes
    // its DeviceInfo fine and just falls back to relayCount-only comparison, same as before this
    // field existed.
    val relayManifestVersion: Int = 0,
    // How often (in ms) a puller should re-poll this device — see
    // MuleGattProfile.RECOMMENDED_POLL_INTERVAL_MS's own doc for why this is reported rather
    // than left for every puller to hardcode independently. Defaulted (rather than required) so
    // a puller running newer code than an old, already-installed peripheral still deserializes
    // its DeviceInfo fine and just falls back to this same default.
    val pollIntervalMs: Long = MuleGattProfile.RECOMMENDED_POLL_INTERVAL_MS,
    // The progress-log cursor this device holds for its OWN active race (see ProgressRepository and
    // docs/progress-log.md): `author.line` pairs, comma-separated, e.g. "a1b2c3d4.17,e5f6a7b8.3" —
    // "" if it holds none. A sender pages from exactly this, so a link that drops costs only the page
    // in flight. Capped at ProgressTuning.MAX_REPORTED_AUTHORS authors to keep DeviceInfo inside one
    // read. Defaulted so an old-build requester still decodes this fine.
    val progressVector: String = "",
    // Count Mode peer-sync's own cursor target — the highest lineNumber among this device's own
    // COUNT_SEEN/COUNT_EJECTED/COUNT_UNEJECTED rows only (see
    // CountModeRepository.lastCountStatusLineNumber's own doc), never [lastLineNumber]'s raw
    // race-wide count, which also advances on every routine Ping/Location/etc. line this feature
    // has no use for. 0 if this device isn't running Count Mode on its active race, or has none.
    // Defaulted so an old-build responder (pre-dating this field) still deserializes fine for a
    // puller running newer code — that puller just falls back to never seeing anything new from
    // it via the countStatusOnly path, same graceful-degradation precedent as pollIntervalMs.
    val lastCountStatusLineNumber: Long = 0,
    // This device's own currently-picked same-mode peer-sync partner (Part 1's "exactly one
    // mutually-agreed pair, everyone else excluded" model — see
    // mobile.racemaster.peersync.PeerSyncEngine.resolvePairingOutcome's own doc), 0 if none
    // picked yet. Lets any nearby peer learn this device's own pick via the same DeviceInfo read
    // it already performs for every other reason, with no dedicated characteristic or connect of
    // its own needed — piggybacking here rather than riding the scan-response advertisement,
    // whose 31-byte budget is already tight (see ADVERTISED_NAME_MAX_BYTES' own doc). Defaulted
    // so an old-build responder predating this field still deserializes fine for a newer
    // requester, which then just never resolves a confirmed pairing against it.
    val peerPickedShortDeviceId: Long = 0,
    // Fingerprint (announcedRacesFingerprint) of the race list this device currently holds from the web
    // app, "" if none. A peer about to hand it the announced races compares against its own and sends
    // only when they differ, so a restarted phone (empty here) is told again and one that is up to date
    // is not. Defaulted so an old-build peer reads as "" and is sent the list as before.
    val annKey: String = "",
)

/** Written to [MuleGattProfile.CONTROL_CHARACTERISTIC_UUID] to request either a delta stream of
 *  every line after [sinceLineNumber] (0 to request the device's entire history) — of the
 *  responding device's own race by default ([originDeviceId] null), or of a specific
 *  [RelayManifestEntry] it's relaying on behalf of another device ([originDeviceId] +
 *  [originRaceLabel] set, paired the same way [PulledRecordEntity]'s own sourceDeviceId +
 *  sourceRaceLabel always are — a deviceId alone isn't guaranteed unique to one race label
 *  over a device's lifetime) — or, when [requestRelayManifest] is true, the responding device's
 *  own current `List<RelayManifestEntry>` instead of any records at all ([sinceLineNumber]/
 *  [originDeviceId]/[originRaceLabel] are ignored for that request; see
 *  [MulePullClient.pullRelayManifest]/[PeripheralSyncService]'s own handling). Either way the
 *  response streams back over [MuleGattProfile.DATA_CHARACTERISTIC_UUID] the same
 *  chunked-notify way.
 *
 *  [requestKey] identifies this exact ask so a responder that's already answered it once (e.g.
 *  the same requester retrying after a dropped connection, or the same auto-sync tick asking
 *  again before its own cursor has advanced) can replay its cached response instead of
 *  redoing the DB query/encode — see PeripheralSyncService's request-response cache. Deliberately
 *  a *deterministic* function of who's asking for what (see MulePullClient/mule-ble.js's
 *  `computeRequestKey`), not a fresh random value per call — a random key would never collide
 *  with itself and so could never actually get deduped. Left null (rather than required) so an
 *  old-build requester talking to a new-build responder still decodes fine and simply gets no
 *  dedup benefit — same graceful-degradation precedent as [DeviceInfo.pollIntervalMs].
 *
 *  [isSink] mirrors [AckPayload.isSink] — the racemaster web app's own BLE client always sets
 *  it — but present here, on every single request, rather than only on an ack: the web app's
 *  own `pullFromConnectedPhone` writes one of these on every poll tick regardless of whether
 *  anything ends up being pulled (see its own doc — no shouldConnect-style skip-if-unchanged
 *  gate on that side), while it only ever sends an ack when it actually has new lines to
 *  report (an empty batch never reaches the wire — see `sendSinkAck`'s own doc). Without this
 *  field, a sink with nothing new to fetch for a while (a perfectly ordinary, healthy state)
 *  would never self-identify on the wire at all, leaving PeripheralSyncService with no way to
 *  attribute its CONTROL writes to it specifically until the next time it actually had
 *  something to ack — confirmed in the field as Mule Mode's "web app last seen" feedback
 *  staying stuck on "never" the entire time a phone had nothing new to push, even while the
 *  web app's own BT log showed it polling every few seconds. Left false (rather than required)
 *  so an old-build requester still decodes fine, simply without contributing to that
 *  feedback — the same graceful-degradation precedent as [requestKey] above; always false for
 *  an ordinary racemaster-mobile phone acting as Mule, exactly like [AckPayload.isSink]. */
@Serializable
data class PullRequest(
    val sinceLineNumber: Long,
    val originDeviceId: String? = null,
    val originRaceLabel: String? = null,
    val requestRelayManifest: Boolean = false,
    val requestKey: String? = null,
    val isSink: Boolean = false,
    // Caps how many records a single response carries, starting from sinceLineNumber — the
    // responder returns at most this many of its own earliest not-yet-sent lines, never a
    // scattered sample. A requester whose own backlog against this origin is large (first
    // contact, or a long gap since last contact) advances sinceLineNumber by the size of
    // whatever page just landed and asks again, rather than requesting its entire backlog in one
    // round trip — see PeerSyncEngine's own Count Mode sync path for why: a single BLE connection
    // surviving enough chunked notifications to deliver a large backlog in one shot is
    // unreliable in the field, confirmed via repeated NotConnectedException failures against a
    // real multi-phone session, while a small bounded page reliably completes. Null (the default)
    // means "no cap, send everything since sinceLineNumber" — every existing caller/responder
    // before this field existed, and still Bibs Mode's own peer-sync pull today.
    val maxRecords: Int? = null,
    // Scopes this request's response to CountModeRepository.countStatusEventsSince's own
    // filtered view (COUNT_SEEN/COUNT_EJECTED/COUNT_UNEJECTED only, current segment) instead of
    // computeRecordsPayload's general, unfiltered race history — see that function's own doc for
    // why: a Count Mode peer-sync pull has no use for the Ping/Location/etc. noise the general
    // path otherwise carries, and transferring it anyway wastes BLE chunk budget this protocol's
    // own field history already shows is scarce. Only ever set true for a same-race-own-history
    // request (originDeviceId null); ignored for a relay leg and for requestRelayManifest. False
    // (the default) is every other caller's existing behavior, unchanged — including Bibs Mode's
    // own peer-sync pull, which has no equivalent noise problem today.
    val countStatusOnly: Boolean = false,
)

/** One pull leg's worth of acked lines — [originDeviceId]/[originRaceLabel] null means this
 *  device's own race (mirrors [PullRequest]'s own null-means-own-race convention); non-null
 *  identifies one specific [RelayManifestEntry] leg. [lineNumbers] alone is enough to identify
 *  a line *within* that one origin — a bare `Long`, not a UUID, is only safe to use this way
 *  because it's always paired with the origin it came from, never flattened across origins into
 *  one list (two different origins' own line 5 are unrelated records — see AckPayload's own
 *  doc for why a flat list couldn't do this). */
@Serializable
data class AckedOrigin(
    val originDeviceId: String? = null,
    val originRaceLabel: String? = null,
    val lineNumbers: List<Long>,
)

/** Written to [MuleGattProfile.ACK_CHARACTERISTIC_UUID] once a pulled stream is fully
 *  reassembled and durably stored, so the peripheral knows it's safe to mark those records
 *  synced. [deviceId] identifies the puller — lets the peripheral attribute each acked line
 *  to whichever device just took it (see PeripheralSyncService.markSynced). [deviceName] is
 *  the puller's own memorable name, carried alongside so the "synced to" feedback shown in
 *  Race History can display something more useful than a raw UUID.
 *
 *  [ackedOrigins]/[sinkConfirmedOrigins] are grouped by origin ([AckedOrigin]) rather than one
 *  flat list of identifiers, because a single ack legitimately spans more than one origin device
 *  at once — this device's own race plus zero or more relayed origins pulled in the same
 *  round trip (see MulePullClient.pull) — and a bare line number is only unambiguous *within*
 *  one origin's own sequence (two different phones' own line 5 are unrelated records). Grouping
 *  also lets PeripheralSyncService.markSynced route each group straight at the one table it
 *  actually belongs to (this device's own `history_lines` for a null origin, or `pulled_records`
 *  scoped to that exact `sourceDeviceId`/`sourceRaceLabel` otherwise) instead of trying both
 *  tables blindly the way a flat, un-scoped identifier used to require.
 *
 *  [isSink] and [sinkConfirmedOrigins] are what turn a plain "somebody took a copy" ack
 *  into "this data has genuinely reached a sink" — a real destination (the racemaster server,
 *  or a Bluetooth device that identifies as one, e.g. the racemaster web app's own BLE client),
 *  as opposed to just another relay mule. [isSink] is the acker's own identity: true only for
 *  a genuine sink, always false for an ordinary racemaster-mobile phone acting as Mule.
 *  [ackedOrigins] alone (isSink false) means "relayed to a mule, not yet sink-confirmed" — the
 *  new intermediate (orange) state; [ackedOrigins] with isSink true means those lines are fully
 *  confirmed (green) right now. [sinkConfirmedOrigins] is the separate back-channel that
 *  lets that confirmation climb back through however many mule hops separate a sink from the
 *  device that originally recorded a line: a mule piggybacks every line it has separately
 *  learned is sink-confirmed (via its own successful server push, or a downstream device's own
 *  ack) onto its next routine ack to whoever it pulls from — see PeripheralSyncService.markSynced
 *  and MuleRepository.pullFrom for the two ends of this. Both new fields default so an ack from
 *  an unmodified older build still decodes fine (every `Json` instance in this codebase already
 *  sets `ignoreUnknownKeys = true`), just without ever reaching the new green state via that
 *  path. */
@Serializable
data class AckPayload(
    val deviceId: String,
    val ackedOrigins: List<AckedOrigin>,
    val deviceName: String = "",
    val isSink: Boolean = false,
    val sinkConfirmedOrigins: List<AckedOrigin> = emptyList(),
)

/** One decoded chunk of a [MuleGattProfile.PEER_PULL_DATA_CHARACTERISTIC_UUID]/
 *  [MuleGattProfile.PEER_PUSH_DATA_CHARACTERISTIC_UUID] stream — see
 *  [MuleGattProfile.decodePeerChunk]. Not [Serializable] — this is the raw binary framing wrapper
 *  *around* a slice of a JSON payload, never itself encoded as JSON. Plain `data class` over a
 *  `ByteArray` field follows the same precedent [PeripheralSyncService]'s own `PendingWrite`
 *  already sets in this codebase — equals/hashCode on [payload] are never relied on anywhere this
 *  travels. */
data class PeerChunk(val seq: Int, val totalChunks: Int, val payload: ByteArray)

/** Written to [MuleGattProfile.PEER_HELLO_CHARACTERISTIC_UUID] by the dialing side of a Mule Mode
 *  peer-sync connection (see [mobile.racemaster.peersync.PeerSyncEngine]'s own doc for the
 *  central/peripheral role negotiation this belongs to), right after reading the peripheral's own
 *  [DeviceInfo]. No `groupKey`/mode field: both sides already independently confirmed they're in
 *  the same convergence group before the dialing side ever selected this peer to connect to (see
 *  [mobile.racemaster.peersync.PeerGroupDetector]), so the peripheral's own already-known
 *  serving race/mode and the dialer's own already-known one are enough — nothing about the group
 *  needs to travel again. [deviceId] is all the peripheral needs to look up what it's already
 *  merged from this exact device (the same
 *  [mobile.racemaster.peersync.PeerSyncRepository.lastMergedLineNumber]/
 *  `lastMergedCountStatusLineNumber` calls the dialing side itself already makes for the
 *  mirror-image direction) and reply with [PeerSince]. [sinceLineNumber]/[sinceCountStatusLineNumber]
 *  are the dialing side's own already-merged cursor against *this* peripheral's deviceId — the
 *  mirror image of what [PeerSince] carries back — since the peripheral has no other way to know
 *  where to resume the dialing side's own pull-direction stream from; which of the two the
 *  peripheral actually uses is decided locally by its own currently-serving mode, the same way
 *  [PullRequest.countStatusOnly] already is for an ordinary Mule pull. */
@Serializable
data class PeerHello(
    val deviceId: String,
    val deviceName: String = "",
    val sinceLineNumber: Long = 0,
    val sinceCountStatusLineNumber: Long = 0,
    // This device's own cursor for every OTHER origin it's ever relayed/merged (never the
    // peripheral's own [deviceId] — [sinceLineNumber]/[sinceCountStatusLineNumber] above already
    // cover that one), keyed by that origin's own deviceId — lets the peripheral's own push-side
    // relay records it merged from a THIRD device straight into this device's push payload, not
    // just its own directly-authored ones. See PeerSyncRepository's own doc on why same-mode
    // peer-sync's push used to only ever carry a device's own local actions, never what it had
    // separately learned from a previous partner — confirmed live as a real gap once pairs
    // started rotating (two phones' own "seen/ejected" lists staying out of sync after a
    // three-way pairing handshoff). Defaulted empty so an old build's own un-annotated hello
    // still decodes fine (and simply never receives any relayed records, same as before this
    // field existed).
    val sinceByOrigin: Map<String, Long> = emptyMap(),
    val sinceCountStatusByOrigin: Map<String, Long> = emptyMap(),
    // The latest SyncRecord.syncedAtMillis this device already holds for any row that originated
    // on the peripheral ([PeerSyncRepository.maxSyncedAtMillis]) — 0 if it holds none. The cursor
    // above only ever says which *lines* this device has, and a row is merged once, at whatever
    // sync state it was in then; a line that reaches the server afterwards would otherwise stay
    // "unsynced" on this device forever (confirmed live: bib 801's un-eject was green on its
    // author but orange on its pair, indefinitely). The peripheral also returns any of its own
    // count-status rows confirmed synced after this, whatever their line number — see
    // [countStatusEventsFrom]. Defaulted 0 so an older build's hello still decodes (and, being 0,
    // just gets every confirmed row once).
    val syncedSinceMillis: Long = 0,
)

/** The peripheral's reply to a [PeerHello], read from [MuleGattProfile.PEER_SINCE_CHARACTERISTIC_UUID]
 *  right after writing it — the cursor the dialing side should push its own new records from.
 *  Mirrors [DeviceInfo.lastLineNumber]/[DeviceInfo.lastCountStatusLineNumber]'s own
 *  general-vs-Count-Mode split, just in the opposite (inbound-to-the-peripheral) direction; which
 *  one the dialing side's own push actually uses is decided the same way
 *  [PullRequest.countStatusOnly] already is, by the shared mode both sides are already known to be
 *  running. */
@Serializable
data class PeerSince(
    val sinceLineNumber: Long,
    val sinceCountStatusLineNumber: Long = 0,
    // The peripheral's own per-origin cursors — see [PeerHello.sinceByOrigin]'s own doc for what
    // this unlocks, just in the opposite (peripheral-knows-about-a-third-device) direction: lets
    // the dialing side's own push include records it relayed/merged from a third device the
    // peripheral hasn't directly talked to yet, not just its own directly-authored ones.
    val sinceByOrigin: Map<String, Long> = emptyMap(),
    val sinceCountStatusByOrigin: Map<String, Long> = emptyMap(),
    // [PeerHello.syncedSinceMillis]'s mirror image: the latest syncedAtMillis the peripheral holds
    // for any row that originated on the dialing side, so the dialing side's own push can include
    // its rows confirmed synced since, not only its newly-recorded ones.
    val syncedSinceMillis: Long = 0,
)

/** Written to [MuleGattProfile.PEER_RESEND_CHARACTERISTIC_UUID] by the dialing side once
 *  [MuleGattProfile.PEER_PULL_DATA_CHARACTERISTIC_UUID]'s own reliable completion signal has
 *  revealed its true chunk count and [MuleGattProfile.missingPeerChunkSeqs] found a gap against
 *  what actually arrived — replacing [MuleGattProfile.ACK_CHARACTERISTIC_UUID]'s
 *  whole-page-redo-on-any-gap behavior (which this feature never uses at all) with a request for
 *  exactly what's missing. See [PeerPushStatus] for the opposite-direction half of this same
 *  mechanism, which a peripheral can't request this way (see
 *  [MuleGattProfile.PEER_RESEND_CHARACTERISTIC_UUID]'s own doc for why). */
@Serializable
data class ResendRequest(val missingSeqs: List<Int>)

/** Read from [MuleGattProfile.PEER_PUSH_STATUS_CHARACTERISTIC_UUID] — the peripheral's own gap
 *  report against the most recent [MuleGattProfile.PEER_PUSH_DATA_CHARACTERISTIC_UUID] stream it
 *  reassembled from this specific central, computed the same [MuleGattProfile.missingPeerChunkSeqs]
 *  way [ResendRequest] is. Empty [missingSeqs] means the peripheral has everything; the dialing
 *  side polls this once, right after its own push stream's reliable final chunk completes, and
 *  resends exactly what's named if anything is. */
@Serializable
data class PeerPushStatus(val missingSeqs: List<Int> = emptyList())

/**
 * One transferable record — Time Mode splits and Bibs Mode entries both flatten into this
 * same shape. Lands in the racemaster server's own `mobile` array (kept distinct from its
 * existing `finishers` array, not merged into it), deduped by `lineNumber` there — the
 * server's own per-device file already makes that field unambiguous (see this class's own
 * doc on why no `deviceName` rides along either).
 *
 * `bibNumber` and `splitTime` are both plain, real-valued nullable fields now — an `Int` bib
 * number, and elapsed seconds since race start as a raw `Int` (formatted to `HH:MM:SS` only at
 * display time, never on the wire — see `formatElapsedSplitTime`'s own doc). Neither carries any
 * discriminator meaning any more: which family (Time/Bibs/CP) a record belongs to is the
 * enclosing `HistoryAction.MODE_START` marker's own job (its `note` explicitly states the mode —
 * see [toSyncRecord] and `AppMode.wireName()`), not something inferred from these fields being
 * null. `bibNumber` is simply null whenever a row genuinely has none (Clock, Stop, Reset, ...,
 * and every Time record) and `splitTime` is simply null for every non-Time record and for
 * MODE_START itself (regardless of mode) — no more `"n/a"` sentinel needed on either.
 *
 * Deliberately carries no `deviceName`: every place this travels (a BLE pull stream, a
 * `PulledRecordEntity` row, a server push/status entry) is already scoped to one originating
 * device — via `DeviceInfo.deviceName` on the wire, `PulledRecordEntity.deviceName` locally,
 * or the enclosing `deviceName` key server-side — so repeating it on every line would be pure
 * redundancy, not information.
 *
 * Deliberately carries no `location` either, even though `RaceEntity.location` is otherwise
 * constant for a whole race — unlike `deviceName`, there's no separate per-race metadata channel
 * in this wire protocol to send it through once, so it used to be repeated on every single
 * record instead. It now travels only on `HistoryAction.LOCATION` marker rows, in their own
 * `note` field — a consumer reconstructs "what location was record X recorded at" by walking a
 * device's history in lineNumber order and tracking the most recent such marker's `note`.
 */
@Serializable
data class SyncRecord(
    val action: String,
    val bibNumber: Int?,
    val splitTime: Int?,
    val splitNumber: Int?,
    // Permanent, ascending history position — see RaceEntity.nextLineNumber. What delta-sync
    // (both the BLE pull protocol and the server's mobile-sync endpoint) keys off.
    val lineNumber: Long,
    // Non-null for an edit-echo/undo-marker row — points at the original ROOT row's
    // lineNumber (see HistoryLineEntity's own refLineNumber doc). Carried over BLE/HTTP purely
    // for downstream (e.g. the racemaster web app) replay purposes — nothing in this repo
    // needs to interpret it once it's synced.
    val refLineNumber: Long? = null,
    val note: String?,
    val timestampMillis: Long,
    // Same-mode peer-sync relay only (see PeerSyncRepository's own doc) — null everywhere else
    // this type travels (ordinary relay-to-server pulls, HTTP sync, a direct peer's own
    // directly-authored records). Null means "whichever device is transmitting this record
    // authored it directly" — the ordinary case, and what every record meant before these two
    // fields existed, so an old build's own un-annotated records still merge exactly as they
    // always have. Non-null only when a peer is relaying something it merged from a DIFFERENT
    // device, naming that device's real identity instead of the relaying device's own.
    val originDeviceId: String? = null,
    val originDeviceName: String? = null,
    // Same-mode peer-sync relay only, same as originDeviceId/originDeviceName above — mirrors
    // HistoryLineEntity.syncedAtMillis's own meaning ("confirmed at a sink," see that field's own
    // doc), carried straight through so a peer's own confirmed-synced row shows the same
    // red->orange->green colour on every phone that's merged it, not just the device that
    // actually wrote it (see CountModeViewModel.recomputeOutstanding's own doc for the bug this
    // closes: a peer-sourced Ejected/Seen row had no sync information of its own at all, so it
    // always rendered as if never synced regardless of the origin device's real state). Null and
    // additive, same backward-compat reasoning as the two fields above — an old peer simply never
    // sends it, and this device's own directly-authored records never set it either (nothing
    // reads syncedAtMillis off a record this device itself produced; only a relayed one).
    val syncedAtMillis: Long? = null,
)

/** One runner of a race, as folded from the race's progress logs (see
 *  [mobile.racemaster.progress.foldView]) — what every reader on the phone (bib validation, Count
 *  and Close Mode, the Races page) sees; never on the wire itself, where the logs travel as
 *  [mobile.racemaster.progress.ProgressPage]s. Every runner registered in the web app gets an entry
 *  regardless of mobile activity, so this doubles as bib allocation data (this repo's own TODO.md:
 *  "pull a race name, its courses and bib allocations from the server, or a mule") as well as live
 *  progress. The course (and timing method) belong to the race label, not the runner, so they live
 *  in the stored header ([mobile.racemaster.progress.StoredProgress.course]). */
@Serializable
data class ProgressEntry(
    val bibNumber: Int = 0,
    val name: String = "",
    val category: String = "",
    val startTime: String = "",
    val finishTime: String = "",
    val cpTimes: Map<String, String> = emptyMap(),
    // Pairing a bib to a physical race beacon happens at registration in the racemaster web-app,
    // not on the phone (see docs/beacon-detection-plan.md's TODO.md point 3) — this is that
    // mapping's own wire field, piggybacked onto the existing bib/name propagation this app
    // already has rather than a new sync mechanism. Matches DxCp27Protocol.raceDeviceName's own
    // "Beacon Number" (0-999, the same value an operator enters on Beacons > Program when
    // programming a beacon) — null for a bib with no beacon assigned, or a payload from before
    // this field existed.
    val beaconNumber: Int? = null,
    // Close/Count Mode's own results, computed server-side (~racemaster's own
    // mobile-files-progress.js buildProgressRows()) from a selected device's CLOSE/COUNT_SEEN
    // rows, matched to this entry by [beaconNumber] rather than bib (a close/count can happen
    // before a beacon's bib pairing is known — see HistoryAction.CLOSE/COUNT_SEEN's own doc on
    // the mobile side). null for a bib never closed/counted, or a payload from before these
    // fields existed — but per ~racemaster's own existing wire convention for "absent" on this
    // specific entry (mobile-files-progress.js's own beaconNumber-0-sentinel precedent),
    // [beaconClosedAt]/[beaconCountedAt] actually arrive as "" rather than JSON null when
    // absent; treat blank the same as null when reading them (isNullOrBlank(), same idiom
    // PeripheralSyncService.handleProgressPayload already uses for an optional device name) —
    // don't assume a non-blank check alone is enough. [beaconClosedAt]/[beaconCountedAt] are
    // the phone's own "yyyy/MM/dd HH:mm:ss" timestamp string, same convention
    // [startTime]/[finishTime] already use — not re-parsed into a Long here, since nothing on
    // this side needs to do arithmetic on them (yet).
    val beaconClosedAt: String? = null,
    val beaconBatteryPercent: Int? = null,
    val beaconCountedAt: String? = null,
)

/** What travels between devices for progress (docs/progress-log.md): one or more [pages] of the
 *  per-author progress logs, plus the adoption fields. The same envelope is written over BLE
 *  ([MuleGattProfile.PROGRESS_CHARACTERISTIC_UUID]), POSTed to the local WiFi server, and held in the
 *  targeted-relay inbox. [pages] may be empty: with [targetRaceLabel] set that is the adoption signal
 *  alone, sent when the web app holds nothing yet for the target race. */
@Serializable
data class ProgressPayload(
    val pages: List<mobile.racemaster.progress.ProgressPage> = emptyList(),
    // The sender has more pages for this receiver beyond this envelope. Informational: a receiver
    // reports its vector after every page, and the sender pages from that.
    val more: Boolean = false,
    // Phase 3 (BT-mule-only adoption): null means "this device's own active race" — every
    // existing delivery path (own-race progress, raceLabel-gated — see
    // MulePullClient.shouldDeliverProgress) leaves this unset and is completely unaffected. Set,
    // it addresses this payload at one specific device by [mobile.racemaster.settings.SettingsRepository.getOrCreateDeviceId],
    // bypassing the raceLabel gate entirely: a receiver whose own deviceId doesn't match caches
    // it in its targeted-relay inbox to forward on rather than adopting it (see
    // PeripheralSyncService.handleProgressPayload); a receiver whose own deviceId DOES match
    // treats it as the "adopt this race" signal instead (see [targetRaceLabel] and
    // RaceRepository.adoptRaceIdentity), even if it arrived via one or more mule hops rather than
    // a direct write from the racemaster web app. Rides on every page of a delivery.
    val targetDeviceId: String? = null,
    // The true server-side race label this payload belongs to — only ever set alongside
    // [targetDeviceId], and only meaningful to the device whose own deviceId matches it (the
    // adoption case above); an intermediate mule forwarding this on to someone else never reads
    // it, just relays the whole payload verbatim.
    val targetRaceLabel: String? = null,
    // The target's own current (pre-adoption) race label and device name, as the server knows it
    // — set by the racemaster web app on a relay-forwarded adoption so a logged-in mule can write
    // the server's adoption marker on the web app's behalf (see
    // PeripheralSyncService.handleProgressPayload); null on every other payload.
    val fromRaceLabel: String? = null,
    val targetDeviceName: String? = null,
)
