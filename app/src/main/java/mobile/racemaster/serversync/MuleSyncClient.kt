package mobile.racemaster.serversync

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.plugins.timeout
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import mobile.racemaster.appupdate.AppUpdateTuning
import mobile.racemaster.clocksync.AppClock
import mobile.racemaster.clocksync.ClockSample
import mobile.racemaster.help.VersionNotes
import mobile.racemaster.progress.ProgressPage
import mobile.racemaster.mule.SyncRecord
import mobile.racemaster.serverstatus.ServerStatusRepository
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.GZIPOutputStream

@Serializable
data class LoginRequest(val username: String, val password: String)

@Serializable
data class LoginResponse(val token: String, val username: String, val isAdmin: Boolean)

// Identical to SyncRecord except `timestamp` is formatted as "yyyy/MM/dd HH:mm:ss" (the
// device's own local time) rather than sent as a raw epoch value under the wire name
// SyncRecord.timestampMillis carries — purely a server-side display convenience, requested
// once the server started surfacing this field to humans (renamed from timestampMillis to
// timestamp for the same reason: it's a formatted string here, not a millis count, and the
// old name was misleading on this side of the wire). The BLE wire (SyncRecord itself, between
// phones/mules) keeps both the raw Long and the timestampMillis name: an unambiguous instant
// every device can safely reconstruct elapsed times from, which a formatted string isn't
// (especially once devices in different time zones are involved).
@Serializable
private data class ServerSyncRecord(
    val action: String,
    val bibNumber: Int?,
    val splitTime: Int?,
    val splitNumber: Int?,
    val lineNumber: Long,
    val refLineNumber: Long? = null,
    val note: String?,
    val timestamp: String,
)

private fun SyncRecord.toServerSyncRecord() = ServerSyncRecord(
    action = action,
    bibNumber = bibNumber,
    splitTime = splitTime,
    splitNumber = splitNumber,
    lineNumber = lineNumber,
    refLineNumber = refLineNumber,
    note = note,
    timestamp = formatServerTimestamp(timestampMillis),
)

// The exact "yyyy/MM/dd HH:mm:ss" (device-local) form every record's timestamp is stored in
// server-side — also what racemaster's GET .../generations reports a generation as, so a
// generation this device holds compares equal only when formatted exactly this way.
internal fun formatServerTimestamp(timestampMillis: Long): String =
    SimpleDateFormat("yyyy/MM/dd HH:mm:ss", Locale.getDefault()).format(Date(timestampMillis))

// Body for POST .../mobile — one flat, chronological line array per device (deviceName ->
// lines), mirroring the server's own one-JSON-file-per-device storage exactly. A single
// request can still carry more than one device's lines at once (a Mule pushing data pulled
// from several nearby phones for the same race), just grouped by device instead of by
// Bibs/Time category — see SyncRecord's own doc for why category no longer needs a separate
// list (lineLabel's B/T prefix already carries it) and device no longer needs repeating per
// line (this map's key already does).
@Serializable
private data class MobileSyncPayload(
    val devices: Map<String, List<ServerSyncRecord>>,
    // Device names whose lines come straight from that device — see pushRecords' own doc.
    val authoritative: List<String> = emptyList(),
)

// Only `added` is ever actually read (see MuleRepository.pushToServer) — the rest of what the
// server's own reply shape happens to include (`ok`/`received`/`version`, or anything else) is
// deliberately not modelled here at all, rather than declared as required fields kotlinx.serialization
// then demands be present. A production server running an older/different build than this
// exact endpoint's current shape (confirmed in the field: a response missing `version`) would
// otherwise throw a MissingFieldException and surface as a baffling "Push failed" to the
// operator over something that was never actually a real failure. `added` itself defaults to 0
// as a last-resort fallback rather than failing outright even if the server one day drops it
// too — worst case, a genuinely new push briefly under-reports "0 new records" instead of
// crashing.
@Serializable
data class MobileSyncResponse(
    val added: Int = 0,
    // Device names whose records the server refused as an older or deleted generation (see
    // racemaster's server/mobile.js classifyPush) — the caller drops its stale relayed copy.
    val superseded: List<String> = emptyList(),
)

