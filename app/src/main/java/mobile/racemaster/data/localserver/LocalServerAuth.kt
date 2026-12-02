package mobile.racemaster.data.localserver

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.response.respond

/**
 * Bearer-token gate for every [LocalHttpServer] route except `/`, `/bridge.html` and
 * `/api/local/ping` (those must be reachable before the operator has ever typed the token
 * anywhere — see [PairingInfo]'s own doc). A plain per-route check rather than a Ktor
 * `ApplicationPlugin`/pipeline interceptor, so each route's own auth requirement is visible
 * right where the route is declared, in [LocalHttpServer]'s route table, instead of living in a
 * separate global rule a reader has to cross-reference against that table to confirm.
 *
 * Deliberately a SEPARATE token from [mobile.racemaster.data.settings.SettingsRepository.authToken]
 * (the remote server's own login session) — anyone on the dongle's WiFi can reach this phone's
 * server, so it needs its own gate, but it must never double as (or leak) this phone's real
 * server credentials.
 */
suspend fun ApplicationCall.requireLocalToken(expectedToken: String): Boolean {
    val header = request.header("Authorization")
    val presented = header?.removePrefix("Bearer ")?.takeIf { header.startsWith("Bearer ") }
    if (presented != null && presented == expectedToken) return true
    respond(HttpStatusCode.Unauthorized, LocalErrorResponse("Unauthorised"))
    return false
}
