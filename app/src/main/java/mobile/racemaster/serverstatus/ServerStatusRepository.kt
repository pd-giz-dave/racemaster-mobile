package mobile.racemaster.serverstatus

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import mobile.racemaster.serversync.MuleSyncClient
import mobile.racemaster.clocksync.AppClock
import mobile.racemaster.serversync.PingOutcome
import kotlin.time.Duration.Companion.milliseconds

// PAUSED is never produced by interpretPingOutcome/interpretServerStatus/checkNow below — those
// only report raw reachability (+ auth). The poll loop in startPolling sets it itself while the
// operator has deliberately turned server sync off, and then makes no request at all (the SIMs in
// the fleet are on capped mobile data); turning sync back on polls straight away.
//
// UNAUTHORIZED and NOT_LOGGED_IN both sit between ONLINE and OFFLINE/INVALID: the server itself
// is confirmed up and genuinely a Racemaster server (ping alone already says so), but this
// device's own saved login isn't accepted — a real, previously-invisible field state (see
// MuleSyncClient.ServerRequestException's own doc for the "server push broken" report this
// traces back to): every push attempt was quietly no-op'ing while the banner still read a plain
// "Online", giving the operator nothing to act on beyond records staying permanently unsynced.
// checkNow/interpretServerStatus below (via MuleSyncClient.checkAuth) is what actually notices
// this apart from a genuine ONLINE — a plain reachability ping alone can't tell them apart,
// since an expired token still gets a perfectly healthy HTTP response.
//
// Split into two distinct states rather than one conflated UNAUTHORIZED (a field report: an
// operator read "Online" and assumed they were logged in as the account they'd typed, when in
// fact no explicit login had ever been confirmed for that account on this device — a stale or
// unintended saved session, e.g. a debug build's auto-filled default account, is otherwise
// indistinguishable from a deliberate one). NOT_LOGGED_IN is "no saved token at all" — nothing
// has ever been confirmed; UNAUTHORIZED is "there *was* a saved token, the server just rejected
// it" — a genuine expiry/revocation. Both self-heal the same way ONLINE already does:
// MuleRepository.pushToServer's own automatic re-login (see its own doc) updates the saved
// token the moment the background sync loop next runs, and the very next poll tick here picks
// that up and flips back to ONLINE on its own.
enum class ServerStatus { UNKNOWN, ONLINE, OFFLINE, INVALID, NOT_LOGGED_IN, UNAUTHORIZED, PAUSED }

data class ServerStatusState(
    val status: ServerStatus,
    val checkedAtMillis: Long?,
    // Distinct from checkedAtMillis, which advances on every poll attempt regardless of
    // outcome — this is the "Last seen" equivalent for the server (mirroring
    // DiscoveredDevice.lastReachableAtMillis/WifiWebAppStatusRepository.lastSeenAtMillis):
    // only bumped when a check actually succeeds (status == ServerStatus.ONLINE that tick), so
    // an ongoing outage doesn't misleadingly look "just checked fine" from checkedAtMillis
    // alone advancing every poll regardless. Null until the very first successful check against
    // the currently configured server URL.
    val lastOnlineAtMillis: Long? = null,
    // The account this device's saved token actually belongs to (SettingsRepository.authUsername),
    // threaded through so ONLINE can report *which* account is live rather than just that some
    // push would succeed — see this file's own ServerStatus doc for why that ambiguity matters.
    // Null whenever there's no saved token (UNKNOWN/NOT_LOGGED_IN) — nothing to attribute.
    val username: String? = null,
)

/** Turns a raw [PingOutcome] into what it means for the operator: unreachable is OFFLINE
 *  (worth retrying — the server or network could recover); anything that responds but isn't
 *  a genuine Racemaster server (wrong status code, or a 200 without the expected `{"ok":
 *  true}` body) is INVALID, which is a configuration problem (wrong URL/port), not a
 *  transient one — still retried the same way, since there's no other signal to act on. */
fun interpretPingOutcome(outcome: PingOutcome): ServerStatus = when (outcome) {
    is PingOutcome.Unreachable -> ServerStatus.OFFLINE
    is PingOutcome.Responded -> if (outcome.statusCode == 200 && outcome.okField == true) ServerStatus.ONLINE else ServerStatus.INVALID
}