@Serializable
data class PingResponseBody(
    val ok: Boolean = false,
    // The server's clock as it handled the ping, ms since the epoch: the app's time reference (see clocksync/). Absent from an older server.
    val nowMs: Long? = null,
)

@Serializable
private data class ErrorResponseBody(val error: String = "")

@Serializable
data class AdoptionResponse(val raceLabel: String? = null)

@Serializable
private data class AdoptionRequest(val deviceName: String, val raceLabel: String)

// Thrown by every request below in place of Ktor's own non-2xx handling, which turned out not
// to be a safe thing to lean on at all: `login`, `getSyncStatus`, and `pushRecords` used to rely
// on this client's default `expectSuccess` to throw on a non-2xx response and never explicitly
// checked the status themselves — but confirmed live (the same way getProgress's own 404 bug
// below was confirmed), that default does *not* reliably throw here. A 401 from `pushRecords`
// decoded its `{"error": "Unauthorised"}` body straight into `MobileSyncResponse(added = 0)`
// (every field of which defaults) — a clean, exception-free "0 new records" result, exactly as
// if the push had genuinely succeeded with nothing new to send. That's the actual root cause a
// "server push broken" field report traced back to here: a local dev server's sessions.txt got
// rebuilt out from under four already-logged-in phones, invalidating their saved tokens, and
// every subsequent push silently no-op'd instead of failing — no exception for
// MuleSyncEngine.pushIfNeeded's runCatching to catch, so no "Push failed" message ever appeared
// anywhere, and the affected records just stayed permanently unsynced with nothing to explain
// why. Every call below now checks `response.status` itself (via [checkSuccess]) instead of
// trusting the client's implicit behavior, so a real failure is always a real, typed exception —
// see [MuleRepository.pushToServer] for how the 401/403 case specifically now gets a chance to
// recover on its own via [statusCode].
class ServerRequestException(val statusCode: Int, message: String) : Exception(message)

private suspend fun checkSuccess(response: HttpResponse) {
    if (response.status.isSuccess()) return
    val serverMessage = runCatching { response.body<ErrorResponseBody>().error }.getOrNull()?.takeIf { it.isNotBlank() }
    throw ServerRequestException(response.status.value, serverMessage ?: response.status.toString())
}

// Response for GET .../progress — see MuleSyncClient.getProgressPages' own doc: one page-set of the
// race's per-author progress logs, and whether more remain beyond it.
@Serializable
data class ProgressPagesResponse(
    val pages: List<ProgressPage> = emptyList(),
    val more: Boolean = false,
)

// One entry from GET /api/mobile/races?maxAgeDays=N — see MuleSyncClient.getAvailableRaces' own
// doc. Deliberately lean (no devices/lines/recordCount) — this is the setup-time server-race-scan
// a phone with restricted mobile data runs, not the Mobile Files page's own heavier listing.
@Serializable
data class AvailableRace(
    val raceLabel: String = "",
    val raceName: String = "",
    val raceDate: String = "",
    val generatedAt: String = "",
)

// One published build from GET /api/app/latest. `builds` has an entry for each of "debug" and "release", null when
// the server has not published that variant (the server never substitutes the other one).
@Serializable
data class AppBuildInfo(val versionName: String, val versionCode: Int, val size: Long, val sha256: String)

@Serializable
data class AppLatestResponse(val builds: Map<String, AppBuildInfo?> = emptyMap())

// GET /api/app/whats-new: the notes for the versions after the one asked about. fromKnown false means that version has no
// entry of its own in the server's notes (older than they go back), so the list may not start where this phone left off.
@Serializable
data class AppWhatsNewResponse(val entries: List<VersionNotes> = emptyList(), val fromKnown: Boolean = true)

/** Outcome of a [MuleSyncClient.ping] call, kept separate from the interpretation of what it
 *  *means* (see ServerStatusRepository) — this just reports what happened on the wire. */
sealed interface PingOutcome {
    /** Got an HTTP response at all — [statusCode] may still be non-200, and [okField] is
     *  null if the body wasn't 200 or couldn't be parsed as `{"ok": ...}`. */
    data class Responded(
        val statusCode: Int,
        val okField: Boolean?,
        /** A usable measurement of the server's clock from this exchange, or null (older server, or not a clean 200). */
        val clockSample: ClockSample? = null,
    ) : PingOutcome

