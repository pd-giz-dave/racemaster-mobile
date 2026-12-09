package mobile.racemaster.localserver

import android.content.Context
import android.util.Log
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import mobile.racemaster.mule.MuleRepository
import mobile.racemaster.mule.RelayManifestEntry
import mobile.racemaster.mule.SyncRecord
import mobile.racemaster.mule.toSyncRecord
import mobile.racemaster.progress.ProgressRepository
import mobile.racemaster.progress.toPayload
import mobile.racemaster.race.RaceEntity
import mobile.racemaster.race.RaceRepository
import mobile.racemaster.serversync.AvailableRace
import mobile.racemaster.serversync.formatServerTimestamp
import mobile.racemaster.settings.SettingsRepository

private const val TAG = "LocalHttpServer"

/**
 * The phone's own embedded HTTP server — see TODO.md's "Mule mode tweak" plan this implements.
 * Binds every interface (`0.0.0.0`), not just loopback, since its whole purpose is being
 * reachable from a laptop on the same dongle-provided WiFi network, not just this process.
 *
 * Route table (bearer-gated via [requireLocalToken] except the first three):
 *  - `GET /`, `GET /bridge.html` — the bridge page a laptop opens in a popup (see
 *    `app/src/main/assets/bridge/bridge.html`); must be reachable before the operator has ever
 *    typed the pairing token anywhere.
 *  - `GET /api/local/ping` — no-auth reachability probe.
 *  - `GET /api/local/pair` — re-displays [PairingInfo] to an already-paired caller.
 *  - `GET /api/local/status` — [LocalDeviceStatus] for this device's own active race.
 *  - `GET /api/local/{raceLabel}/history?since=` — this device's own history past `since`
 *    (the pull direction the remote server's own API never needed — it's always pushed to,
 *    never pulled from). At most [LocalServerTuning.HISTORY_PAGE_RECORDS] records, lowest line
 *    first; `more: true` in the reply tells the caller to pull again at once from the highest
 *    line it received.
 *  - `GET /api/local/relay/manifest` — every other, genuinely different device this Mule is
 *    holding pulled (via BLE) but not-yet-forwarded records for — see [LocalRelayManifestResponse].
 *  - `GET /api/local/relay/history?sourceDeviceId=&sourceRaceLabel=&since=` — that one relayed
 *    source's own records past `since`, the WiFi twin of [MuleRepository.relayedRecordsSince],
 *    capped the same way as the route above.
 *  - `POST /api/local/relay/ack` — the web app confirming receipt of a relayed source's records,
 *    the relay twin of `POST /api/local/{raceLabel}/ack` below (see [LocalRelayAckRequest]).
 *  - `POST /api/local/relay/progress` — the web app handing this Mule progress addressed to a
 *    relayed device (a [mobile.racemaster.mule.ProgressPayload] with `targetDeviceId` set),
 *    the WiFi twin of the same write over Bluetooth's PROGRESS characteristic: cached in
 *    [ProgressRepository]'s targeted-relay inbox and handed on the next time this Mule connects
 *    to that device (see [mobile.racemaster.mule.MuleSyncEngine.deliverTargetedProgressIfPending]).
 *    Needed because `POST /api/local/{raceLabel}/progress` only ever stores into a race this
 *    phone itself holds — a pure Mule has none.
 *  - `POST /api/local/announce-race` — the web app telling this phone which race(s) it currently
 *    has loaded (see [AnnouncedRaceRepository]'s own doc and [LocalAnnounceRaceRequest]) — this
 *    phone also relays it on over Bluetooth to its own nearby peers (see
 *    [mobile.racemaster.mule.MuleSyncEngine]'s own announce-to-peers logic).
 *  - `POST /api/local/{raceLabel}` — the web app pushing records into this phone (see
 *    [MuleRepository.storeRecordsFromLocalPush]).
 *  - `POST /api/local/{raceLabel}/ack` — the web app confirming receipt, the HTTP twin of its
 *    own BLE ack (`isSink = true`) — see [RaceRepository.recordLineSyncs].
 *  - `GET`/`POST /api/local/{raceLabel}/progress` — passthrough to/from [ProgressRepository].
 *
 * Calls only [raceRepository]/[muleRepository]/[progressRepository] — never a raw DAO — per
 * this app's own layering rule (see STRUCTURE.md).
 *
 * Every bearer-gated route (i.e. every one but `/api/local/ping`) also bumps
 * [wifiWebAppStatusRepository], the WiFi twin of the BLE side's own recordWebAppSeen/
 * recordWebAppPush — see its own doc for why `ping` itself is deliberately excluded (no-auth,
 * too weak a signal to count as "the web app talked to me").
 */
