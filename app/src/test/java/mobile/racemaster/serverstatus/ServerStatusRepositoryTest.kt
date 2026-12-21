package mobile.racemaster.serverstatus

import mobile.racemaster.serversync.PingOutcome
import org.junit.Assert.assertEquals
import org.junit.Test

class ServerStatusRepositoryTest {

    @Test
    fun unreachableIsOffline() {
        assertEquals(ServerStatus.OFFLINE, interpretPingOutcome(PingOutcome.Unreachable))
    }

    @Test
    fun okTrueIsOnline() {
        assertEquals(ServerStatus.ONLINE, interpretPingOutcome(PingOutcome.Responded(200, okField = true)))
    }

    @Test
    fun wrongStatusCodeIsInvalid() {
        assertEquals(ServerStatus.INVALID, interpretPingOutcome(PingOutcome.Responded(404, okField = null)))
        assertEquals(ServerStatus.INVALID, interpretPingOutcome(PingOutcome.Responded(500, okField = null)))
    }

    @Test
    fun twoHundredWithoutOkTrueIsInvalid() {
        // Reachable, but not actually a Racemaster server — e.g. a captive portal or an
        // unrelated web server that happens to answer 200 on this path.
        assertEquals(ServerStatus.INVALID, interpretPingOutcome(PingOutcome.Responded(200, okField = false)))
        assertEquals(ServerStatus.INVALID, interpretPingOutcome(PingOutcome.Responded(200, okField = null)))
    }

    // interpretServerStatus — the auth-aware layer on top of a raw ping (see
    // ServerStatus.UNAUTHORIZED's own doc for the field report that motivated it).

    @Test
    fun onlinePingWithAcceptedTokenStaysOnline() {
        assertEquals(ServerStatus.ONLINE, interpretServerStatus(ServerStatus.ONLINE, hasToken = true, authAccepted = true))
    }

    @Test
    fun onlinePingWithRejectedTokenIsUnauthorized() {
        assertEquals(ServerStatus.UNAUTHORIZED, interpretServerStatus(ServerStatus.ONLINE, hasToken = true, authAccepted = false))
    }

    @Test
    fun onlinePingWithNoTokenAtAllIsNotLoggedIn() {
        // Distinct from a rejected token (UNAUTHORIZED, below) — see ServerStatus's own doc for
        // the field report this split fixes: conflating the two let "Online" look identical
        // whether or not any login had ever actually been confirmed for this device.
        assertEquals(ServerStatus.NOT_LOGGED_IN, interpretServerStatus(ServerStatus.ONLINE, hasToken = false, authAccepted = null))
    }

    @Test
    fun onlinePingWithInconclusiveAuthCheckStaysOnline() {
        // A transient failure on the second (auth) request must not itself be misreported as
        // "logged out" — the server was already confirmed healthy by the ping alone.
        assertEquals(ServerStatus.ONLINE, interpretServerStatus(ServerStatus.ONLINE, hasToken = true, authAccepted = null))
    }

    @Test
    fun nonOnlinePingIsNeverUpgradedOrDowngradedByAuth() {
        assertEquals(ServerStatus.OFFLINE, interpretServerStatus(ServerStatus.OFFLINE, hasToken = true, authAccepted = true))
        assertEquals(ServerStatus.INVALID, interpretServerStatus(ServerStatus.INVALID, hasToken = true, authAccepted = true))
        assertEquals(ServerStatus.UNKNOWN, interpretServerStatus(ServerStatus.UNKNOWN, hasToken = false, authAccepted = null))
    }

    // --- AuthProbeMemory: only the tiny ping repeats on most polls (mobile data) ---

    private val recheck = ServerStatusTuning.AUTH_RECHECK_INTERVAL.inWholeMilliseconds

    @Test
    fun theFirstProbeIsAlwaysDue() {
        assertEquals(true, AuthProbeMemory().probeDue("tok", 0L))
    }

    @Test
    fun anAcceptedTokenIsTrustedUntilTheRecheckInterval() {
        val memory = AuthProbeMemory().after("tok", true, 1_000L)
        assertEquals(false, memory.probeDue("tok", 1_000L + recheck - 1))
        assertEquals(true, memory.probeDue("tok", 1_000L + recheck))
    }

    @Test
    fun aNewTokenIsProbedAtOnce() {
        assertEquals(true, AuthProbeMemory().after("old", true, 1_000L).probeDue("new", 1_001L))
    }

    @Test
    fun aRejectedOrInconclusiveAnswerIsProbedAgainOnTheNextPoll() {
        assertEquals(true, AuthProbeMemory().after("tok", false, 1_000L).probeDue("tok", 1_001L))
        assertEquals(true, AuthProbeMemory().after("tok", null, 1_000L).probeDue("tok", 1_001L))
    }
}
