package mobile.racemaster.serverstatus

import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

internal object ServerStatusTuning {
    // How often the banner's reachability ping runs. Every poll is mobile data on a phone with a SIM, and the banner only
    // needs to notice an outage within a minute, so this is slow; a push that fails says so sooner anyway.
    val POLL_INTERVAL = 60_000.milliseconds

    // How long an accepted token is trusted before the authenticated probe asks the server again. A new or previously
    // rejected token is always probed at once, and a real push that gets a 401 re-logs-in on its own (see
    // MuleRepository.reauthenticate), so this only bounds how stale an "Online" can be.
    val AUTH_RECHECK_INTERVAL = 5.minutes
}