class LocalHttpServer(
    private val context: Context,
    private val raceRepository: RaceRepository,
    private val muleRepository: MuleRepository,
    private val progressRepository: ProgressRepository,
    private val settingsRepository: SettingsRepository,
    private val announcedRaceRepository: AnnouncedRaceRepository,
    private val wifiWebAppStatusRepository: WifiWebAppStatusRepository,
) {
    private var server: EmbeddedServer<*, *>? = null

    // Same "active race" resolution PeripheralSyncService's own servingState tracks — see
    // SettingsRepository.activeRaceId's own doc. Re-read on every request rather than cached,
    // since this server's own request rate is far lower than BLE's hot path ever was.
    private suspend fun activeRace(): RaceEntity? =
        settingsRepository.activeRaceId.first()?.let { raceRepository.getRace(it) }

    /** Starts the server on [LOCAL_SERVER_PORT], gated by [token]. No-op if already running. */
    fun start(token: String) {
        if (server != null) return
        server = embeddedServer(CIO, port = LOCAL_SERVER_PORT, host = "0.0.0.0") {
            install(ContentNegotiation) {
                json(Json { ignoreUnknownKeys = true })
            }
            routing {
                get("/") { call.respondBridgePage() }
                get("/bridge.html") { call.respondBridgePage() }

                get("/api/local/ping") {
                    call.respond(mapOf("ok" to true))
                }

                get("/api/local/pair") {
                    if (!call.requireLocalToken(token)) return@get
                    wifiWebAppStatusRepository.recordSeen()
                    val deviceName = settingsRepository.getOrCreateDeviceName()
                    call.respond(PairingInfo(token = token, address = null, port = LOCAL_SERVER_PORT, mdnsName = deviceName))
                }

                get("/api/local/status") {
                    if (!call.requireLocalToken(token)) return@get
                    wifiWebAppStatusRepository.recordSeen()
                    val deviceId = settingsRepository.getOrCreateDeviceId()
                    val deviceName = settingsRepository.getOrCreateDeviceName()
                    val race = activeRace()
                    call.respond(
                        LocalDeviceStatus(
                            deviceId = deviceId,
                            deviceName = deviceName,
                            raceLabel = race?.label.orEmpty(),
                            lastLineNumber = (race?.nextLineNumber ?: 1L) - 1L,
                            progressGeneratedAt = progressRepository.generatedAtFor(race?.id),
                        ),
                    )
                }

                get("/api/local/{raceLabel}/history") {
                    if (!call.requireLocalToken(token)) return@get
                    wifiWebAppStatusRepository.recordSeen()
                    val raceLabel = call.parameters["raceLabel"].orEmpty()
                    val since = call.request.queryParameters["since"]?.toLongOrNull() ?: 0L
                    val race = raceRepository.getRaceByLabel(raceLabel)
                    if (race == null) {
                        call.respond(LocalSyncPullResponse(emptyList(), more = false))
                        return@get
                    }
                    // Lowest lines first (the query is ORDER BY lineNumber), at most one page — see
                    // LocalServerTuning.HISTORY_PAGE_RECORDS. The web app resumes from the highest
                    // line it got, so the rest arrives on its next poll.
                    val rows = raceRepository.getHistorySinceLineNumber(race.id, since)
                    val records = rows.take(LocalServerTuning.HISTORY_PAGE_RECORDS)
                        .map { it.toSyncRecord(race.timeModeStartedAtMillis) }
                    call.respond(LocalSyncPullResponse(records, more = rows.size > LocalServerTuning.HISTORY_PAGE_RECORDS))
                }

                get("/api/local/relay/manifest") {
                    if (!call.requireLocalToken(token)) return@get
                    wifiWebAppStatusRepository.recordSeen()
                    val entries = muleRepository.sourceSummaries.first().map {
                        RelayManifestEntry(it.sourceDeviceId, it.deviceName, it.sourceRaceLabel, it.lastLineNumber)
                    }
                    call.respond(LocalRelayManifestResponse(entries))
                }

                get("/api/local/relay/history") {
                    if (!call.requireLocalToken(token)) return@get
                    wifiWebAppStatusRepository.recordSeen()
                    val sourceDeviceId = call.request.queryParameters["sourceDeviceId"].orEmpty()
                    val sourceRaceLabel = call.request.queryParameters["sourceRaceLabel"].orEmpty()
                    val since = call.request.queryParameters["since"]?.toLongOrNull() ?: 0L
                    call.respond(
                        historyPage(
                            muleRepository.relayedRecordsSince(sourceDeviceId, sourceRaceLabel, since),
                            LocalServerTuning.HISTORY_PAGE_RECORDS,
                        ),
                    )
                }

                post("/api/local/relay/ack") {
                    if (!call.requireLocalToken(token)) return@post
                    wifiWebAppStatusRepository.recordPush()
                    val body = call.receive<LocalRelayAckRequest>()
                    muleRepository.markRelayedRecordsSynced(
                        body.sourceDeviceId, body.sourceRaceLabel, body.lineNumbers, WEB_APP_WIFI_TARGET_NAME,
                    )
                    call.respond(HttpStatusCode.OK)
                }

                post("/api/local/announce-race") {
                    if (!call.requireLocalToken(token)) return@post
                    wifiWebAppStatusRepository.recordSeen()
                    val body = call.receive<LocalAnnounceRaceRequest>()
                    val now = formatServerTimestamp(System.currentTimeMillis())
                    announcedRaceRepository.replace(
                        body.races.map { AvailableRace(it.raceLabel, it.raceName, it.raceDate, now) },
                        AnnouncementSource.WEB_APP_WIFI,
                    )
                    call.respond(HttpStatusCode.OK)
                }

                post("/api/local/{raceLabel}") {
                    if (!call.requireLocalToken(token)) return@post
                    wifiWebAppStatusRepository.recordSeen()
                    val raceLabel = call.parameters["raceLabel"].orEmpty()
                    val body = call.receive<LocalSyncPushRequest>()
                    val added = muleRepository.storeRecordsFromLocalPush(raceLabel, body.deviceName, body.records)
                    call.respond(LocalSyncPushResponse(added))
                }

                post("/api/local/{raceLabel}/ack") {
                    if (!call.requireLocalToken(token)) return@post
                    wifiWebAppStatusRepository.recordPush()
                    val raceLabel = call.parameters["raceLabel"].orEmpty()
                    val body = call.receive<LocalAckRequest>()
                    val race = raceRepository.getRaceByLabel(raceLabel)
                    if (race != null && body.lineNumbers.isNotEmpty()) {
                        raceRepository.recordLineSyncs(
                            race.id, body.lineNumbers,
                            targetId = WEB_APP_WIFI_TARGET_ID, targetName = WEB_APP_WIFI_TARGET_NAME, isSink = true,
                        )
                    }
                    call.respond(HttpStatusCode.OK)
                }

                post("/api/local/relay/progress") {
                    if (!call.requireLocalToken(token)) return@post
                    wifiWebAppStatusRepository.recordSeen()
                    val payload = call.receive<LocalProgressResponse>().payload
                    val targetDeviceId = payload.targetDeviceId
                    if (targetDeviceId == null) {
                        call.respond(HttpStatusCode.BadRequest, LocalErrorResponse("Relay progress needs a targetDeviceId"))
                        return@post
                    }
                    progressRepository.cacheTargetedProgress(targetDeviceId, payload)
                    call.respond(HttpStatusCode.OK)
                }

                get("/api/local/{raceLabel}/progress") {
                    if (!call.requireLocalToken(token)) return@get
                    wifiWebAppStatusRepository.recordSeen()
                    val current = progressRepository.current.value
                    val raceLabel = call.parameters["raceLabel"].orEmpty()
                    if (current == null || current.raceLabel != raceLabel) {
                        call.respond(HttpStatusCode.NotFound, LocalErrorResponse("No progress recorded for this race yet"))
                        return@get
                    }
                    call.respond(LocalProgressResponse(current.toPayload()))
                }

                post("/api/local/{raceLabel}/progress") {
                    if (!call.requireLocalToken(token)) return@post
                    wifiWebAppStatusRepository.recordSeen()
                    val raceLabel = call.parameters["raceLabel"].orEmpty()
                    val body = call.receive<LocalProgressResponse>()
                    val race = raceRepository.getRaceByLabel(raceLabel)
                    if (race != null) {
                        progressRepository.storeFromBle(race.id, raceLabel, body.payload)
                    }
                    call.respond(HttpStatusCode.OK)
                }
            }
        }
        try {
            server?.start(wait = false)
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't start the local HTTP server", e)
            server = null
        }
    }

    fun stop() {
        server?.stop(gracePeriodMillis = 500, timeoutMillis = 1_000)
        server = null
    }

    private suspend fun ApplicationCall.respondBridgePage() {
        val html = runCatching {
            context.assets.open("bridge/bridge.html").bufferedReader().use { it.readText() }
        }.getOrNull()
        if (html == null) {
            respond(HttpStatusCode.InternalServerError)
        } else {
            respondText(html, ContentType.Text.Html)
        }
    }

    companion object {
        // Mirrors PeripheralSyncService's own WEB_APP_TARGET_NAME convention (a human-readable
        // "synced to" label), but a distinct id — this ack travels over WiFi, not Bluetooth, and
        // the two transports' own sink confirmations should never be conflated when Race History
        // shows which route actually confirmed a line.
        private const val WEB_APP_WIFI_TARGET_ID = "racemaster-web-wifi"
        private const val WEB_APP_WIFI_TARGET_NAME = "RaceMaster (web, WiFi)"
    }
}

/** One page of a history reply: the lowest [max] lines of [records], in ascending order, with
 *  [LocalSyncPullResponse.more] set when any were left out. Sorted here rather than trusting the
 *  caller's order, because the web app resumes from the highest line it receives — a page that
 *  skipped a lower line would lose it for good. */
internal fun historyPage(records: List<SyncRecord>, max: Int): LocalSyncPullResponse =
    LocalSyncPullResponse(records.sortedBy { it.lineNumber }.take(max), more = records.size > max)
