package mobile.racemaster.mule

import mobile.racemaster.ble.BleTuning
import mobile.racemaster.serversync.AvailableRace
import mobile.racemaster.settings.AppMode
import java.util.UUID

/**
 * GATT profile shared by both sides of a Mule pull: every device (Time, Bibs, and Mule
 * itself) runs a [PeripheralSyncService] advertising this service, and Mule's
 * [MulePullClient] scans/connects for it.
 *
 * Wire shape for the actual record payload is a UTF-8 JSON array of [SyncRecord],
 * transferred over [DATA_CHARACTERISTIC_UUID] as a sequence of notifications terminated by
 * a single [END_OF_STREAM_MARKER] byte, since a BLE notification's payload is capped by the
 * negotiated MTU and this keeps reassembly on the central side trivial (concatenate until
 * the marker, then decode). The central requests [BleTuning.REQUESTED_MTU] after connecting; the
 * peripheral tracks whatever MTU actually gets negotiated (Android never guarantees the
 * requested value) and sizes each device's chunks to fit it — see
 * [MulePullClient.pull] and [PeripheralSyncService]'s `onMtuChanged`. [FALLBACK_CHUNK_SIZE_BYTES]
 * is what a device gets streamed at if no MTU negotiation happened at all: the guaranteed-safe
 * value for the un-negotiated default ATT MTU of 23 bytes (23 − 3 bytes of ATT header).
 */
object MuleGattProfile {
    val SERVICE_UUID: UUID = UUID.fromString("6d6f6269-6c65-2e72-6163-656d61737465")

    /** Read-only: JSON-encoded [DeviceInfo] describing this device and what it's holding. */
    val DEVICE_INFO_CHARACTERISTIC_UUID: UUID = UUID.fromString("6d6f6269-6c65-2e72-6163-000000000001")

    /** Write: the central writes a JSON-encoded [PullRequest] here to request a record stream. */
    val CONTROL_CHARACTERISTIC_UUID: UUID = UUID.fromString("6d6f6269-6c65-2e72-6163-000000000002")

    /** Notify: chunked JSON array of [SyncRecord], see class doc above. */
    val DATA_CHARACTERISTIC_UUID: UUID = UUID.fromString("6d6f6269-6c65-2e72-6163-000000000003")

    /** Write: the central writes a JSON-encoded [AckPayload] back here once the stream is
     *  fully reassembled, so the peripheral knows it's safe to mark those records synced. */
    val ACK_CHARACTERISTIC_UUID: UUID = UUID.fromString("6d6f6269-6c65-2e72-6163-000000000004")

    /** Write: the racemaster web app (never an ordinary phone-to-phone Mule pull — Web Bluetooth
     *  can only ever be a GATT central, so it can't be asked-from the way this device's own
     *  server-facing HTTP fetch can; see [mobile.racemaster.serversync.MuleSyncClient.getProgressPages]
     *  for that transport's own twin of this one) delivers a chunked, JSON-encoded
     *  [ProgressPayload] here — one small page of the race-wide progress log (bibs, names, times;
     *  docs/progress-log.md), which the sender pages from the vector this device reports in
     *  [DeviceInfo.progressVector]. Another phone acting as a Mule delivers here the same way. Framed exactly like
     *  [DATA_CHARACTERISTIC_UUID]'s own notify stream (raw bytes concatenated until a single
     *  [END_OF_STREAM_MARKER] byte), just carried as ordinary characteristic writes instead of
     *  notifications, since this device is always the peripheral here too — see
     *  [PeripheralSyncService]'s own reassembly of this characteristic's writes. */
    val PROGRESS_CHARACTERISTIC_UUID: UUID = UUID.fromString("6d6f6269-6c65-2e72-6163-000000000005")

    /** Write: the Mule Mode peer-sync feature's own bidirectional exchange (see
     *  [PeerSyncEngine][mobile.racemaster.peersync.PeerSyncEngine]'s own doc for the
     *  central/peripheral role negotiation this belongs to) — the dialing side's small identity
     *  announcement, [PeerHello], written right after it's read the peripheral's own
     *  [DEVICE_INFO_CHARACTERISTIC_UUID]. Deliberately separate from
     *  [CONTROL_CHARACTERISTIC_UUID]/[PullRequest], which exist for the unrelated, unmodified
     *  Mule-relay pull this device may also be the peripheral for at the same time — nothing
     *  here touches that protocol or its wire format. */
    val PEER_HELLO_CHARACTERISTIC_UUID: UUID = UUID.fromString("6d6f6269-6c65-2e72-6163-000000000006")

    /** Read: the peripheral's own computed [PeerSince] reply to whichever device's
     *  [PEER_HELLO_CHARACTERISTIC_UUID] it most recently received — see that class's own doc. */
    val PEER_SINCE_CHARACTERISTIC_UUID: UUID = UUID.fromString("6d6f6269-6c65-2e72-6163-000000000007")

