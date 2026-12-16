package mobile.racemaster.mule

import android.app.Service
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/** Whether an ack's [originDeviceId] names this device's own recorded lines: null (the wire
 *  convention for "the peripheral's own race" — a plain pull ack, or the web app's) or this
 *  device's own id (how a Mule tags a sink confirmation it relays back to the phone that
 *  recorded the lines). Anything else is a relayed copy of some other device's data held in
 *  `pulled_records`. Pulled out as a pure function, matching [sinkConfirmedOrigins]'s precedent. */
internal fun isOwnOrigin(originDeviceId: String?, ownDeviceId: String): Boolean =
    originDeviceId == null || originDeviceId == ownDeviceId

/**
 * Which lines an [AckPayload] confirms as fully synced (reached a genuine sink) as opposed to
 * merely relayed to a mule, grouped by origin (see [AckedOrigin]'s own doc for why a flat,
 * un-scoped list can't safely represent this once more than one origin is in play).
 * Only [AckPayload.sinkConfirmedOrigins] counts — those are already confirmed by definition,
 * relayed here from further along an N-hop mule chain; [AckPayload.ackedOrigins] (what the acker
 * just pulled) is merely "relayed to a mule" now that no Bluetooth client acts as a sink (the web
 * app acks over WiFi, see LocalHttpServer). Origin groups are merged (lineNumbers unioned, not
 * duplicated).
 * Pulled out as a top-level pure function (matching MuleSyncEngine's own
 * `relevantRelayEntries`/`dedupRelayRows` precedent) so this decision is directly testable
 * without PeripheralSyncService's live BLE/Service dependencies.
 */
internal fun sinkConfirmedOrigins(ack: AckPayload): List<AckedOrigin> {
    val merged = LinkedHashMap<Pair<String?, String?>, MutableSet<Long>>()
    fun add(origins: List<AckedOrigin>) {
        for (origin in origins) {
            merged.getOrPut(origin.originDeviceId to origin.originRaceLabel) { mutableSetOf() }.addAll(origin.lineNumbers)
        }
    }
    add(ack.sinkConfirmedOrigins)
    return merged.map { (key, lineNumbers) -> AckedOrigin(key.first, key.second, lineNumbers.toList()) }
}

/** A CONTROL request's already-computed answer — see [PeripheralSyncService]'s `recentResponses`
 *  field doc for why this exists (replaying an answer to a repeated [PullRequest.requestKey]
 *  instead of recomputing/resending it) and [cacheAfterAnswering] for how it's maintained. */
internal data class CachedResponse(val payloadJson: String, val computedAtMillis: Long)

/**
 * Folds a freshly-computed [payloadJson] for [requestKey] into [cache], then applies the two
 * purely defensive backstops described on `PeripheralSyncService.recentResponses`' own doc — an
 * absolute age ceiling ([maxAgeMillis]) and a hard size cap ([maxEntries], evicting the oldest
 * entries first) — in case the real correctness mechanism (invalidating the whole cache the
 * moment the underlying data changes; see `PeripheralSyncService.observeServingState`/
 * `observeRelayManifest`) is ever missed for some reason. Pulled out as a pure top-level
 * function (matching [sinkConfirmedUuids]'s own precedent) so this policy is directly testable
 * without PeripheralSyncService's live BLE/Service dependencies.
 */
internal fun cacheAfterAnswering(
    cache: Map<String, CachedResponse>,
    requestKey: String,
    payloadJson: String,
    nowMillis: Long,
    maxEntries: Int,
    maxAgeMillis: Long,
): Map<String, CachedResponse> {
    val withNew = cache + (requestKey to CachedResponse(payloadJson, nowMillis))
    val notStale = withNew.filterValues { nowMillis - it.computedAtMillis < maxAgeMillis }
    if (notStale.size <= maxEntries) return notStale
    return notStale.entries
        .sortedByDescending { it.value.computedAtMillis }
        .take(maxEntries)
        .associate { it.key to it.value }
}

/** Whether a single write to PROGRESS_CHARACTERISTIC_UUID is the end-of-stream terminator
 *  (a lone [MuleGattProfile.END_OF_STREAM_MARKER] byte) rather than another chunk of the payload
 *  itself — the same framing [MuleGattProfile]'s own class doc describes for the DATA notify
 *  stream, just applied to an inbound write instead of an outbound notify. Pulled out as a
 *  top-level pure function, matching [sinkConfirmedUuids]/[cacheAfterAnswering]'s own precedent,
 *  so this framing decision is directly testable without PeripheralSyncService's live BLE/Service
 *  dependencies. */
internal fun isProgressTerminatorChunk(value: ByteArray): Boolean =
    value.size == 1 && value[0] == MuleGattProfile.END_OF_STREAM_MARKER

