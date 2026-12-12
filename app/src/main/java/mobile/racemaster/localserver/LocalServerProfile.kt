package mobile.racemaster.localserver

import kotlinx.serialization.Serializable
import mobile.racemaster.mule.ProgressPayload
import mobile.racemaster.mule.RelayManifestEntry
import mobile.racemaster.mule.SyncRecord
import mobile.racemaster.serversync.AvailableRace

/**
 * Wire shapes for the phone's own local HTTP server (see [LocalHttpServer]) — the WiFi twin of
 * [mobile.racemaster.mule.MuleGattProfile]'s BLE wire shapes. Deliberately reuses
 * [SyncRecord]/[ProgressPayload] as-is rather than a parallel server-string-timestamp shape
 * (unlike [mobile.racemaster.serversync.MuleSyncClient]'s private `ServerSyncRecord`): the
 * consumer here (the racemaster web app's own `phone-wifi-connect.js`) already has to speak
 * this exact raw-epoch shape for its existing Bluetooth path (`mule-ble.js`), and does its own
 * conversion to the remote server's formatted-timestamp shape before ever pushing onward — see
 * TODO.md's "Mule mode tweak" for why this device still relays to the remote server on its own
 * schedule regardless of this feature.
 */

/** `GET /api/local/status` — a cheap summary of what this phone currently holds for its own
 *  active race, so the web app can decide whether a pull is even worth making. */
@Serializable
data class LocalDeviceStatus(
    val deviceId: String,
    val deviceName: String,
    val raceLabel: String,
    val lastLineNumber: Long,
    // The progress-log cursor this phone holds for that race ("" if none; `author.line` pairs, see
    // docs/progress-log.md) — what the web app pages its next delivery from, and re-reads after
    // every page to see what was actually applied. Defaulted so an older web build still decodes this.
    val progressVector: String = "",
    // The races the web app last announced to this phone over WiFi (empty if never since this app
    // started): the web app announces only when what it has loaded differs from this, instead of on
    // every poll. Defaulted so an older web build still decodes this.
    val announcedRaces: List<LocalAnnouncedRace> = emptyList(),
)

/** `POST /api/local/{raceLabel}` body — the web app pushing records it holds (e.g. typed
 *  directly into the browser, or relayed from a different device it only ever reached itself)
 *  into this phone, so [mobile.racemaster.mule.MuleRepository.pushToServer] picks them up
 *  on its own next push cycle. [deviceName] identifies the web app itself as the record's
 *  origin for Race History's "From {name}" display — not a real nearby phone's deviceId. */
@Serializable
data class LocalSyncPushRequest(
    val deviceName: String = "RaceMaster (web)",
    val records: List<SyncRecord>,
)

@Serializable
data class LocalSyncPushResponse(val added: Int)

/** Uniform JSON error body for every non-2xx response this server sends — mirrors the
 *  racemaster server's own `{"error": "..."}` shape (see `server/http-utils.js`) purely for
 *  familiarity, not because any shared client code decodes both. */
@Serializable
data class LocalErrorResponse(val error: String)

/** `GET /api/local/{raceLabel}/history?since=` response — this device's own history past
 *  `since`, the pull direction the remote server's own API never needed (it's always the one
 *  being pushed to, never pulled from) — see [LocalHttpServer]'s own route table doc.
 *
 *  [records] is at most one page, lowest line first (see [LocalServerTuning.HISTORY_PAGE_RECORDS]).
 *  [more] is true when records past this page exist: the caller should pull again at once, with
 *  `since` set to the highest line it received. Always present in the JSON (no default), so a
 *  caller never has to tell "false" from "an older phone that doesn't send it". */
@Serializable
data class LocalSyncPullResponse(val records: List<SyncRecord>, val more: Boolean)

/** `POST /api/local/{raceLabel}/ack` body — the web app confirming it has durably received and
 *  stored up to [lineNumbers] — the same confirmation a
 *  sink gives a Bluetooth pull through [mobile.racemaster.mule.MuleGattProfile.ACK_CHARACTERISTIC_UUID]'s
 *  `sinkConfirmedOrigins`, here from the web app over WiFi. */
@Serializable
data class LocalAckRequest(val lineNumbers: List<Long>)