    /** Notify: peer-sync's own mirror of [DATA_CHARACTERISTIC_UUID] — a chunked JSON array of
     *  [SyncRecord], framed with [encodePeerChunk]'s own sequence-numbered header instead of
     *  [DATA_CHARACTERISTIC_UUID]'s plain [END_OF_STREAM_MARKER] convention. Every chunk (not just
     *  the last) carries the stream's true `totalChunks` in its own header, so the central side
     *  learns it from the very first chunk to arrive rather than needing a special reliable final
     *  chunk — see [PEER_RESEND_CHARACTERISTIC_UUID]'s own doc for how a gap against that is then
     *  detected and resent. Plain fire-and-forget notifications throughout (`confirm = false`),
     *  same delivery guarantee [DATA_CHARACTERISTIC_UUID] already has today — deliberately not a
     *  GATT indication: this codebase has never used one, and this feature's own
     *  gap-detect-and-resend mechanism already covers the dropped-chunk case an indication would
     *  otherwise exist for, without adding an unproven primitive on hardware already documented
     *  elsewhere in this file as sensitive to GATT timing. Kept as its own characteristic, not a
     *  reuse of [DATA_CHARACTERISTIC_UUID], so Mule relay's own wire format — and the racemaster
     *  web app's own BLE client, which only ever speaks that one — is entirely untouched by this
     *  feature. */
    val PEER_PULL_DATA_CHARACTERISTIC_UUID: UUID = UUID.fromString("6d6f6269-6c65-2e72-6163-000000000008")

    /** Write: the dialing side's own chunked push of its own new records to the peripheral — the
     *  other half of the bidirectional exchange [PEER_PULL_DATA_CHARACTERISTIC_UUID] only covers
     *  one direction of. Same sequence-numbered chunk framing; every chunk sent
     *  [com.juul.kable.WriteType.WithResponse] like every other write in this profile (not the
     *  per-chunk-fast/final-chunk-reliable split [PEER_PULL_DATA_CHARACTERISTIC_UUID]'s own notify
     *  stream uses) — this codebase has never used `WriteType.WithoutResponse`, and a gap in a
     *  WithResponse write would already surface to the dialing side as a thrown exception on the
     *  write call itself, so [PEER_PUSH_STATUS_CHARACTERISTIC_UUID]'s own gap check is a
     *  defensive backstop here rather than this direction's primary reliability mechanism. */
    val PEER_PUSH_DATA_CHARACTERISTIC_UUID: UUID = UUID.fromString("6d6f6269-6c65-2e72-6163-000000000009")

    /** Write, central only: the dialing side asks the peripheral to resend specific missing
     *  chunks of [PEER_PULL_DATA_CHARACTERISTIC_UUID] — see [ResendRequest]'s own doc. Written
     *  once the dialing side has settled its own buffered chunk set for a stream (see
     *  [PEER_PULL_DATA_CHARACTERISTIC_UUID]'s own doc — it knows the true `totalChunks` from the
     *  first chunk it received) and [missingPeerChunkSeqs] finds a gap against it. A GATT
     *  peripheral can't itself write to, or otherwise initiate anything toward, the central that
     *  connected to it (BLE's ATT layer is inherently one-directional for requests — see
     *  [PEER_PUSH_STATUS_CHARACTERISTIC_UUID]'s own doc for how the opposite-direction gap is
     *  instead detected, by the dialing side polling a read rather than the peripheral pushing a
     *  request of its own), so this characteristic only ever needs to carry requests in this one
     *  direction. */
    val PEER_RESEND_CHARACTERISTIC_UUID: UUID = UUID.fromString("6d6f6269-6c65-2e72-6163-00000000000a")

    /** Read: the peripheral's own computed [PeerPushStatus] for whichever central's
     *  [PEER_PUSH_DATA_CHARACTERISTIC_UUID] stream it most recently reassembled — the
     *  push-direction counterpart to [PEER_RESEND_CHARACTERISTIC_UUID]'s pull-direction request.
     *  Since a peripheral can never initiate a request toward the central that connected to it
     *  (see [PEER_RESEND_CHARACTERISTIC_UUID]'s own doc), the dialing side instead reads this
     *  right after its own push write loop finishes, to learn whether the peripheral is missing
     *  anything (which, per [PEER_PUSH_DATA_CHARACTERISTIC_UUID]'s own doc, should only ever
     *  happen if the connection itself dropped mid-stream, not from an ordinary WithResponse write
     *  silently losing data) and, if so, resend just those chunks itself. */
    val PEER_PUSH_STATUS_CHARACTERISTIC_UUID: UUID = UUID.fromString("6d6f6269-6c65-2e72-6163-00000000000b")