    /** No response reached us at all — DNS failure, connection refused, timeout, etc. */
    data object Unreachable : PingOutcome
}

/** HTTP client for the racemaster server's existing bearer-token API, plus the new
 *  mobile-append endpoint this feature adds server-side. OkHttp, not the legacy Ktor `Android`
 *  engine (HttpURLConnection-backed) that engine used to use: that engine's cancellation cleanup
 *  runs inline, synchronously, on whatever thread calls `Job.cancel()` — which crashed the app
 *  with a NetworkOnMainThreadException whenever [ServerStatusRepository.startPolling]'s
 *  `collectLatest` cancelled an in-flight ping/checkAuth call exactly as the operator saved a
 *  new server URL on Setup Server (confirmed in the field: "attempting the log-in crashes the
 *  app"). OkHttp runs every call, including its own cancellation teardown, on its own internal
 *  dispatcher thread pool regardless of which thread calls cancel(), so this can't happen. */
class MuleSyncClient {
    // Built lazily, and never on the main thread: constructing a Ktor client with the OkHttp engine loads a lot of classes and, on
    // a slow phone, took ~2 s of the main thread inside the first frame (measured on mighty-bunting, 2026-12-14: that stall was
    // part of a cold start long enough to make a service miss Android's 10 s startForeground() deadline and crash the app).
    // DefaultAppContainer.warmUpInBackground builds it ahead of first use; [http] covers any caller that gets here first.
    private val client: HttpClient by lazy {
        HttpClient(OkHttp) {
            install(ContentNegotiation) {
                json(Json { ignoreUnknownKeys = true })
            }
            // No limits by default (every field null = none); only downloadApk sets a request timeout of its own.
            install(HttpTimeout)
        }
    }

    /** Builds the client now, for a caller that is already off the main thread. */
    fun warmUp() {
        client
    }

    /** The shared client, constructed on an IO thread if nothing has built it yet. */
    private suspend fun http(): HttpClient = withContext(Dispatchers.IO) { client }

    suspend fun login(baseUrl: String, username: String, password: String): LoginResponse {
        val response = http().post("${baseUrl.trimEnd('/')}/api/auth/login") {
            expectSuccess = false
            contentType(ContentType.Application.Json)
            setBody(LoginRequest(username, password))
        }
        checkSuccess(response)
        return response.body()
    }

    /** What the server has published for each build type (GET /api/app/latest). Throws [ServerRequestException] on any failure. */
    suspend fun getAppLatest(baseUrl: String, token: String): AppLatestResponse {
        val response = http().get("${baseUrl.trimEnd('/')}/api/app/latest") {
            expectSuccess = false
            bearerAuth(token)
        }
        checkSuccess(response)
        return response.body()
    }

    /** The release notes for the versions after [fromVersion] (up to [toVersion], default the newest), or null when the
     *  server has published no notes at all (404): the caller then says so rather than showing an empty list as if nothing changed. */
    suspend fun getAppWhatsNew(baseUrl: String, token: String, fromVersion: String, toVersion: String? = null): AppWhatsNewResponse? {
        val response = http().get("${baseUrl.trimEnd('/')}/api/app/whats-new") {
            expectSuccess = false
            bearerAuth(token)
            parameter("from", fromVersion)
            if (toVersion != null) parameter("to", toVersion)
        }
        if (response.status.value == 404) return null
        checkSuccess(response)
        return response.body()
    }