/** Folds a separate, authenticated probe's outcome into [pingStatus] — pulled out as a pure
 *  function (mirroring [interpretPingOutcome]'s own reasoning) so this is directly testable
 *  without a real network round-trip. Only ever *downgrades* a ping-confirmed ONLINE, exactly
 *  the one case a bare reachability check can't itself distinguish (see [ServerStatus.UNAUTHORIZED]'s
 *  own doc) — [pingStatus] being anything else (OFFLINE/INVALID/UNKNOWN) already fully explains
 *  why a push wouldn't succeed right now, so auth is irrelevant and left untouched.
 *  [hasToken] false (never logged in, or logged out) reports [ServerStatus.NOT_LOGGED_IN] —
 *  distinct from a rejected token ([authAccepted] false, [ServerStatus.UNAUTHORIZED]) — either
 *  way there's no valid credential to push with, but the operator-facing fix differs (log in
 *  for the first time vs. log back in), see this file's own ServerStatus doc. [authAccepted]
 *  null (the auth probe itself was inconclusive — e.g. a transient failure on the *second* of
 *  the two requests checkNow makes) deliberately does *not* downgrade to UNAUTHORIZED: that's
 *  not evidence of an actual auth problem, just noise, and ping alone already established the
 *  server itself is healthy. */
fun interpretServerStatus(pingStatus: ServerStatus, hasToken: Boolean, authAccepted: Boolean?): ServerStatus {
    if (pingStatus != ServerStatus.ONLINE) return pingStatus
    if (!hasToken) return ServerStatus.NOT_LOGGED_IN
    if (authAccepted == false) return ServerStatus.UNAUTHORIZED
    return ServerStatus.ONLINE
}

/**
 * Polls the device's configured Racemaster server URL (see SettingsRepository.serverBaseUrl)
 * on a fixed interval — using the app's own existing `/api/ping` health check for reachability,
 * plus (once that confirms a genuine, reachable Racemaster server) [MuleSyncClient.checkAuth]
 * against this device's own saved token, so ONLINE actually means "a push would succeed right
 * now", not just "the server itself is up" — see [ServerStatus.UNAUTHORIZED]'s own doc for the
 * gap that used to leave. Exposes both the current status and when it was last actually
 * confirmed online ([ServerStatusState.lastOnlineAtMillis]). Surfaced in the always-visible
 * AppBanner so the operator can tell at a glance, from any screen and regardless of mode,
 * whether a push is likely to succeed right now. No URL configured yet reports UNKNOWN
 * (rendered as blank, not an error — that's the expected state before Mule Mode's Setup Server
 * form has been used).
 */
/** What the last authenticated probe said and for which token, so the poll loop repeats only the cheap ping unless the
 *  probe is worth repeating. Only a clean "accepted" is remembered: a rejection or an inconclusive answer (null) is
 *  probed again on the next poll, so recovery after a re-login shows within one poll. */
internal data class AuthProbeMemory(val token: String? = null, val accepted: Boolean? = null, val atMillis: Long = 0L) {
    fun probeDue(currentToken: String, nowMillis: Long): Boolean =
        token != currentToken || accepted != true || nowMillis - atMillis >= ServerStatusTuning.AUTH_RECHECK_INTERVAL.inWholeMilliseconds

    fun after(currentToken: String, result: Boolean?, nowMillis: Long) = AuthProbeMemory(currentToken, result, nowMillis)
}

class ServerStatusRepository(private val syncClient: MuleSyncClient) {
    private val _state = MutableStateFlow(ServerStatusState(ServerStatus.UNKNOWN, null))
    val state: StateFlow<ServerStatusState> = _state.asStateFlow()

    private var pollingJob: Job? = null

    // [token] defaults to null (pure reachability, same as this function's own pre-auth-check
    // shape) rather than being required — [interpretServerStatus] already treats a missing
    // token as UNAUTHORIZED once the server itself is confirmed reachable (see its own doc), so
    // this stays a safe, honest default rather than a trap for some future caller that forgets
    // to pass one.
    suspend fun checkNow(baseUrl: String, token: String? = null): ServerStatus {
        val pingStatus = interpretPingOutcome(syncClient.ping(baseUrl))
        val authAccepted = if (pingStatus == ServerStatus.ONLINE && token != null) syncClient.checkAuth(baseUrl, token) else null
        return interpretServerStatus(pingStatus, hasToken = token != null, authAccepted = authAccepted)
    }

