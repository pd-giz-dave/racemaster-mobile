package mobile.racemaster.data.mule

import java.util.UUID
import kotlinx.serialization.Serializable
import mobile.racemaster.data.db.entity.PulledRecordEntity
import mobile.racemaster.data.settings.AppMode

/**
 * GATT profile shared by both sides of a Mule pull: every device (Time, Bibs, and Mule
 * itself) runs a [PeripheralSyncService] advertising this service, and Mule's
 * [MulePullClient] scans/connects for it.
 *
 * Wire shape for the actual record payload is a UTF-8 JSON array of [SyncRecord],
 * transferred over [DATA_CHARACTERISTIC_UUID] as a sequence of notifications terminated by
 * a single [END_OF_STREAM_MARKER] byte, since a BLE notification's payload is capped by the
 * negotiated MTU and this keeps reassembly on the central side trivial (concatenate until
 * the marker, then decode). The central requests [REQUESTED_MTU] after connecting; the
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
     *  server-facing HTTP fetch can; see [mobile.racemaster.data.mule.MuleSyncClient.getProgress]
     *  for that transport's own twin of this one) delivers a chunked, JSON-encoded
     *  [ProgressPayload] here — the race-wide bib/name/course/category/timing export the web app
     *  already produces (`progress.json` server-side). Framed exactly like
     *  [DATA_CHARACTERISTIC_UUID]'s own notify stream (raw bytes concatenated until a single
     *  [END_OF_STREAM_MARKER] byte), just carried as ordinary characteristic writes instead of
     *  notifications, since this device is always the peripheral here too — see
     *  [PeripheralSyncService]'s own reassembly of this characteristic's writes. */
    val PROGRESS_CHARACTERISTIC_UUID: UUID = UUID.fromString("6d6f6269-6c65-2e72-6163-000000000005")

    /** Write: the Mule Mode peer-sync feature's own bidirectional exchange (see
     *  [PeerSyncEngine][mobile.racemaster.data.peersync.PeerSyncEngine]'s own doc for the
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
     *  [mobile.racemaster.data.localserver.AnnouncedRaceRepository]'s own doc) writes a bare,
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
     *  ([mobile.racemaster.data.settings.SettingsRepository.muleSyncEnabled] — independent of,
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

    // The BLE maximum. DeviceInfo must arrive in ONE read response (MTU − 1 bytes): anything
    // longer falls back to Android's multi-fragment "read blob" reassembly, which corrupts the
    // value on some chipsets (see MulePullClient.readDeviceInfoOnce). At 247 a DeviceInfo carrying
    // a full dated race label plus a progressGeneratedAt came to ~251 bytes and failed every read
    // with a JsonDecodingException (confirmed in the field); 517 covers the longest possible one
    // (64-char label, long device name) with room to spare. Notification chunks stay capped by
    // MAX_SAFE_CHUNK_SIZE_BYTES regardless.
    const val REQUESTED_MTU = 517
    const val FALLBACK_CHUNK_SIZE_BYTES = 20

    // The un-negotiated ATT MTU every BLE link starts at.
    const val DEFAULT_ATT_MTU = 23

    // Android's BluetoothGattServer enforces a hard max GATT attribute value length of 512
    // bytes (GATT_MAX_ATTR_LEN) — notifyCharacteristicChanged throws IllegalArgumentException
    // for anything longer, uncaught-crashing the whole app in the field (confirmed via a real
    // device crash log). The requested/negotiated MTU is not a reliable upper bound on its
    // own: Android doesn't guarantee it matches what was requested, and some stacks negotiate
    // larger than REQUESTED_MTU. Chunk size must always be capped to this regardless of what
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
    // Deliberately NOT the basis for MulePullClient's own CONNECT_TIMEOUT/PULL_TIMEOUT (they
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
     *  (see [mobile.racemaster.data.settings.SettingsRepository.getOrCreateDeviceId]), carried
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

    /** Same technique again, applied to [mobile.racemaster.data.db.entity.RaceEntity.location] —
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
     *  rides on a periodic real connect (see MuleSyncEngine's VERIFY_INTERVAL). [shortDeviceId]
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
    // The generatedAt of whatever progress this device currently holds for its OWN active race
    // (see ProgressRepository) — null if it holds none. Lets a puller (currently only the
    // racemaster web app) skip re-delivering progress it already knows this phone has, mirroring
    // relayManifestVersion's own "only act on a genuine change" precedent just above, in the
    // opposite (inbound) direction. Defaulted so an old-build requester still decodes this fine.
    val progressGeneratedAt: String? = null,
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
    // mobile.racemaster.data.peersync.PeerSyncEngine.resolvePairingOutcome's own doc), 0 if none
    // picked yet. Lets any nearby peer learn this device's own pick via the same DeviceInfo read
    // it already performs for every other reason, with no dedicated characteristic or connect of
    // its own needed — piggybacking here rather than riding the scan-response advertisement,
    // whose 31-byte budget is already tight (see ADVERTISED_NAME_MAX_BYTES' own doc). Defaulted
    // so an old-build responder predating this field still deserializes fine for a newer
    // requester, which then just never resolves a confirmed pairing against it.
    val peerPickedShortDeviceId: Long = 0,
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
 *  peer-sync connection (see [mobile.racemaster.data.peersync.PeerSyncEngine]'s own doc for the
 *  central/peripheral role negotiation this belongs to), right after reading the peripheral's own
 *  [DeviceInfo]. No `groupKey`/mode field: both sides already independently confirmed they're in
 *  the same convergence group before the dialing side ever selected this peer to connect to (see
 *  [mobile.racemaster.data.peersync.PeerGroupDetector]), so the peripheral's own already-known
 *  serving race/mode and the dialer's own already-known one are enough — nothing about the group
 *  needs to travel again. [deviceId] is all the peripheral needs to look up what it's already
 *  merged from this exact device (the same
 *  [mobile.racemaster.data.peersync.PeerSyncRepository.lastMergedLineNumber]/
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

/** One race entry from the racemaster web app's own `progress.json` — mirrors that file's own
 *  wire shape byte-for-byte (see racemaster's server/routes/mobile.js POST handler). Every entry
 *  in Entries gets a row regardless of mobile activity, so this doubles as bib/course
 *  allocation data (this repo's own TODO.md: "pull a race name, its courses and bib allocations
 *  from the server, or a mule") as well as live progress. Identical over both transports this
 *  repo supports (BLE — [MuleGattProfile.PROGRESS_CHARACTERISTIC_UUID] — and HTTP —
 *  [mobile.racemaster.data.mule.MuleSyncClient.getProgress]) — unlike [SyncRecord]/its own
 *  server-side counterpart, nothing here differs by transport, so one shared type covers both. */