    /**
     * Streams the published [variant] APK to [target], reporting the byte count so far through [onProgress]. It is written to
     * "<target>.part" and renamed to [target] only once its size and SHA-256 both equal what the server announced in
     * GET /api/app/latest ([expectedSize], [expectedSha256]); a file that does not match is deleted and an [IOException]
     * thrown, so [target] only ever exists as a complete, verified download.
     */
    suspend fun downloadApk(
        baseUrl: String, token: String, variant: String, target: File,
        expectedSize: Long, expectedSha256: String, onProgress: (Long) -> Unit,
    ) {
        val part = File(target.parentFile, target.name + ".part")
        target.parentFile?.mkdirs()
        part.delete()
        target.delete()
        try {
            http().prepareGet("${baseUrl.trimEnd('/')}/api/app/download/${encodePathSegment(variant)}") {
                expectSuccess = false
                bearerAuth(token)
                timeout { requestTimeoutMillis = AppUpdateTuning.DOWNLOAD_TIMEOUT.inWholeMilliseconds }
            }.execute { response ->
                checkSuccess(response)
                val channel = response.bodyAsChannel()
                val digest = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                var reported = 0L
                withContext(Dispatchers.IO) {
                    part.outputStream().use { out ->
                        while (true) {
                            val n = channel.readAvailable(buffer, 0, buffer.size)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                            digest.update(buffer, 0, n)
                            total += n
                            if (total - reported >= AppUpdateTuning.PROGRESS_STEP_BYTES) { reported = total; onProgress(total) }
                        }
                    }
                }
                onProgress(total)
                val sha = digest.digest().joinToString("") { "%02x".format(it) }
                if (total != expectedSize) throw IOException("Downloaded $total bytes but the server announced $expectedSize")
                if (!sha.equals(expectedSha256, ignoreCase = true)) throw IOException("Downloaded file's checksum does not match the server's")
            }
            if (!part.renameTo(target)) throw IOException("Could not save the download")
        } finally {
            part.delete()
        }
    }

    // No auth, and expectSuccess is scoped to just this call the same way every other request in
    // this client now is (see [ServerRequestException]'s own doc for why none of them can lean
    // on the client's own default anymore) — a ping needs to inspect *any* status code it gets
    // back, including error ones, to tell "reachable but not actually a Racemaster server" (a
    // non-200, or a 200 with the wrong body shape) apart from "unreachable at all", rather than
    // throwing on the non-200 case the way [checkSuccess] deliberately does everywhere else.
    suspend fun ping(baseUrl: String): PingOutcome =
        try {
            // Monotonic instants either side of the request, for the clock sample (see ClockSample).
            val sentAt = AppClock.monotonicMillis()
            val response = http().get("${baseUrl.trimEnd('/')}/api/ping") {
                expectSuccess = false
            }
            val receivedAt = AppClock.monotonicMillis()
            val statusCode = response.status.value
            val body = if (statusCode == 200) runCatching { response.body<PingResponseBody>() }.getOrNull() else null
            val sample = body?.nowMs?.let { ClockSample(it, sentAt, receivedAt) }
            PingOutcome.Responded(statusCode, body?.ok, sample)
        } catch (_: Exception) {
            PingOutcome.Unreachable
        }

    // Cheap authenticated probe used only to tell whether [token] itself is still accepted by
    // the server — ServerStatusRepository's own doc for why the AppBanner needs this apart from
    // plain reachability at all (ServerStatus.UNAUTHORIZED). GET /api/mobile/status (see
    // server/routes/mobile.js) needs nothing more than a valid bearer token to succeed and costs
    // one fs.statSync per already-stored device file (see that route's own doc) — deliberately
    // not getSyncStatus/pushRecords themselves, which both need a real race label this device
    // may not even have one for yet. The response body (the Mobile Files listing, limited to
    // the last day's races below) is never read, only the status code.
    //
    // Returns null — "inconclusive", not "rejected" — for anything other than a clean 2xx or a
    // clean 401/403, network failures included (unlike every other call in this client, this one
    // is expected to run continuously in the background every few seconds; a transient timeout
    // here must never itself be misreported as "logged out" — see interpretServerStatus's own
    // doc for how the null case is handled).
    suspend fun checkAuth(baseUrl: String, token: String): Boolean? {
        val response = try {
            http().get("${baseUrl.trimEnd('/')}/api/mobile/status") {
                expectSuccess = false
                bearerAuth(token)
                // Only the status code is read; this asks the server for just the last day's races rather than the
                // account's whole listing (a server that does not know the parameter ignores it).
                parameter("maxAgeDays", 1)
            }
        } catch (_: Exception) {
            return null
        }
        return when {
            response.status.isSuccess() -> true
            response.status.value == 401 || response.status.value == 403 -> false
            else -> null
        }
    }