    /** Starts (or restarts, if already running) a poll loop that re-checks whenever
     *  [baseUrlFlow] changes, so switching servers via Setup Server is reflected without
     *  waiting out the rest of the previous URL's poll interval. Idempotent-safe to call
     *  more than once — cancels any prior loop first. [tokenFlow] is read fresh (via `.first()`)
     *  on every individual tick rather than folded into the same collectLatest key as
     *  [baseUrlFlow] — a token changing (an ordinary login, or MuleRepository.pushToServer's own
     *  automatic re-login recovering from [ServerStatus.UNAUTHORIZED]) must be picked up by the
     *  very next tick, but must *not* restart the loop and reset lastOnlineAtMillis back to null
     *  the way a genuine server-URL change legitimately does. */
    fun startPolling(
        scope: CoroutineScope,
        baseUrlFlow: Flow<String?>,
        tokenFlow: Flow<String?>,
        usernameFlow: Flow<String?>,
        // The operator's "Server sync: OFF" (SettingsRepository.serverSyncOff). While it is on nothing is sent to the server
        // at all (no ping, no login probe: mobile data is metered) and the state reads PAUSED; turning it back on polls at once.
        syncOffFlow: Flow<Boolean>,
    ) {
        pollingJob?.cancel()
        // Off the main thread: building and sending each ping (and decoding its reply) is CPU work too, and the first one runs
        // during the first frame of a cold start, where it was ~25 samples of a stall that cost a service its startForeground() deadline.
        pollingJob = scope.launch(Dispatchers.IO) {
            baseUrlFlow.collectLatest { baseUrl ->
                if (baseUrl == null) {
                    _state.value = ServerStatusState(ServerStatus.UNKNOWN, null)
                    return@collectLatest
                }
                // Local to this collectLatest invocation, not a class field — switching servers
                // via Setup Server starts a fresh collectLatest block (a new URL cancels the
                // previous one), so a "last seen" time against the *old* URL is correctly
                // dropped rather than carried over and shown against the new one.
                var lastOnlineAtMillis: Long? = null
                // The authenticated probe's last answer, so most ticks are just the tiny ping (see AuthProbeMemory).
                var authMemory = AuthProbeMemory()
                syncOffFlow.distinctUntilChanged().collectLatest { syncOff ->
                    if (syncOff) {
                        // Keeps lastOnlineAtMillis: "seen 11:20" is still the truth while paused.
                        _state.value = ServerStatusState(ServerStatus.PAUSED, AppClock.nowMillis(), lastOnlineAtMillis, usernameFlow.first())
                        return@collectLatest
                    }
                    while (isActive) {
                        val token = tokenFlow.first()
                        val pingOutcome = syncClient.ping(baseUrl)
                        val pingStatus = interpretPingOutcome(pingOutcome)
                        // Every healthy ping is also a clock measurement: the app's corrected clock (clocksync/) is built from these.
                        if (pingStatus == ServerStatus.ONLINE) (pingOutcome as? PingOutcome.Responded)?.clockSample?.let(AppClock::offer)
                        val authAccepted = if (pingStatus == ServerStatus.ONLINE && token != null) {
                            if (authMemory.probeDue(token, AppClock.nowMillis())) {
                                authMemory = authMemory.after(token, syncClient.checkAuth(baseUrl, token), AppClock.nowMillis())
                            }
                            authMemory.accepted
                        } else {
                            null
                        }
                        val status = interpretServerStatus(pingStatus, hasToken = token != null, authAccepted = authAccepted)
                        val now = AppClock.nowMillis()
                        if (status == ServerStatus.ONLINE) lastOnlineAtMillis = now
                        _state.value = ServerStatusState(status, now, lastOnlineAtMillis, usernameFlow.first())
                        delay(ServerStatusTuning.POLL_INTERVAL)
                    }
                }
            }
        }
    }

    companion object {
    }
}
