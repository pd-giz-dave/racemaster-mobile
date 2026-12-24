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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import mobile.racemaster.clocksync.AppClock
import mobile.racemaster.mule.MuleRepository
import mobile.racemaster.mule.RelayManifestEntry
import mobile.racemaster.mule.SyncRecord
import mobile.racemaster.mule.toSyncRecord
import mobile.racemaster.progress.ProgressRepository
import mobile.racemaster.progress.pagesNotYetHeld
import mobile.racemaster.platformstatus.DataTransferLog
import mobile.racemaster.platformstatus.DataChannel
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
 *    `app/src/main/assets/bridge/bridge.html`); must be reachable before the web app has any
 *    token (it derives one from the name `ping` reports — see [localPairingTokenFor]).
 *  - `GET /api/local/ping` — no-auth reachability probe that also names this device ([LocalPingResponse]),
 *    which is how the web app's subnet scan finds a phone and derives its token ([localPairingTokenFor]).
 *  - `GET /api/local/pair` — re-displays [PairingInfo] to an already-paired caller.
 *  - `GET /api/local/status` — [LocalDeviceStatus] for this device's own active race.
 *  - `GET /api/local/{raceLabel}/history?since=` — this device's own history past `since`
 *    (the pull direction the remote server's own API never needed — it's always pushed to,
 *    never pulled from). At most [LocalServerTuning.HISTORY_PAGE_RECORDS] records, lowest line
 *    first; `more: true` in the reply tells the caller to pull again at once from the highest
 *    line it received.
 *  - `GET /api/local/{raceLabel}/wait?since=&holdMs=` — `/history`, but held open (up to `holdMs`, clamped to
 *    [LocalServerTuning]'s bounds) until a line past `since` is written, so a bib closed on a Close phone
 *    reaches the web app the moment it is closed instead of at its next poll (see [waitForNewLines]).
 *    Answers like `/history`, so the new records arrive in the reply; an empty reply is the hold running out.
 *    A phone build without this route answers 404, and the web app then just polls.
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
 * [wifiWebAppStatusRepository] — see its own doc for why `ping` itself is deliberately excluded
 * (no-auth, too weak a signal to count as "the web app talked to me").
 */
class LocalHttpServer(
    private val context: Context,
    private val raceRepository: RaceRepository,
    private val muleRepository: MuleRepository,
    private val progressRepository: ProgressRepository,
    private val settingsRepository: SettingsRepository,
    private val announcedRaceRepository: AnnouncedRaceRepository,
    private val wifiWebAppStatusRepository: WifiWebAppStatusRepository,
    private val dataTransfers: DataTransferLog,
) {
    private var server: EmbeddedServer<*, *>? = null

    // The highest line number already served to the web app, per origin and race: a history reply
    // reaching at or below it is a repeat, which the web app's own cursor should have prevented (see
    // [DataTransferLog]). Memory only, so the first reply after a restart is never called a repeat.
    private val servedHigh = java.util.concurrent.ConcurrentHashMap<String, Long>()

    // The web app may reach this phone over WiFi but not the server — when the envelope carries the adoption
    // fields, this phone (if logged in) records the adoption server-side too, so the target phone, or another
    // mule, can also pick it up over HTTP. The WiFi twin of the same step in PeripheralSyncService.handleProgressPayload.
    private suspend fun recordAdoptionOnBehalf(payload: mobile.racemaster.mule.ProgressPayload) {
        val from = payload.fromRaceLabel
        val name = payload.targetDeviceName
        val target = payload.targetRaceLabel
        if (from != null && name != null && target != null) muleRepository.writeAdoptionOnBehalf(from, name, target)
    }

    // The web app asking for history past [since] is itself proof it already holds everything up to
    // and including [since] (the same inclusive line the query's "lineNumber > since" already treats
    // as possessed), even if the ack for those lines never arrived: a dropped ack, or rows re-created
    // after a wipe, leave the phone calling lines unsynced that the web app long has. Marks them
    // confirmed, so the phone heals itself on the web app's next poll with nothing extra sent. Only
    // the web app makes these requests (they are bearer-gated), so a sinceLineNumber on one is proof
    // the web app already holds everything up to it. Own race first, relayed second.
    private suspend fun backfillOwnRaceAck(raceId: Long, raceLabel: String, since: Long) {
        if (since <= 0) return
        val lineNumbers = raceRepository.unsyncedLineNumbersUpTo(raceId, since)
        if (lineNumbers.isEmpty()) return
        raceRepository.markHistorySyncedByLineNumber(raceId, lineNumbers)
        raceRepository.recordLineSyncs(
            raceId, lineNumbers, targetId = WEB_APP_WIFI_TARGET_ID, targetName = WEB_APP_WIFI_TARGET_NAME, isSink = true,
        )
        Log.i(TAG, "healed: ${lineNumbers.size} own line(s) of \"$raceLabel\" up to $since were unconfirmed but the web app holds them")
    }

    private suspend fun backfillRelayAck(sourceDeviceId: String, sourceRaceLabel: String, since: Long) {
        if (since <= 0) return
        val lineNumbers = muleRepository.unsyncedPulledLineNumbersUpTo(sourceDeviceId, sourceRaceLabel, since)
        if (lineNumbers.isEmpty()) return
        muleRepository.markRelayedRecordsSynced(sourceDeviceId, sourceRaceLabel, lineNumbers, WEB_APP_WIFI_TARGET_NAME)
        Log.i(TAG, "healed: ${lineNumbers.size} relayed line(s) of \"$sourceRaceLabel\" up to $since were unconfirmed but the web app holds them")
    }

    // One page of this phone's own history past [since], lowest lines first (the query is ORDER BY lineNumber),
    // at most LocalServerTuning.HISTORY_PAGE_RECORDS. The web app resumes from the highest line it got, so the
    // rest arrives on its next request. Shared by /history and /wait.
    private suspend fun historyReply(raceLabel: String, since: Long): LocalSyncPullResponse {
        val race = raceRepository.getRaceByLabel(raceLabel) ?: return LocalSyncPullResponse(emptyList(), more = false)
        return dataTransfers.whileActive("Web app (WiFi): reading history") {
            backfillOwnRaceAck(race.id, raceLabel, since)
            val rows = raceRepository.getHistorySinceLineNumber(race.id, since)
            val records = rows.take(LocalServerTuning.HISTORY_PAGE_RECORDS)
                .map { it.toSyncRecord(race.timeModeStartedAtMillis) }
            recordServed("own|$raceLabel", records.map { it.lineNumber })
            LocalSyncPullResponse(records, more = rows.size > LocalServerTuning.HISTORY_PAGE_RECORDS)
        }
    }

    // Counts [lineNumbers] of a history reply against what was served before on [key], then moves the mark.
    private fun recordServed(key: String, lineNumbers: List<Long>) {
        if (lineNumbers.isEmpty()) return
        val before = servedHigh[key] ?: 0L
        val fresh = if (before == 0L) lineNumbers.size else lineNumbers.count { it > before }
        servedHigh.merge(key, lineNumbers.max(), ::maxOf)
        dataTransfers.record(DataChannel.WIFI, lineNumbers.size, fresh)
    }

    // Same "active race" resolution PeripheralSyncService's own servingState tracks — see
    // SettingsRepository.activeRaceId's own doc. Re-read on every request rather than cached,
    // since this server's own request rate is far lower than BLE's hot path ever was.
    private suspend fun activeRace(): RaceEntity? =
        settingsRepository.activeRaceId.first()?.let { raceRepository.getRace(it) }

    /** The token every gated route expects right now — derived from the CURRENT device name on each
     *  request, so renaming the phone takes effect at once (see [localPairingTokenFor]). */
    private suspend fun currentToken(): String = localPairingTokenFor(settingsRepository.getOrCreateDeviceName())

    /** Starts the server on [LOCAL_SERVER_PORT], gated by [currentToken]. No-op if already running. */
    fun start() {
        if (server != null) return
        server = embeddedServer(CIO, port = LOCAL_SERVER_PORT, host = "0.0.0.0") {
            install(ContentNegotiation) {
                json(Json { ignoreUnknownKeys = true })
            }
            routing {
                get("/") { call.respondBridgePage() }
                get("/bridge.html") { call.respondBridgePage() }

                get("/api/local/ping") {
                    call.respond(
                        LocalPingResponse(
                            ok = true,
                            deviceName = settingsRepository.getOrCreateDeviceName(),
                            deviceId = settingsRepository.getOrCreateDeviceId(),
                        ),
                    )
                }

                get("/api/local/pair") {
                    if (!call.requireLocalToken(currentToken())) return@get
                    wifiWebAppStatusRepository.recordSeen()
                    val deviceName = settingsRepository.getOrCreateDeviceName()
                    call.respond(PairingInfo(token = currentToken(), address = null, port = LOCAL_SERVER_PORT, mdnsName = deviceName))
                }

                get("/api/local/status") {
                    if (!call.requireLocalToken(currentToken())) return@get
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
                            progressVector = race
                                ?.let { progressRepository.heldFor(it.id, it.label) }
                                ?.let { progressRepository.vectorTextFor(it.raceId) }
                                .orEmpty(),
                            announcedRaces = announcedRaceRepository.lastWifiAnnouncement.value
                                .map { LocalAnnouncedRace(it.raceLabel, it.raceName, it.raceDate) },
                        ),
                    )
                }

                get("/api/local/{raceLabel}/history") {
                    if (!call.requireLocalToken(currentToken())) return@get
                    wifiWebAppStatusRepository.recordSeen()
                    val raceLabel = call.parameters["raceLabel"].orEmpty()
                    val since = call.request.queryParameters["since"]?.toLongOrNull() ?: 0L
                    call.respond(historyReply(raceLabel, since))
                }

                // Like /history, but when nothing past `since` has been written yet the request is held open
                // (up to `holdMs`, clamped) and answered the moment a line is, so the web app hears of a bib
                // closed on a Close phone straight away instead of at its next poll. The reply is a history
                // reply, so the new records arrive in it with no further request. An empty reply is just the
                // hold running out: the web app asks again. Older phone builds have no such route (404), which
                // is how the web app knows to keep polling.
                get("/api/local/{raceLabel}/wait") {
                    if (!call.requireLocalToken(currentToken())) return@get
                    wifiWebAppStatusRepository.recordSeen()
                    val raceLabel = call.parameters["raceLabel"].orEmpty()
                    val since = call.request.queryParameters["since"]?.toLongOrNull() ?: 0L
                    val holdMs = clampWaitHoldMs(call.request.queryParameters["holdMs"]?.toLongOrNull())
                    val race = raceRepository.getRaceByLabel(raceLabel)
                    if (race != null) waitForNewLines(raceRepository.observeMaxLineNumber(race.id), since, holdMs)
                    wifiWebAppStatusRepository.recordSeen() // the hold can be long: the web app is still there
                    call.respond(historyReply(raceLabel, since))
                }

                get("/api/local/relay/manifest") {
                    if (!call.requireLocalToken(currentToken())) return@get
                    wifiWebAppStatusRepository.recordSeen()
                    val entries = muleRepository.sourceSummaries.first().map {
                        RelayManifestEntry(
                            it.sourceDeviceId, it.deviceName, it.sourceRaceLabel, it.lastLineNumber,
                            progressVector = muleRepository.peerProgressVector(it.sourceDeviceId, it.sourceRaceLabel),
                        )
                    }
                    call.respond(LocalRelayManifestResponse(entries))
                }

                get("/api/local/relay/history") {
                    if (!call.requireLocalToken(currentToken())) return@get
                    wifiWebAppStatusRepository.recordSeen()
                    val sourceDeviceId = call.request.queryParameters["sourceDeviceId"].orEmpty()
                    val sourceRaceLabel = call.request.queryParameters["sourceRaceLabel"].orEmpty()
                    val since = call.request.queryParameters["since"]?.toLongOrNull() ?: 0L
                    dataTransfers.whileActive("Web app (WiFi): reading relayed history") {
                        backfillRelayAck(sourceDeviceId, sourceRaceLabel, since)
                        val page = historyPage(
                            muleRepository.relayedRecordsSince(sourceDeviceId, sourceRaceLabel, since),
                            LocalServerTuning.HISTORY_PAGE_RECORDS,
                        )
                        recordServed("relay|$sourceDeviceId|$sourceRaceLabel", page.records.map { it.lineNumber })
                        call.respond(page)
                    }
                }

                post("/api/local/relay/ack") {
                    if (!call.requireLocalToken(currentToken())) return@post
                    wifiWebAppStatusRepository.recordPush()
                    val body = call.receive<LocalRelayAckRequest>()
                    muleRepository.markRelayedRecordsSynced(
                        body.sourceDeviceId, body.sourceRaceLabel, body.lineNumbers, WEB_APP_WIFI_TARGET_NAME,
                    )
                    call.respond(HttpStatusCode.OK)
                }

                post("/api/local/announce-race") {
                    if (!call.requireLocalToken(currentToken())) return@post
                    wifiWebAppStatusRepository.recordSeen()
                    val body = call.receive<LocalAnnounceRaceRequest>()
                    val now = formatServerTimestamp(AppClock.nowMillis())
                    announcedRaceRepository.replace(
                        body.races.map { AvailableRace(it.raceLabel, it.raceName, it.raceDate, now) },
                        AnnouncementSource.WEB_APP_WIFI,
                    )
                    call.respond(HttpStatusCode.OK)
                }

                post("/api/local/{raceLabel}") {
                    if (!call.requireLocalToken(currentToken())) return@post
                    wifiWebAppStatusRepository.recordSeen()
                    val raceLabel = call.parameters["raceLabel"].orEmpty()
                    val body = call.receive<LocalSyncPushRequest>()
                    dataTransfers.whileActive("Web app (WiFi): receiving ${body.records.size} records") {
                        var stored = 0
                        val added = muleRepository.storeRecordsFromLocalPush(raceLabel, body.deviceName, body.records) { stored = it }
                        dataTransfers.record(DataChannel.WIFI, body.records.size, stored)
                        call.respond(LocalSyncPushResponse(added))
                    }
                }

                post("/api/local/{raceLabel}/ack") {
                    if (!call.requireLocalToken(currentToken())) return@post
                    wifiWebAppStatusRepository.recordPush()
                    val raceLabel = call.parameters["raceLabel"].orEmpty()
                    val body = call.receive<LocalAckRequest>()
                    val race = raceRepository.getRaceByLabel(raceLabel)
                    if (race != null && body.lineNumbers.isNotEmpty()) {
                        // As the Bluetooth ack does: without this the line's own "synced" mark was never
                        // set, so the phone's unsynced count never cleared for what the web app took.
                        raceRepository.markHistorySyncedByLineNumber(race.id, body.lineNumbers)
                        raceRepository.recordLineSyncs(
                            race.id, body.lineNumbers,
                            targetId = WEB_APP_WIFI_TARGET_ID, targetName = WEB_APP_WIFI_TARGET_NAME, isSink = true,
                        )
                    }
                    call.respond(HttpStatusCode.OK)
                }

                post("/api/local/relay/progress") {
                    if (!call.requireLocalToken(currentToken())) return@post
                    wifiWebAppStatusRepository.recordSeen()
                    val payload = call.receive<LocalProgressRequest>().payload
                    val targetDeviceId = payload.targetDeviceId
                    if (targetDeviceId == null) {
                        call.respond(HttpStatusCode.BadRequest, LocalErrorResponse("Relay progress needs a targetDeviceId"))
                        return@post
                    }
                    val offered = payload.pages.sumOf { it.records.size }
                    dataTransfers.whileActive("Web app (WiFi): receiving $offered progress records to relay") {
                        // New = beyond what this Mule last knew the target to hold; the rest is a repeat
                        // the web app should have left out (it pages from the manifest's vector).
                        val known = muleRepository.peerProgressVectorFor(targetDeviceId)
                        val fresh = if (known == null) offered else pagesNotYetHeld(payload.pages, known).sumOf { it.records.size }
                        progressRepository.cacheTargetedProgress(targetDeviceId, payload)
                        recordAdoptionOnBehalf(payload)
                        dataTransfers.record(DataChannel.WIFI, offered, fresh)
                        call.respond(HttpStatusCode.OK)
                    }
                }

                post("/api/local/{raceLabel}/progress") {
                    if (!call.requireLocalToken(currentToken())) return@post
                    wifiWebAppStatusRepository.recordSeen()
                    val raceLabel = call.parameters["raceLabel"].orEmpty()
                    val payload = call.receive<LocalProgressRequest>().payload
                    val offered = payload.pages.sumOf { it.records.size }
                    dataTransfers.whileActive("Web app (WiFi): receiving $offered progress records") {
                        val race = raceRepository.getRaceByLabel(raceLabel)
                        // The same decision PeripheralSyncService.handleProgressPayload makes for an envelope
                        // written over Bluetooth: addressed at another device -> cache it to forward on; naming
                        // this device and a different race -> adopt that race identity first, so the pages in
                        // this same envelope land under it.
                        when (val route = routeProgressPayload(payload, settingsRepository.getOrCreateDeviceId(), race?.label)) {
                            is LocalProgressRoute.Forward -> {
                                progressRepository.cacheTargetedProgress(route.targetDeviceId, payload)
                                recordAdoptionOnBehalf(payload)
                            }
                            is LocalProgressRoute.Own -> if (race != null) {
                                var effectiveLabel = raceLabel
                                if (route.adoptInto != null) {
                                    runCatching { raceRepository.adoptRaceIdentity(race.id, route.adoptInto) }
                                        .onSuccess { effectiveLabel = route.adoptInto }
                                        .onFailure { Log.w(TAG, "adoption failed: raceId=${race.id} adoptInto=${route.adoptInto}", it) }
                                }
                                // An adoption-only envelope (nothing held yet for the target race) carries no pages.
                                if (payload.pages.isNotEmpty()) {
                                    val outcome = progressRepository.receivePages(race.id, effectiveLabel, payload.pages)
                                    dataTransfers.record(DataChannel.WIFI, offered, outcome.applied)
                                }
                            }
                        }
                        call.respond(HttpStatusCode.OK)
                    }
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
        // The web app as a sink: a human-readable "synced to" label shown in Race History plus an
        // id that is stable across a phone's sessions.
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

/** The hold the web app asked for on a "wait" request, kept inside [LocalServerTuning]'s bounds; the default
 *  when it did not say (or sent something unreadable). */
internal fun clampWaitHoldMs(requested: Long?): Long =
    (requested ?: LocalServerTuning.WAIT_DEFAULT_HOLD_MS)
        .coerceIn(LocalServerTuning.WAIT_MIN_HOLD_MS, LocalServerTuning.WAIT_MAX_HOLD_MS)

/** Suspends until [maxLine] reports a line number above [since] or [holdMs] runs out. True when there is
 *  something new (including at once, when the race is already ahead of [since] — the flow emits its current
 *  value first), false on timeout. The held half of the "wait" route, apart from the HTTP so it can be tested. */
internal suspend fun waitForNewLines(maxLine: Flow<Long?>, since: Long, holdMs: Long): Boolean =
    withTimeoutOrNull(holdMs) { maxLine.first { (it ?: 0L) > since } } != null
