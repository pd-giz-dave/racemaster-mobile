package mobile.racemaster.clocksync

import kotlin.math.abs

/** One request/reply exchange with the time reference (the server's `nowMs` on `/api/ping`).
 *  [sentAtElapsedMs] and [receivedAtElapsedMs] are `SystemClock.elapsedRealtime()` readings (monotonic, immune to the system
 *  clock being stepped); [serverNowMs] is the server's clock as it handled the request. */
data class ClockSample(val serverNowMs: Long, val sentAtElapsedMs: Long, val receivedAtElapsedMs: Long) {
    val rttMs: Long get() = receivedAtElapsedMs - sentAtElapsedMs
}

/** What the corrected clock is built from: true time [trueMs] at the monotonic instant [elapsedMs], good to +/- [uncertaintyMs]
 *  at that instant. Later instants add the elapsed time; the uncertainty grows with age (see [uncertaintyAt]). */
data class ClockAnchor(val trueMs: Long, val elapsedMs: Long, val uncertaintyMs: Long)

/** What the operator is told. [offsetMs] is corrected time minus the phone's own clock (what the correction is doing now). */
sealed interface ClockStatus {
    /** Nothing has ever been measured (or the phone rebooted since): timestamps are the phone's own clock, error unknown. */
    data object Unsynced : ClockStatus

    /** Within [ClockSyncTuning.SYNC_MAX_UNCERTAINTY]. */
    data class Synced(val offsetMs: Long, val uncertaintyMs: Long, val ageMs: Long) : ClockStatus

    /** Measured, but too long ago to still meet the target: needs another ping. */
    data class Stale(val offsetMs: Long, val uncertaintyMs: Long, val ageMs: Long) : ClockStatus
}

/** The clock-sync rules, pure so they are tested without Android (the monotonic and wall clocks are passed in). */
object ClockSyncPolicy {
    /** The anchor a single sample gives: true time is [ClockSample.serverNowMs] at the midpoint of the exchange, +/- half the round
     *  trip. Null for a sample that cannot be used (negative or too slow a round trip). */
    fun anchorFrom(sample: ClockSample): ClockAnchor? {
        val rtt = sample.rttMs
        if (rtt < 0 || rtt > ClockSyncTuning.MAX_USABLE_RTT.inWholeMilliseconds) return null
        return ClockAnchor(sample.serverNowMs, sample.sentAtElapsedMs + rtt / 2, rtt / 2 + 1)
    }

    fun trueAt(anchor: ClockAnchor, elapsedNowMs: Long): Long = anchor.trueMs + (elapsedNowMs - anchor.elapsedMs)

    /** The anchor's uncertainty now: what it was, plus the drift the monotonic clock could have accumulated since. */
    fun uncertaintyAt(anchor: ClockAnchor, elapsedNowMs: Long): Long =
        anchor.uncertaintyMs + (elapsedNowMs - anchor.elapsedMs).coerceAtLeast(0) * ClockSyncTuning.ASSUMED_DRIFT_PPM / 1_000_000L

    /** The anchor to keep after seeing [sample] while holding [current] (null if none). A fresh, tight sample beats an aged one;
     *  a loose one never replaces a tighter one. If the two disagree by more than their combined uncertainty something other than
     *  drift moved (the server's clock was corrected, say) so the newest wins. A sample that agrees with the current value to
     *  within [ClockSyncTuning.MIN_STEP] leaves the value alone and only refreshes the uncertainty (widened by the disagreement). */
    fun adopt(current: ClockAnchor?, sample: ClockSample, elapsedNowMs: Long): ClockAnchor? {
        val fresh = anchorFrom(sample)?.let { it.copy(trueMs = trueAt(it, elapsedNowMs), elapsedMs = elapsedNowMs) } ?: return current
        // fresh is now expressed at elapsedNowMs; its uncertainty is unchanged (it was measured only moments ago)
        if (current == null) return fresh
        val currentTrue = trueAt(current, elapsedNowMs)
        val currentUnc = uncertaintyAt(current, elapsedNowMs)
        val disagreement = abs(fresh.trueMs - currentTrue)
        if (disagreement > fresh.uncertaintyMs + currentUnc) return fresh          // inconsistent: believe the new measurement
        if (currentUnc <= fresh.uncertaintyMs) return current                      // the held one is still at least as good
        return if (disagreement < ClockSyncTuning.MIN_STEP.inWholeMilliseconds) {
            ClockAnchor(currentTrue, elapsedNowMs, fresh.uncertaintyMs + disagreement)
        } else fresh
    }

    fun status(anchor: ClockAnchor?, elapsedNowMs: Long, wallNowMs: Long): ClockStatus {
        if (anchor == null) return ClockStatus.Unsynced
        val unc = uncertaintyAt(anchor, elapsedNowMs)
        val offset = trueAt(anchor, elapsedNowMs) - wallNowMs
        val age = (elapsedNowMs - anchor.elapsedMs).coerceAtLeast(0)
        return if (unc <= ClockSyncTuning.SYNC_MAX_UNCERTAINTY.inWholeMilliseconds) ClockStatus.Synced(offset, unc, age)
        else ClockStatus.Stale(offset, unc, age)
    }

    /** One line for the operator. Always says what the figure is, and never claims "synced" when it is not. */
    fun describe(status: ClockStatus): String = when (status) {
        ClockStatus.Unsynced -> "Clock not synced: using the phone's own clock (error unknown)"
        is ClockStatus.Synced -> "Clock synced to the server, +/-${status.uncertaintyMs} ms (${ageText(status.ageMs)} ago)"
        is ClockStatus.Stale -> "Clock out of date: last synced ${ageText(status.ageMs)} ago, now +/-${status.uncertaintyMs} ms"
    }

    private fun ageText(ageMs: Long): String = when {
        ageMs < 90_000 -> "${ageMs / 1000} s"
        ageMs < 90 * 60_000 -> "${ageMs / 60_000} min"
        else -> "${ageMs / 3_600_000} h"
    }
}