    /** Write: the central (a Mule relaying what its own WiFi-bridge connection told it — see
     *  [mobile.racemaster.localserver.AnnouncedRaceRepository]'s own doc) writes a bare,
     *  un-chunked JSON array of [AvailableRace] here on every connection it makes to a peer — a
     *  flat broadcast, not targeted at a specific device the way [PROGRESS_CHARACTERISTIC_UUID]'s
     *  own payload can be (see [ProgressPayload.targetDeviceId]). A handful of short strings
     *  (race labels/names/dates for, at most, a couple of courses) comfortably fits one write
     *  well under [MAX_SAFE_CHUNK_SIZE_BYTES], so — unlike [PROGRESS_CHARACTERISTIC_UUID] — this
     *  needs no [END_OF_STREAM_MARKER] chunk-termination framing at all; one write is the whole
     *  payload, the same single-shot shape [CONTROL_CHARACTERISTIC_UUID]/[ACK_CHARACTERISTIC_UUID]
     *  already use. */
    val ANNOUNCED_RACES_CHARACTERISTIC_UUID: UUID = UUID.fromString("6d6f6269-6c65-2e72-6163-00000000000c")

    /** Advertised (primary-packet) only — never registered as an actual GATT service, since an
     *  advertised service UUID is purely an advertisement-layer claim to begin with (the web
     *  app's own `connectAndVerify` in mule-ble.js already treats it that way, confirming via a
     *  real post-connect DeviceInfo read rather than trusting the advertisement alone).
     *  [PeripheralSyncService] includes this UUID in its
     *  primary advertisement only while Mule syncing is turned on for this device
     *  ([mobile.racemaster.settings.SettingsRepository.muleSyncEnabled] — independent of,
     *  and freely combinable with, whichever of Time/Bibs/CP/none this phone is itself
     *  recording), on top of the always-present [SERVICE_UUID] — so the racemaster web app's
     *  `requestDevice()` picker can filter to `services: [SERVICE_UUID,
     *  MULE_MODE_MARKER_SERVICE_UUID]` (both required) and see only phones currently muling,
     *  without a trial-and-error picker full of every nearby phone too.
     *
     *  This supersedes an earlier attempt at the same goal that encoded mode as a byte in the
     *  scan-response manufacturer data (still present — see [AdvertisedIdentity.mode] — kept as
     *  informational wire data, just no longer what filtering relies on) and had the web app
     *  filter on it via `requestDevice()`'s `manufacturerData`/`dataPrefix` option. Confirmed in
     *  the field (2026-08-27, against a Chromium-based browser on a remote Windows laptop) that
     *  the manufacturer-data filter matched nothing even though chrome://bluetooth-internals' raw
     *  advertisement view proved the phone's bytes were exactly correct; removing just that one
     *  filter field made the exact same phone appear immediately, isolating the browser's own
     *  filter-matching for that option (not this wire format) as the broken part on that specific
     *  deployment. The exact underlying reason wasn't chased further (`manufacturerData`
     *  filtering is generally a less mature/less exercised part of most Web Bluetooth
     *  implementations than plain service-UUID filtering, across platforms — nothing here should
     *  be read as a claim about *why* it failed on that machine specifically, only that it did).
     *  Service-UUID filtering is the one path confirmed reliable there, hence this approach
     *  instead.
     *
     *  A short-form (16-bit) UUID under the Bluetooth Base UUID, not a full custom 128-bit one
     *  like [SERVICE_UUID] — purely a byte-budget necessity, explained here for anyone who
     *  hasn't worked with BLE UUIDs before, since the string below *looks* just as 128-bit as
     *  every other UUID in this file:
     *
     *  The Bluetooth SIG (Special Interest Group) defined one official 128-bit UUID, the "Bluetooth Base UUID":
     *  `00000000-0000-1000-8000-00805F9B34FB`. A "16-bit UUID" is, by definition, this exact
     *  value with only its first 4 hex digits swapped out — so 16-bit UUID `0xFFF0` and the
     *  128-bit UUID `0000FFF0-0000-1000-8000-00805F9B34FB` are, byte for byte, the identical
     *  value; there is no separate "16-bit UUID" type in Kotlin's [UUID] class (or in the Web
     *  Bluetooth API on the other end) — you always write/read the full 128-bit string, and its
     *  "16-bit-ness" is a fact about *which value it happens to be*, not about how it's spelled
     *  in code. [SERVICE_UUID], by contrast, does NOT end in that fixed
     *  `-0000-1000-8000-00805F9B34FB` suffix — it's a genuinely random, one-off custom value —
     *  so it can never be treated as a short form.
     *
     *  That distinction matters here because BLE's own over-the-air advertisement format has two
     *  different ways to encode a service UUID: the full 16 raw bytes (+ 2 bytes of framing = 18
     *  bytes total), or — only for a value matching that Base UUID pattern — just its 2 changed
     *  bytes (+ 2 bytes of framing = 4 bytes total), since a receiver can always reconstruct the
     *  full 128 bits by re-inserting the same fixed suffix. The legacy primary advertisement
     *  packet this rides in is capped at 31 bytes total, and [SERVICE_UUID] alone already costs
     *  the full 18 of those (it can't be shortened, per above) — a second *custom* 128-bit UUID
     *  would cost another 18 bytes and blow the budget outright, whereas this short-form value
     *  costs only 4. Android's `BluetoothLeAdvertiser` recognizes the Base UUID pattern and
     *  performs this compaction on the wire automatically — this code only ever passes the full
     *  128-bit [UUID] object below; nothing here has to know or care that it'll be sent as 2
     *  bytes instead of 16. `0xFFF0` is picked from the tail of the 16-bit Bluetooth SIG UUID
     *  space, the same "reserved for local/test use, least likely to ever collide with a real
     *  adopted profile" reasoning [ADVERTISING_MANUFACTURER_ID]'s own doc
     *  already applies to its own arbitrary value — there is no SIG-guaranteed private range the
     *  way there is for 16-bit company identifiers, so this remains a small, accepted residual
     *  risk rather than a guarantee. */
    val MULE_MODE_MARKER_SERVICE_UUID: UUID = UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb")

