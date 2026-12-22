package mobile.racemaster.mule

import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/**
 * Pulls a source's backlog as bounded pages over the one connection a visit already holds, rather
 * than one unbounded transfer (see [MuleTuning.MULE_PULL_PAGE_RECORDS] for why). [pull] fetches one page that
 * starts after the given line number and returns how many records it stored; [currentSince] reads
 * where the pulled data now reaches. Stops on a short page (caught up), when a page made no
 * progress, when the source's last line has been reached, or after [maxPages]. A failure on a later
 * page propagates, but earlier pages are already stored — the next visit resumes after them.
 * Returns the total stored.
 */
internal suspend fun pullInPages(
    firstSince: Long,
    sourceLastLineNumber: Long,
    currentSince: suspend () -> Long,
    pageSize: Int = MuleTuning.MULE_PULL_PAGE_RECORDS,
    maxPages: Int = MuleTuning.MULE_PULL_MAX_PAGES_PER_VISIT,
    pull: suspend (since: Long, maxRecords: Int) -> Int,
): Int {
    var since = firstSince
    var total = 0
    repeat(maxPages) {
        val got = pull(since, pageSize)
        total += got
        if (got < pageSize) return total
        val next = currentSince()
        if (next <= since || next >= sourceLastLineNumber) return total
        since = next
    }
    return total
}

/**
 * Cuts a server push into requests of at most [maxRecords] records in total, so a dropped request
 * costs one chunk rather than the whole backlog (see [MuleTuning.SERVER_PUSH_CHUNK_RECORDS]).
 * Each device's records go out lowest line number first, and a device split across chunks appears in
 * consecutive chunks in that order. The order matters to the server: a batch holding a device's
 * opening NewRace record is taken as a new generation and replaces what the server holds, so that
 * record must lead the device's first chunk, with the rest merging in after it by line number.
 * Every record appears in exactly one chunk. Returns no chunks when there are no records.
 */
internal fun splitPushIntoChunks(
    devices: Map<String, List<SyncRecord>>,
    maxRecords: Int,
): List<Map<String, List<SyncRecord>>> {
    require(maxRecords > 0) { "maxRecords must be positive" }
    val chunks = mutableListOf<MutableMap<String, MutableList<SyncRecord>>>()
    var room = 0
    for ((deviceName, records) in devices) {
        for (record in records.sortedBy { it.lineNumber }) {
            if (room == 0) {
                chunks += linkedMapOf<String, MutableList<SyncRecord>>()
                room = maxRecords
            }
            chunks.last().getOrPut(deviceName) { mutableListOf() } += record
            room--
        }
    }
    return chunks
}

/** True when [key]'s entry is still unresolved while another entry has already resolved the phone
 *  whose short id [shortDeviceId] was decoded from it — i.e. it's a stale duplicate under another
 *  address and shouldn't be dialed. False when the phone can't be identified ([shortDeviceId] null):
 *  that one is dialed as before, and the merge on success collapses it. */
internal fun isSupersededByResolved(
    devices: Map<String, DiscoveredDevice>,
    key: String,
    shortDeviceId: Long?,
): Boolean {
    if (shortDeviceId == null) return false
    val entry = devices[key] ?: return false
    if (entry.deviceId != null) return false
    return devices.any { (otherKey, other) ->
        otherKey != key && other.deviceId != null && MuleGattProfile.shortDeviceId(other.deviceId) == shortDeviceId
    }
}

internal fun withFailedVisit(
    devices: Map<String, DiscoveredDevice>,
    key: String,
    failureReason: String?,
): Map<String, DiscoveredDevice> {
    val stored = devices[key] ?: return devices
    val failures = stored.consecutiveFailures + 1
    return devices + (
        key to stored.copy(
            consecutiveFailures = failures,
            unreachable = failures >= MuleTuning.UNREACHABLE_FAILURE_THRESHOLD,
            lastFailureReason = failureReason ?: stored.lastFailureReason,
        )
    )
}