@Serializable
data class ProgressEntry(
    val bibNumber: Int = 0,
    val name: String = "",
    val category: String = "",
    val course: String = "",
    val startTime: String = "",
    val finishTime: String = "",
    val cpTimes: Map<String, String> = emptyMap(),
    // Server-stamped ISO timestamp of when this specific entry last actually changed (see
    // racemaster's own server/mobile.js mergeProgress doc) — null only for a payload from before
    // this field existed. What a delta fetch/delivery (see MuleSyncClient.getProgress's own
    // `since` param and mule-ble.js's own deliverProgress doc) filters entries by, and what
    // ProgressRepository's merge-by-bibNumber keys a "did this entry actually change" decision
    // off when reconciling a partial payload into what's already stored locally.
    val updatedAt: String? = null,
    // Pairing a bib to a physical race beacon happens at registration in the racemaster web-app,
    // not on the phone (see docs/beacon-detection-plan.md's TODO.md point 3) — this is that
    // mapping's own wire field, piggybacked onto the existing bib/name propagation this app
    // already has rather than a new sync mechanism. Matches DxCp27Protocol.raceDeviceName's own
    // "Beacon Number" (0-999, the same value an operator enters on Beacons > Program when
    // programming a beacon) — null for a bib with no beacon assigned, or a payload from before
    // this field existed (mirrors updatedAt's own null-means-older-payload precedent above).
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

/** Race-wide progress payload — see [ProgressEntry]'s own doc. [generatedAt] is the racemaster
 *  server's own version stamp (an ISO string, stamped fresh on every push) — what
 *  [mobile.racemaster.data.mule.ProgressRepository] compares to decide whether a newly-received
 *  copy is actually new, and what this device reports back (see [DeviceInfo.progressGeneratedAt])
 *  so a puller can skip re-delivering/re-fetching a copy this device already has. */
@Serializable
data class ProgressPayload(
    val raceName: String = "",
    val raceDate: String = "",
    val generatedAt: String = "",
    val entries: List<ProgressEntry> = emptyList(),
    // Phase 3 (BT-mule-only adoption): null means "this device's own active race" — every
    // existing delivery path (own-race progress, raceLabel-gated — see
    // MulePullClient.shouldDeliverProgress) leaves this unset and is completely unaffected. Set,
    // it addresses this payload at one specific device by [mobile.racemaster.data.settings.SettingsRepository.getOrCreateDeviceId],
    // bypassing the raceLabel gate entirely: a receiver whose own deviceId doesn't match caches
    // it in its targeted-relay inbox to forward on rather than adopting it (see
    // PeripheralSyncService.handleProgressPayload); a receiver whose own deviceId DOES match
    // treats it as the "adopt this race" signal instead (see [targetRaceLabel] and
    // RaceRepository.adoptRaceIdentity), even if it arrived via one or more mule hops rather than
    // a direct write from the racemaster web app.
    val targetDeviceId: String? = null,
    // The true server-side race label ([raceName]/[raceDate] alone don't carry the course suffix
    // or exact registration date a label needs — see racemaster's own deriveRaceLabel) this
    // payload belongs to — only ever set alongside [targetDeviceId], and only meaningful to the
    // device whose own deviceId matches it (the adoption case above); an intermediate mule
    // forwarding this on to someone else never reads it, just relays the whole payload verbatim.
    val targetRaceLabel: String? = null,
    // The target's own current (pre-adoption) race label and device name, as the server knows it
    // — set by the racemaster web app on a relay-forwarded adoption so a logged-in mule can write
    // the server's adoption marker on the web app's behalf (see
    // PeripheralSyncService.handleProgressPayload); null on every other payload.
    val fromRaceLabel: String? = null,
    val targetDeviceName: String? = null,
)

/** The most a single GATT read response can carry on a link with [negotiatedMtu] (the ATT
 *  default when unknown) — anything longer is read in pieces ("read blob"), which some stacks
 *  reassemble wrongly. See [decodeDeviceInfo]. */
internal fun singleReadLimit(negotiatedMtu: Int?): Int = (negotiatedMtu ?: MuleGattProfile.DEFAULT_ATT_MTU) - 1