    const val FALLBACK_CHUNK_SIZE_BYTES = 20

    // The un-negotiated ATT MTU every BLE link starts at.
    const val DEFAULT_ATT_MTU = 23

    // Android's BluetoothGattServer enforces a hard max GATT attribute value length of 512
    // bytes (GATT_MAX_ATTR_LEN) — notifyCharacteristicChanged throws IllegalArgumentException
    // for anything longer, uncaught-crashing the whole app in the field (confirmed via a real
    // device crash log). The requested/negotiated MTU is not a reliable upper bound on its
    // own: Android doesn't guarantee it matches what was requested, and some stacks negotiate
    // larger than BleTuning.REQUESTED_MTU. Chunk size must always be capped to this regardless of what
    // onMtuChanged reports.
    const val MAX_SAFE_CHUNK_SIZE_BYTES = 509
    const val END_OF_STREAM_MARKER: Byte = 0

    // 2-byte seq + 2-byte totalChunks header prefixing every PEER_PULL_DATA_CHARACTERISTIC_UUID/
    // PEER_PUSH_DATA_CHARACTERISTIC_UUID chunk — see those characteristics' own doc for why:
    // ack-less delivery (no per-chunk confirmation) means a chunk can simply go missing, and this
    // is what lets a receiver tell exactly which seq(s) without needing them to arrive in order.
    // Unsigned 16-bit each (via `.toInt() and 0xffff` on decode) — a same-tick peer-sync page is
    // already bounded small (PeerSyncEngine's own PEER_SYNC_PAGE_SIZE), so 65535 chunks is a
    // generous ceiling, not a real constraint.
    const val PEER_CHUNK_HEADER_BYTES = 4

    fun encodePeerChunk(seq: Int, totalChunks: Int, payload: ByteArray): ByteArray {
        val buffer = java.nio.ByteBuffer.allocate(PEER_CHUNK_HEADER_BYTES + payload.size)
        buffer.putShort(seq.toShort())
        buffer.putShort(totalChunks.toShort())
        buffer.put(payload)
        return buffer.array()
    }

    /** Inverse of [encodePeerChunk] — null for anything shorter than the fixed header, same
     *  defensive posture as [decodeAdvertisedIdentity]. */
    fun decodePeerChunk(bytes: ByteArray): PeerChunk? {
        if (bytes.size < PEER_CHUNK_HEADER_BYTES) return null
        val buffer = java.nio.ByteBuffer.wrap(bytes)
        val seq = buffer.short.toInt() and 0xffff
        val totalChunks = buffer.short.toInt() and 0xffff
        return PeerChunk(seq, totalChunks, bytes.copyOfRange(PEER_CHUNK_HEADER_BYTES, bytes.size))
    }

    /** Every chunk index in `0 until totalChunks` not present in [receivedSeqs] — what a receiver
     *  of [PEER_PULL_DATA_CHARACTERISTIC_UUID]/[PEER_PUSH_DATA_CHARACTERISTIC_UUID] diffs its own
     *  buffered seqs against once it considers a stream settled (every chunk already carries the
     *  true [totalChunks] — see those characteristics' own doc), to build the [ResendRequest]/
     *  [PeerPushStatus] it reports back if the result isn't empty. */
    fun missingPeerChunkSeqs(totalChunks: Int, receivedSeqs: Set<Int>): List<Int> =
        (0 until totalChunks).filterNot { it in receivedSeqs }