/**
 * The [DiscoveredDevice.confirmedLineNumber] to store after a first-sighting connect, which reads a
 * peer's DeviceInfo ([peerLastLine] is its newest line) but pulls nothing ([pulledUpTo] is this
 * phone's pull cursor for it). [shouldConnect] connects when the peer advertises a line past
 * `confirmedLineNumber`, so claiming the peer's whole log as confirmed here told it there was
 * nothing left to fetch: records the peer already held when first seen then waited out
 * [MuleTuning.VERIFY_INTERVAL] (60s) for their first pull — measured at ~57s after a fresh start.
 * Vouching only for the cursor when records are outstanding makes the next ordinary tick (~5s)
 * pull them. When nothing is outstanding the full value is kept, so a peer with nothing to give is
 * still left alone until it has something new.
 */
internal fun confirmedLineAfterFirstSighting(peerLastLine: Long, pulledUpTo: Long): Long =
    if (peerLastLine > pulledUpTo) pulledUpTo else peerLastLine

/** Why [connectReason] says to dial a peer this tick: logged with every visit, so a connection log shows what
 *  started each one (and so how long a peer's news waited for a visit). */
internal enum class ConnectReason(val label: String) {
    FORCED("forced"),
    UNRESOLVED("not resolved yet"),
    ADVERT_UNREADABLE("advert unreadable"),
    ADVERT_NEWER("advert newer"),
    CONFIRMATION_DUE("confirmation due"),
    BACKSTOP("backstop"),
}

internal fun shouldConnect(
    device: DiscoveredDevice,
    decoded: MuleGattProfile.AdvertisedIdentity?,
    nowMillis: Long,
    verifyIntervalMillis: Long,
    force: Boolean,
    pendingConfirmation: Boolean = false,
    confirmationRelayIntervalMillis: Long = verifyIntervalMillis,
): Boolean = connectReason(device, decoded, nowMillis, verifyIntervalMillis, force, pendingConfirmation, confirmationRelayIntervalMillis) != null

/** The reason to dial [device] now, or null to leave it alone this tick. [shouldConnect] is just "reason != null". */
internal fun connectReason(
    device: DiscoveredDevice,
    decoded: MuleGattProfile.AdvertisedIdentity?,
    nowMillis: Long,
    verifyIntervalMillis: Long,
    force: Boolean,
    pendingConfirmation: Boolean = false,
    confirmationRelayIntervalMillis: Long = verifyIntervalMillis,
): ConnectReason? {
    if (force) return ConnectReason.FORCED
    val confirmedLineNumber = device.confirmedLineNumber
    if (device.deviceId == null || confirmedLineNumber == null) return ConnectReason.UNRESOLVED
    if (decoded == null) return ConnectReason.ADVERT_UNREADABLE
    if (decoded.lastLineNumber > confirmedLineNumber) return ConnectReason.ADVERT_NEWER
    // A shorter interval than verifyIntervalMillis, not an unconditional "always true" —
    // see this parameter's own doc for why: in a mesh of several phones all independently
    // holding (and independently owing a relay for) the same source's data, forcing a
    // reconnect on literally every tick for as long as any confirmation stays unrelayed
    // caused a burst of simultaneous reconnects converging on the same device right when the
    // mesh was already busiest — confirmed in the field as things getting worse, not better.
    // Still bounded well below the full backstop so a confirmation doesn't sit for up to a
    // minute either.
    val effectiveIntervalMillis = if (pendingConfirmation) confirmationRelayIntervalMillis else verifyIntervalMillis
    if (nowMillis - device.lastRealReadAtMillis < effectiveIntervalMillis) return null
    return if (pendingConfirmation) ConnectReason.CONFIRMATION_DUE else ConnectReason.BACKSTOP
}