    // What the server already has stored, per device, for this race — call before pushing so
    // only the lineNumber delta needs to be sent (see MuleRepository.pushToServer). A device
    // absent from the response means the server has nothing for it yet (treat as 0).
    suspend fun getSyncStatus(baseUrl: String, token: String, raceLabel: String): Map<String, Long> {
        val response = http().get("${baseUrl.trimEnd('/')}/api/mobile/${encodePathSegment(raceLabel)}/status") {
            expectSuccess = false
            bearerAuth(token)
        }
        checkSuccess(response)
        return response.body()
    }

    // Which generation of each device's history the server holds for this race — device name to
    // that generation's NewRace timestamp (see formatServerTimestamp), null for a file with no
    // NewRace. See MuleRepository.pushToServer for why the line cursor from getSyncStatus alone
    // isn't enough.
    suspend fun getGenerations(baseUrl: String, token: String, raceLabel: String): Map<String, String?> {
        val response = http().get("${baseUrl.trimEnd('/')}/api/mobile/${encodePathSegment(raceLabel)}/generations") {
            expectSuccess = false
            bearerAuth(token)
        }
        checkSuccess(response)
        return response.body()
    }

    // The response's `added` count (genuinely new rows, not the full send size) is what
    // should be shown to the operator. [raceLabel] scopes the push to
    // `mobile/<user>/<raceLabel>/` on the server — the race's own name as recorded on the phone.
    // [authoritative]: device names whose lines come straight from that device (this phone's own
    // race) — the server then lets a changed generation from it replace what's stored even when
    // older (see racemaster's server/mobile.js classifyPush); a relayed copy stays subject to
    // the "newer generation wins" rule.
    suspend fun pushRecords(
        baseUrl: String,
        token: String,
        raceLabel: String,
        devices: Map<String, List<SyncRecord>>,
        authoritative: List<String> = emptyList(),
    ): MobileSyncResponse {
        val payload = MobileSyncPayload(devices.mapValues { (_, records) -> records.map { it.toServerSyncRecord() } }, authoritative)
        val json = withContext(Dispatchers.Default) { wireJson.encodeToString(MobileSyncPayload.serializer(), payload).toByteArray(Charsets.UTF_8) }
        val response = postJson("${baseUrl.trimEnd('/')}/api/mobile/${encodePathSegment(raceLabel)}", token, json)
        checkSuccess(response)
        return response.body()
    }

    // True once a server has refused a gzipped body (an older racemaster server that predates request
    // decompression answers 400/415): from then on this process sends plain JSON, as before.
    @Volatile private var gzipRefused = false

    // POSTs [json] to [url], gzipped when it is big enough to be worth it — a device's history push can be a couple of
    // megabytes of very repetitive JSON, which is the bulk of what this app sends over mobile data. A server that can't
    // read the gzipped body is detected by its 400/415 and the same request is resent plain (and remembered).
    // Responses need nothing here: OkHttp asks for gzip on every request and inflates the reply itself.
    internal suspend fun postJson(url: String, token: String, json: ByteArray): HttpResponse {
        val zipped = if (!gzipRefused && json.size >= GZIP_MIN_BYTES) withContext(Dispatchers.Default) { gzip(json) } else null
        val response = http().post(url) {
            expectSuccess = false
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            if (zipped != null) header(HttpHeaders.ContentEncoding, "gzip")
            setBody(zipped ?: json)
        }
        if (zipped == null || (response.status.value != 400 && response.status.value != 415)) return response
        gzipRefused = true
        return http().post(url) {
            expectSuccess = false
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody(json)
        }
    }

    // Fetches race-wide progress directly from the server, bypassing Bluetooth entirely — the
    // HTTP twin of the racemaster web app's own BLE delivery (PeripheralSyncService's
    // PROGRESS_CHARACTERISTIC_UUID handling). Bearer-authed, like getSyncStatus/pushRecords.
    // [since] is the caller's own progress-log vector text (see docs/progress-log.md; "" for none):
    // the server answers with the next page of whatever that vector lacks and says whether more
    // remain, so the caller loops, re-sending its advanced vector, until it does not — a dropped
    // request costs one page, never the whole file.
    //
    // Returns null for a 404 (server/routes/mobile.js's GET .../progress: "No progress recorded
    // for this race yet") — the ordinary, expected outcome for the overwhelming majority of
    // races, which never have a Progress tab entry pushed for them at all. expectSuccess is
    // turned off and the status checked explicitly here, rather than trusting this client's own
    // default expectSuccess to throw on it (confirmed live: it doesn't — a 404's
    // {"error": "..."} body was silently decoding into an all-default response instead, which was
    // then stored as if it were genuine empty progress data, cluttering the Races page with a
    // spurious entry for every race that simply never had one pushed).
    suspend fun getProgressPages(baseUrl: String, token: String, raceLabel: String, since: String): ProgressPagesResponse? {
        val response = http().get("${baseUrl.trimEnd('/')}/api/mobile/${encodePathSegment(raceLabel)}/progress") {
            expectSuccess = false
            bearerAuth(token)
            parameter("since", since)
        }
        return if (response.status.isSuccess()) response.body() else null
    }