    // Single source of truth for how often anything pulling from a device on this protocol
    // should re-poll it — this device's own [MuleSyncEngine] auto-sync loop uses it directly,
    // and it's also reported to every puller via [DeviceInfo.pollIntervalMs] so a puller (e.g.
    // the racemaster web app acting as a Mule) never has to hardcode/guess a cadence of its
    // own that could drift out of step with this one.
    //
    // Deliberately NOT the basis for MulePullClient's own BleTuning.NATIVE_CONNECT_TIMEOUT/MuleTuning.PULL_TIMEOUT (they
    // used to scale off this 1:1) — a low poll interval is safe to tune on its own for latency
    // (N-hop sink-confirmation propagation is roughly hops × this value), but a real BLE
    // connect/pull handshake has its own, unrelated, hardware-bound timing floor. Coupling them
    // meant lowering this to shave latency also shrank how long a single pull is allowed to
    // take, which risked spurious failures on exactly the budget/older chipsets this codebase
    // already has extensive field notes about struggling with connection setup — see those
    // constants' own doc.
    const val RECOMMENDED_POLL_INTERVAL_MS = 5_000L

    // Manufacturer-data company ID used to carry AdvertisedIdentity in the scan-response packet
    // (see PeripheralSyncService.startAdvertising / MulePullClient.decodeAdvertisedIdentity).
    // 0xFFFF is the Bluetooth SIG's own reserved "for testing" ID — this app has no registered
    // Company ID of its own (a real one costs real money and months of lead time for what's
    // purely an optimization hint, never a value anything depends on for correctness).
    // ADVERTISING_MAGIC is a defense-in-depth disambiguator in case some other nearby BLE
    // peripheral also happens to reuse 0xFFFF for its own unrelated purpose.
    const val ADVERTISING_MANUFACTURER_ID = 0xFFFF
    val ADVERTISING_MAGIC = byteArrayOf(0x52, 0x4d) // "RM"
    // Bumped 1 -> 2 for the addition of the mode byte, then 2 -> 3 for shortDeviceId (see
    // AdvertisedIdentity's own doc), then 3 -> 4 for groupRaceId/locationCode (see their own
    // doc), then 4 -> 5 for pickHint (see its own doc — replaces a GATT connect with a broadcast
    // for the pairing-discovery phase) — each an intentional, deliberate break:
    // decodeAdvertisedIdentity already treats any version it doesn't recognize as "no usable
    // payload" (see its own doc). Earlier bumps cared about this because a mixed-build rollout
    // was a real possibility; the fleet this field target now never mixes builds (every phone in
    // the field always runs the same build — see the peer-sync plan this version bump belongs
    // to), so this is simply a plain format change, not a compatibility mechanism being exercised.
    const val ADVERTISING_FORMAT_VERSION: Byte = 5

    // Explicit wire values for AppMode — deliberately NOT AppMode.ordinal, which would silently
    // change meaning (or collide) if the enum's declaration order or membership ever changes for
    // reasons that have nothing to do with this wire format, the same reasoning
    // ADVERTISING_FORMAT_VERSION's own doc already applies to the payload as a whole. 0 is
    // reserved for "no mode chosen yet" (a freshly installed phone before its first
    // ModePickerScreen pick) — decodeMode treats that, and anything else it doesn't recognize
    // (e.g. a future mode from a newer build), identically: null, never a thrown/misread value.
    private const val MODE_WIRE_TIME: Byte = 1
    private const val MODE_WIRE_BIBS: Byte = 2

    // 3 was MODE_WIRE_MULE, back when Mule was a 4th value of the AppMode enum this byte
    // encodes — retired, not reassigned, now that Mule syncing is its own independent flag (see
    // SettingsRepository.muleSyncEnabled) rather than a recording mode. decodeMode's `else`
    // branch already treats it — like any other unrecognized byte — as null, so an old build
    // still advertising a 3 here degrades gracefully rather than being misread as some other
    // mode.
    //
    // 4 was MODE_WIRE_CP, back when CP was a 3rd value of the AppMode enum this byte encodes —
    // likewise retired, not reassigned, once CP Mode itself was removed (TODO.md: "A
    // rationalisation"). Same graceful degradation: a not-yet-updated phone still advertising a
    // 4 here is simply read as "mode unknown" by an updated one, nothing crashes or misreads it
    // as Time/Bibs.
    //
    // 5/6 were MODE_WIRE_COUNT/MODE_WIRE_CLOSE, back when Count/Close were their own AppMode
    // values — likewise retired, not reassigned, once they amalgamated into Bibs (TODO.md:
    // "amalgamate Bibs, Count and Close modes" — see AppMode's own doc). Same graceful
    // degradation again: a not-yet-updated phone still advertising a 5/6 here is read as "mode
    // unknown," and an updated phone now at Pen/Close advertises MODE_WIRE_BIBS instead, with
    // location (not this byte) telling peers apart — see PeerGroupDetector/PeerSyncRepository's
    // own doc for why that's enough.