/**
 * Filters a peer's relay manifest down to entries actually worth acting on from my own point
 * of view — the one loop-prevention guard this design needs beyond the delta-cursor comparison
 * itself (see [MuleSyncEngine.pullAllVisibleDevices]'s own doc for why that comparison alone
 * already makes redundant re-transfer of anything already held a no-op regardless of path):
 * never treat my own data, handed back to me by a mule that happens to be relaying it, as
 * something worth pulling. Pulled out as a pure function so this guard is directly testable
 * without standing up MuleSyncEngine's full BLE dependency graph.
 */
internal fun relevantRelayEntries(myDeviceId: String, relayEntries: List<RelayManifestEntry>): List<RelayManifestEntry> =
    relayEntries.filter { it.originDeviceId != myDeviceId }

/**
 * Drops a relay-only row the instant its origin becomes directly BLE-visible — otherwise the
 * same source would show twice in the Mule Mode device list, once as a real (`isSelf = false`,
 * real [DiscoveredDevice.advertisement]) entry and once as a stale "(via X)" one, the moment
 * both the origin phone and the relaying mule are simultaneously in range. Pulled out as a pure
 * function for the same directly-testable reason as [relevantRelayEntries].
 */
internal fun dedupRelayRows(
    directDeviceIds: Set<String>,
    relayRows: Map<String, DiscoveredDevice>,
): Map<String, DiscoveredDevice> = relayRows.filterValues { it.deviceId !in directDeviceIds }

/**
 * [MuleRepository.knownDevices] rows worth folding into MuleModeScreen's Nearby Devices list as
 * stale entries (see [DiscoveredDevice.isStale]) — everything in the persisted roster except a
 * device that's already showing up live (direct or relayed), which would otherwise show twice.
 * Pulled out as a pure function for the same directly-testable reason as [dedupRelayRows].
 */
internal fun previouslySeenDevices(
    known: List<KnownDeviceEntity>,
    liveDeviceIds: Set<String>,
): List<KnownDeviceEntity> = known.filterNot { it.deviceId in liveDeviceIds }

/**
 * Merges each [PulledSourceSummary]'s own [PulledSourceSummary.lastPulledAtMillis] into the
 * matching live device row — matched by deviceId + raceLabel, the same pairing
 * [PulledSourceSummary] itself groups by, so a relay row (whose data comes from a genuinely
 * different origin than whatever peer is relaying it) still gets its own origin's pull time,
 * not the relaying peer's. Pulled out as a pure top-level function (matching
 * [previouslySeenDevices]'s own precedent) so [mobile.racemaster.mule.MuleModeViewModel]'s
 * combine() block stays a plain wiring step. A row with no matching summary (self; nothing ever
 * pulled from it) is returned unchanged, leaving [DiscoveredDevice.lastPulledAtMillis] at its
 * default null.
 */
internal fun withLastPulledAtMillis(
    devices: List<DiscoveredDevice>,
    summaries: List<PulledSourceSummary>,
): List<DiscoveredDevice> {
    val summaryByOrigin = summaries.associateBy { it.sourceDeviceId to it.sourceRaceLabel }
    return devices.map { device ->
        val deviceId = device.deviceId ?: return@map device
        val summary = summaryByOrigin[deviceId to device.raceLabel] ?: return@map device
        device.copy(lastPulledAtMillis = summary.lastPulledAtMillis, unpushedCount = summary.unpushedCount)
    }
}

/**
 * Whether [MuleRepository.pushToServer] should ask the server about a race now (its status and generations GETs, which cost
 * mobile data whether or not anything is sent): always for an operator's [force]d sync, always while the race has a row not yet
 * confirmed on the server, and otherwise only once [MuleTuning.SERVER_RECONCILE_BACKSTOP] has passed since the last check
 * ([lastCheckAtMillis] null: never checked, so due).
 */
internal fun serverCheckDue(force: Boolean, hasUnconfirmed: Boolean, lastCheckAtMillis: Long?, nowMillis: Long): Boolean =
    force || hasUnconfirmed || lastCheckAtMillis == null ||
        nowMillis - lastCheckAtMillis >= MuleTuning.SERVER_RECONCILE_BACKSTOP.inWholeMilliseconds