/** `POST /api/local/{raceLabel}/progress` and `POST /api/local/relay/progress` body — one envelope of
 *  progress-log pages from the web app (see [ProgressPayload]). Nothing is read back over HTTP: the
 *  web app learns what was applied from [LocalDeviceStatus.progressVector]. */
@Serializable
data class LocalProgressRequest(val payload: ProgressPayload)

/** `GET /api/local/relay/manifest` response — every genuinely different OTHER device this Mule
 *  is holding pulled-but-not-yet-forwarded records for on its own race's behalf (see
 *  [mobile.racemaster.mule.MuleRepository.sourceSummaries]/`pulled_records`), the WiFi
 *  twin of BLE's own [RelayManifestEntry] pull (`PullRequest.requestRelayManifest`). Without
 *  this, a web app connected over WiFi to a Mule phone only ever saw that phone's OWN active
 *  race — empty for a device running pure Mule Mode with no race of its own — and every record
 *  it was relaying on another nearby phone's behalf over BLE never reached the web app at all.
 *  Reuses [RelayManifestEntry] as-is, same reasoning as this file's own doc for reusing
 *  [SyncRecord]/[ProgressPayload] rather than a parallel shape. */
@Serializable
data class LocalRelayManifestResponse(val entries: List<RelayManifestEntry>)

/** `POST /api/local/relay/ack` body — the relay-pull twin of [LocalAckRequest], identifying
 *  which origin device/race these [lineNumbers] belong to since a relay ack (unlike a direct
 *  race ack) isn't already scoped by a `{raceLabel}` path segment — a Mule can be relaying
 *  several different origin devices' races at once, including ones sharing the same raceLabel. */
@Serializable
data class LocalRelayAckRequest(
    val sourceDeviceId: String,
    val sourceRaceLabel: String,
    val lineNumbers: List<Long>,
)

/** `POST /api/local/announce-race` body — the web app telling this phone which race(s) it
 *  currently has loaded (see [AnnouncedRaceRepository]'s own doc for why: the offline-safe
 *  substitute Setup Race's picker falls back to when it can't ask the real server, which this
 *  phone also relays on over Bluetooth to its own nearby peers). A bare, label-less
 *  [raceName]/[raceDate] default (never actually sent blank by the web app, which only ever
 *  announces a race it already has a name/date for) matches [AvailableRace]'s own defaults. */
@Serializable
data class LocalAnnouncedRace(
    val raceLabel: String,
    val raceName: String = "",
    val raceDate: String = "",
)

@Serializable
data class LocalAnnounceRaceRequest(val races: List<LocalAnnouncedRace>)

/** `GET /api/local/ping` — unauthenticated, so it can say nothing secret. [deviceName] is what lets
 *  the web app's subnet scan name this phone and derive its pairing token ([localPairingTokenFor])
 *  before it has any token to present; [deviceId] is the stable identity. A build that predates these
 *  fields answered just `{"ok":true}`, which the web app reads as "an older build, name unknown". */
@Serializable
data class LocalPingResponse(
    val ok: Boolean,
    val deviceName: String,
    val deviceId: String,
)

/** What the Setup screen shows the operator, and what `GET /api/local/pair` re-displays to an
 *  already-paired caller. [address] is this device's
 *  best-known current WiFi IP — null if it can't be determined (no WiFi connection right now).
 *  [mdnsName] is the name actually confirmed by [NsdAdvertiser] — may differ from what was
 *  requested if Android renamed it to avoid a collision — null while advertising hasn't
 *  succeeded (yet, or at all on this device/network). */
@Serializable
data class PairingInfo(
    val token: String,
    val address: String?,
    val port: Int,
    val mdnsName: String?,
)

/** Fixed local-server port — deliberately not user-configurable (see TODO.md's own plan doc for
 *  why: a port conflict is an unlikely-enough failure mode that it isn't worth the support
 *  surface of a configurable value yet). Chosen clear of 3000, the port
 *  `scripts/dev-server.sh`'s own local companion-server dev loop already uses on a developer's
 *  machine (irrelevant on a real phone, but worth staying clear of during development/testing on
 *  the same machine/emulator). */
const val LOCAL_SERVER_PORT = 8787