    private fun encodeMode(mode: AppMode?): Byte = when (mode) {
        AppMode.TIME -> MODE_WIRE_TIME
        AppMode.BIBS -> MODE_WIRE_BIBS
        null -> 0
    }

    private fun decodeMode(wire: Byte): AppMode? = when (wire) {
        MODE_WIRE_TIME -> AppMode.TIME
        MODE_WIRE_BIBS -> AppMode.BIBS
        else -> null
    }

    // Fixed size of the shortDeviceId field added to the payload — see [shortDeviceId]'s own
    // doc for what it carries and why.
    const val SHORT_DEVICE_ID_BYTES = 8

    // Legacy BLE scan-response payload is capped at 31 bytes; addManufacturerData costs 4 of
    // those (2-byte AD length+type header + 2-byte company ID) before our own bytes even start.
    // Our own header (2-byte magic + 1-byte version + 1-byte mode + 4-byte counter + 8-byte
    // shortDeviceId + 4-byte groupRaceId + 1-byte locationCode + 2-byte pickHint + 1-byte
    // nameLen) is 24 bytes, leaving 31 - 4 - 24 = 3 for the name — see encodeAdvertisedIdentity.
    // (Was 5 before pickHint existed, 10 before groupRaceId/locationCode existed, and 18 before
    // shortDeviceId existed.)
    const val ADVERTISED_NAME_MAX_BYTES = 3

    // Fixed size of the groupRaceId field — see AdvertisedIdentity.groupRaceId's own doc.
    const val GROUP_RACE_ID_BYTES = 4

    // Fixed size of the pickHint field — see AdvertisedIdentity.pickHint's own doc.
    const val PICK_HINT_BYTES = 2

    /** Deterministic [SHORT_DEVICE_ID_BYTES]-byte fingerprint of a stable app-level [deviceId]
     *  (see [mobile.racemaster.settings.SettingsRepository.getOrCreateDeviceId]), carried
     *  in the scan-response payload (see [AdvertisedIdentity.shortDeviceId]) so a scanner can
     *  recognize the same phone across an Android BLE address rotation (often every ~15
     *  minutes, sometimes more often) without a GATT connect first — see
     *  MuleSyncEngine.startScan's own doc on the "Discovering…" ghost pileup this fixes.
     *  MD5-based (via [UUID.nameUUIDFromBytes]) purely for its convenient built-in 128-bit
     *  spread — never treated as having any cryptographic property — and deliberately
     *  truncated to 64 bits: enough to make a same-race collision among the handful of phones
     *  at one event astronomically unlikely, while leaving room in the 31-byte scan-response
     *  budget for everything else this payload already carries. */
    fun shortDeviceId(deviceId: String): Long =
        UUID.nameUUIDFromBytes(deviceId.toByteArray(Charsets.UTF_8)).mostSignificantBits

    /** Same fingerprint technique as [shortDeviceId], applied to a race label instead of a
     *  device id — a cheap, no-connect-required way for two phones to recognize they're
     *  recording the *same race* (one leg of a convergence group — see the Mule Mode peer-sync
     *  design doc) without ever advertising the human-readable label itself. Truncated to 32
     *  bits rather than [shortDeviceId]'s 64: this only ever needs to disambiguate the handful of
     *  races plausibly active near each other at once, not survive address-rotation-grade
     *  scrutiny, so the extra byte budget isn't worth spending on it (see
     *  [ADVERTISED_NAME_MAX_BYTES]'s own doc for what else is competing for that budget). */
    fun groupRaceId(raceLabel: String): Int =
        UUID.nameUUIDFromBytes(raceLabel.toByteArray(Charsets.UTF_8)).mostSignificantBits.toInt()

    /** Same technique again, applied to [mobile.racemaster.race.RaceEntity.location] —
     *  the second half of a convergence group (see [AdvertisedIdentity.locationCode]'s own doc
     *  for why Bibs needs this on top of [groupRaceId]/[AdvertisedIdentity.mode] alone). One byte
     *  is a tight budget (256 values), but this only ever has to tell apart the handful of
     *  distinct locations genuinely active in one race at once (Start, Finish, a few CPs) —
     *  the same "astronomically unlikely to collide at the scale this actually runs at" posture
     *  [shortDeviceId]'s own doc already accepts for its own truncation. */
    fun locationCode(location: String): Byte =
        UUID.nameUUIDFromBytes(location.toByteArray(Charsets.UTF_8)).mostSignificantBits.toByte()