    // Whether [deviceName], pushing under [raceLabel] (typically a phone's arbitrary initial race
    // name), has been adopted by the web app into a real race — racemaster's
    // GET /api/mobile/:raceLabel/adoption/:deviceName, looked up in the caller's own login folder
    // (so a mule asking on a Bluetooth-only peer's behalf finds the marker in the same folder it
    // pushes that peer's records to). The true race label, or null if not adopted / not reachable.
    suspend fun getAdoption(baseUrl: String, token: String, raceLabel: String, deviceName: String): String? {
        val response = http().get(
            "${baseUrl.trimEnd('/')}/api/mobile/${encodePathSegment(raceLabel)}/adoption/${encodePathSegment(deviceName)}",
        ) {
            expectSuccess = false
            bearerAuth(token)
        }
        if (!response.status.isSuccess()) return null
        return response.body<AdoptionResponse>().raceLabel?.takeIf { it.isNotBlank() }
    }

    // A mule writing an adoption marker into its own login folder on behalf of a web app that
    // reached it over Bluetooth but can't reach the server itself — see
    // PeripheralSyncService.handleProgressPayload.
    suspend fun postAdoption(baseUrl: String, token: String, fromRaceLabel: String, deviceName: String, targetRaceLabel: String) {
        val response = http().post("${baseUrl.trimEnd('/')}/api/mobile/${encodePathSegment(fromRaceLabel)}/adoptions") {
            expectSuccess = false
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody(AdoptionRequest(deviceName, targetRaceLabel))
        }
        checkSuccess(response)
    }

    // The mobile app's own setup-time server-race-scan (SetupRaceScreen/SetupRaceViewModel) —
    // races this owner has progress.json for, whose generatedAt is within [maxAgeDays], leanest
    // shape available (no devices/lines/recordCount — see AvailableRace's own doc and TODO.md's
    // phase-2 correction on why this needed to be server-side filtered rather than downloading
    // GET /api/mobile's full listing just to filter it client-side). Empty list (not an
    // exception) for a genuinely empty result — 404 never applies here, an empty list is a valid,
    // ordinary answer ("nothing recent"), unlike getProgress's single-race 404.
    suspend fun getAvailableRaces(baseUrl: String, token: String, maxAgeDays: Int): List<AvailableRace> {
        val response = http().get("${baseUrl.trimEnd('/')}/api/mobile/races") {
            expectSuccess = false
            bearerAuth(token)
            parameter("maxAgeDays", maxAgeDays)
        }
        checkSuccess(response)
        return response.body()
    }

    fun close() {
        client.close()
    }
}

// A body smaller than this isn't worth compressing.
internal const val GZIP_MIN_BYTES = 1024

// The same JSON settings the client's ContentNegotiation uses, for the one body that is encoded by hand (see postJson).
private val wireJson = Json { ignoreUnknownKeys = true }

internal fun gzip(bytes: ByteArray): ByteArray {
    val out = ByteArrayOutputStream(bytes.size / 4 + 64)
    GZIPOutputStream(out).use { it.write(bytes) }
    return out.toByteArray()
}

// Plain CPU-bound string encoding, not I/O — pulled out of the suspend functions above since
// IntelliJ's coroutines inspection otherwise flags any java.net.* call written directly
// inside a `suspend fun` as a possibly-blocking call, regardless of what it actually does.
private fun encodePathSegment(value: String): String = URLEncoder.encode(value, "UTF-8")