/** Concatenates [chunks] (accumulated PROGRESS_CHARACTERISTIC_UUID writes, in receive order) into
 *  the single byte array the phone then JSON-decodes as a [ProgressPayload] — pulled out as a
 *  pure function for the same reason as [isProgressTerminatorChunk] above. */
internal fun reassembleProgressChunks(chunks: List<ByteArray>): ByteArray =
    chunks.fold(ByteArray(0)) { acc, chunk -> acc + chunk }

/**
 * Whether the BLE watchdog should kill the `:ble` subprocess for a run of failed connects.
 * [connectStreak] failed `readDeviceInfo` calls in a row with no success anywhere is a wedge on its
 * own at [MuleTuning.CONNECT_WEDGE_STREAK_THRESHOLD]; but if the scan has ALSO delivered nothing for
 * [MuleTuning.SCAN_SILENT_MILLIS], a much shorter run is enough ([MuleTuning.SCAN_SILENT_CONNECT_STREAK_THRESHOLD]).
 * Confirmed live on the "zingy-brook" Mule (2026-12-04): its scan delivered no result at all —
 * of any device — for 3.4 minutes, while the count phones changed their random address about every
 * 40s, so every dial went to an address that no longer existed ("Disconnect detected" after ~5s,
 * surfaced as IllegalStateException). Connect attempts kept the "no activity" check fresh, and the
 * plain streak needed 5 failed calls (~2 minutes) — the stall cost most of that again. A silent scan
 * plus failing connects is a different situation from failing connects with a healthy scan (a
 * genuinely unreachable peer), which is why the quiet scan is part of the condition: on its own, a
 * quiet scan in an empty room is normal. Pure so it's directly testable.
 */
internal fun shouldSelfDestructForTransferFailures(transferStreak: Int): Boolean =
    transferStreak >= MuleTuning.TRANSFER_WEDGE_STREAK_THRESHOLD

/** True once the stack has refused to open a GATT server continuously since [failingSinceMillis] (null: not failing) for
 *  [MuleTuning.GATT_SERVER_OPEN_WEDGE_MILLIS]. Pure so it's directly testable. */
internal fun shouldSelfDestructForGattServerFailures(failingSinceMillis: Long?, nowMillis: Long): Boolean =
    failingSinceMillis != null && nowMillis - failingSinceMillis >= MuleTuning.GATT_SERVER_OPEN_WEDGE_MILLIS.inWholeMilliseconds

internal fun shouldSelfDestructForConnectFailures(connectStreak: Int, scanSilentMillis: Long): Boolean =
    connectStreak >= MuleTuning.CONNECT_WEDGE_STREAK_THRESHOLD ||
        (connectStreak >= MuleTuning.SCAN_SILENT_CONNECT_STREAK_THRESHOLD && scanSilentMillis >= MuleTuning.SCAN_SILENT_MILLIS)

/** Which of the watchdog's trigger conditions fired (see [PeripheralSyncService]'s watchdog doc). */
internal enum class WedgeKind { SCAN, CONNECT, TRANSFER, ADVERTISE, SCAN_GAPS }

/**
 * Whether the watchdog, firing now for [kind], should reset the Bluetooth adapter rather than only restart `:ble`.
 *
 * True when the previous restart was for the same [kind] no longer than [MuleTuning.ADAPTER_RESET_ESCALATION_WINDOW] ago and
 * nothing healthy was seen since ([healthySinceLastKill] — the caller passes the kind's own signal: a pull that succeeded,
 * a connect that succeeded, a scan result), i.e. the restart did not cure it. And only if the last adapter reset was at least
 * [MuleTuning.ADAPTER_RESET_MIN_INTERVAL] ago, so a fault the reset cannot fix does not toggle the radio forever.
 * Pure so the sequence is directly testable.
 */
internal fun shouldResetBluetoothAdapter(
    kind: WedgeKind,
    nowMillis: Long,
    lastKillKind: WedgeKind?,
    lastKillAtMillis: Long?,
    healthySinceLastKill: Boolean,
    lastResetAtMillis: Long?,
): Boolean {
    // SCAN_GAPS is the one kind that goes straight to a reset: it is a measured trend of the stack itself degrading, and a
    // `:ble` restart is known not to cure it (the growth carried on across restarts and a reinstall), so waiting for a
    // second firing would only add a window of the same misbehaviour. Only the minimum interval applies.
    if (kind != WedgeKind.SCAN_GAPS) {
        if (lastKillKind != kind || lastKillAtMillis == null || healthySinceLastKill) return false
        if (nowMillis - lastKillAtMillis > MuleTuning.ADAPTER_RESET_ESCALATION_WINDOW.inWholeMilliseconds) return false
    }
    return lastResetAtMillis == null || nowMillis - lastResetAtMillis >= MuleTuning.ADAPTER_RESET_MIN_INTERVAL.inWholeMilliseconds
}