    /** Deterministic 2-byte truncation of a shortDeviceId — lets a scanner recognize "this
     *  advertiser has picked that known nearby id" by comparing hashes, with no GATT connect
     *  needed (see PeerSyncEngine's own startDetectionLoop for the consumer). Replaces an earlier
     *  design where a device's own pick
     *  was learned only by connecting and reading [DeviceInfo.peerPickedShortDeviceId] — that
     *  GATT connect, repeated against every nearby same-group peer every couple of seconds while
     *  undecided, was confirmed live as the direct source of this feature's recurring
     *  central/peripheral connection contention on budget BLE chipsets; broadcasting the pick
     *  instead means the only GATT connect this feature ever makes now is the single, already-
     *  reliable one between an already-MUTUALLY-confirmed pair (see startPullLoop). 0 always means
     *  "no pick" — same convention as [groupRaceId]/[locationCode] above, with the same accepted,
     *  astronomically-unlikely-at-this-scale collision risk (a genuine pick whose hash happens to
     *  land on another candidate's hash) those already take. */
    fun pickHint(shortDeviceId: Long?): Short = if (shortDeviceId == null) 0 else shortDeviceId.toShort()

    /** Produces a short, still-recognizable stand-in for [name] within
     *  [ADVERTISED_NAME_MAX_BYTES]'s tight budget. This app's own device names are always an
     *  adjective-hyphen-noun pair (e.g. "mighty-bunting"), so the plain prefix truncation
     *  [encodeAdvertisedIdentity]'s own byte-budget loop falls back to for anything else would
     *  collapse every name sharing a first few letters onto the same unreadable stub ("might" for
     *  "mighty-bunting" — confirmed live as genuinely unreadable to an operator, back when the
     *  budget was wider than even that). Spreading the budget across first+last letter of the
     *  first word plus the first letter of the second keeps distinct names distinguishable far
     *  more often. Falls back to the name as-is (for the caller's own truncation loop to handle)
     *  for anything that isn't exactly two hyphen-separated, non-empty words. */
    private fun abbreviateDeviceName(name: String): String {
        val parts = name.split("-")
        if (parts.size != 2 || parts[0].length < 2 || parts[1].isEmpty()) return name
        val (first, second) = parts
        return "${first.first()}${first.last()}${second.first()}"
    }

    /** Decoded contents of the scan-response payload advertised alongside this device's GATT
     *  service — a cheap, non-authoritative hint a scanner can read without ever connecting, so
     *  [MuleSyncEngine] can skip a real GATT connect+[DeviceInfo] read for a device it already
     *  knows is unchanged. [lastLineNumber] mirrors [DeviceInfo.lastLineNumber] for this
     *  device's own race only — never a relayed origin's — since relay-manifest freshness still
     *  rides on a periodic real connect (see MuleSyncEngine's MuleTuning.VERIFY_INTERVAL). [shortDeviceId]
     *  is [MuleGattProfile.shortDeviceId] of the advertiser's real [DeviceInfo.deviceId] — see
     *  that function's own doc for why it exists and its collision math. [mode] is this device's
     *  own recording mode (Time/Bibs/CP, or null for none) at the moment of advertising — legacy/
     *  informational only, kept for diagnostics (see [MULE_MODE_MARKER_SERVICE_UUID]'s own doc
     *  for why it's no longer what any picker filter actually relies on; nothing in this codebase
     *  branches on it either — see [MuleSyncEngine]'s own doc). Every value here must be
     *  re-confirmed by a real [DeviceInfo] read before being relied on for anything
     *  correctness-sensitive; this is only ever used to decide *whether* to bother connecting.
     *
     *  [groupRaceId]/[locationCode] (added for the Mule Mode peer-sync feature) are the
     *  advertised half of a "convergence group" — `(groupRaceId, mode, locationCode-if-BIBS)` —
     *  letting two phones recognize they're recording the same race, at the same station,
     *  without ever connecting. [locationCode] only disambiguates for [AppMode.BIBS]: Count and
     *  Close each already imply a fixed station by their mode alone (a Count phone is always at
     *  the one place it's counting; Close likewise), but Bibs runs at Start, Finish, and any
     *  number of CPs, all under the same mode byte — without this, a Start phone and a Finish
     *  phone would wrongly look like the same convergence group. [groupRaceId] is 0 and
     *  [locationCode] is 0 for a payload with no active race (mirrors [lastLineNumber]'s own
     *  "0 means nothing to report" convention) — never treated as a real group, since
     *  [groupRaceId] 0 is also [MuleGattProfile.groupRaceId]'s theoretically-possible genuine
     *  hash output; the peer-sync discovery layer additionally requires a non-blank race label on
     *  both sides before ever treating two advertisements as the same group, so this residual
     *  ambiguity resolves safely either way.
     *
     *  [pickHint] is this advertiser's own current pick (see [pickHint]'s own doc), truncated the
     *  same way — 0 means "no pick," same convention and same accepted residual ambiguity as
     *  [groupRaceId]/[locationCode] above. */
    data class AdvertisedIdentity(
        val lastLineNumber: Long,
        val shortDeviceId: Long,
        val deviceName: String,
        val mode: AppMode? = null,
        val groupRaceId: Int = 0,
        val locationCode: Byte = 0,
        val pickHint: Short = 0,
    )

    /** Builds the scan-response manufacturer-data payload for
     *  [deviceId]/[deviceName]/[lastLineNumber]/[mode], plus a convergence-group fingerprint for
     *  [raceLabel]/[location] and this device's own current pick ([ownPickedShortDeviceId]) — see
     *  [AdvertisedIdentity.groupRaceId]/[AdvertisedIdentity.locationCode]/[AdvertisedIdentity.pickHint]'s
     *  own doc — see [ADVERTISED_NAME_MAX_BYTES] for the byte budget this stays within.
     *  [deviceName] is first abbreviated (see [abbreviateDeviceName]'s own doc), then truncated on
     *  a UTF-8 codepoint boundary (never mid-character) if it still doesn't fit. [raceLabel]/
     *  [location] blank (no active race) encodes as 0/0 — see [AdvertisedIdentity]'s own doc for
     *  why that's never mistaken for a real group. */
    fun encodeAdvertisedIdentity(
        lastLineNumber: Long,
        deviceId: String,
        deviceName: String,
        mode: AppMode? = null,
        raceLabel: String = "",
        location: String = "",
        ownPickedShortDeviceId: Long? = null,
    ): ByteArray {
        var truncated = abbreviateDeviceName(deviceName)
        while (truncated.encodeToByteArray().size > ADVERTISED_NAME_MAX_BYTES) {
            truncated = truncated.substring(0, truncated.length - 1)
        }
        val nameBytes = truncated.encodeToByteArray()
        val buffer = java.nio.ByteBuffer.allocate(
            ADVERTISING_MAGIC.size + 1 + 1 + 4 + SHORT_DEVICE_ID_BYTES + GROUP_RACE_ID_BYTES + 1 + PICK_HINT_BYTES + 1 + nameBytes.size
        )
        buffer.put(ADVERTISING_MAGIC)
        buffer.put(ADVERTISING_FORMAT_VERSION)
        buffer.put(encodeMode(mode))
        buffer.putInt(lastLineNumber.coerceIn(0, Int.MAX_VALUE.toLong()).toInt())
        buffer.putLong(shortDeviceId(deviceId))
        buffer.putInt(if (raceLabel.isBlank()) 0 else groupRaceId(raceLabel))
        buffer.put(if (location.isBlank()) 0 else locationCode(location))
        buffer.putShort(pickHint(ownPickedShortDeviceId))
        buffer.put(nameBytes.size.toByte())
        buffer.put(nameBytes)
        return buffer.array()
    }

    /** Inverse of [encodeAdvertisedIdentity] — always returns null rather than throwing for
     *  anything malformed: missing scan response (`bytes` null — common on a scan window that
     *  missed it, or an older peer build that predates this payload entirely), wrong magic, an
     *  unrecognized [ADVERTISING_FORMAT_VERSION] (a future build's wire format), or a
     *  too-short/truncated array. Every caller treats null as "unknown" and falls back to
     *  behaving exactly as if this payload didn't exist at all. */
    fun decodeAdvertisedIdentity(bytes: ByteArray?): AdvertisedIdentity? {
        val fixedSize = ADVERTISING_MAGIC.size + 1 + 1 + 4 + SHORT_DEVICE_ID_BYTES + GROUP_RACE_ID_BYTES + 1 + PICK_HINT_BYTES + 1
        if (bytes == null || bytes.size < fixedSize) return null
        if (!bytes.copyOfRange(0, ADVERTISING_MAGIC.size).contentEquals(ADVERTISING_MAGIC)) return null
        val buffer = java.nio.ByteBuffer.wrap(bytes)
        buffer.position(ADVERTISING_MAGIC.size)
        val version = buffer.get()
        if (version != ADVERTISING_FORMAT_VERSION) return null
        val mode = decodeMode(buffer.get())
        val lastLineNumber = buffer.int.toLong()
        val shortDeviceId = buffer.long
        val groupRaceId = buffer.int
        val locationCode = buffer.get()
        val pickHint = buffer.short
        val nameLen = buffer.get().toInt() and 0xff
        if (buffer.remaining() < nameLen) return null
        val nameBytes = ByteArray(nameLen)
        buffer.get(nameBytes)
        val deviceName = runCatching { nameBytes.decodeToString(throwOnInvalidSequence = true) }.getOrNull()
            ?: return null
        return AdvertisedIdentity(lastLineNumber, shortDeviceId, deviceName, mode, groupRaceId, locationCode, pickHint)
    }
}

/** The most a single GATT read response can carry on a link with [negotiatedMtu] (the ATT
 *  default when unknown) — anything longer is read in pieces ("read blob"), which some stacks
 *  reassemble wrongly. See [decodeDeviceInfo]. */
internal fun singleReadLimit(negotiatedMtu: Int?): Int = (negotiatedMtu ?: MuleGattProfile.DEFAULT_ATT_MTU) - 1
