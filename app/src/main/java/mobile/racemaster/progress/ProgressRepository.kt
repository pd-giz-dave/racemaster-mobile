package mobile.racemaster.progress

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import mobile.racemaster.clocksync.AppClock
import mobile.racemaster.mule.MulePullClient
import mobile.racemaster.mule.MuleSyncEngine
import mobile.racemaster.mule.PeripheralSyncService
import mobile.racemaster.mule.ProgressEntry
import mobile.racemaster.mule.ProgressPayload
import mobile.racemaster.race.isRaceStale
import mobile.racemaster.serversync.MuleSyncClient

/** What's known about progress for [raceId] — the LOCAL race this was received for, never
 *  re-validated against a reconstructed race-label string for the purpose of deciding whether to
 *  *keep* it (see [ProgressRepository]'s own doc for why: this device's own race-label building and
 *  the web app's own deriveRaceLabel() are separate implementations that could in principle diverge,
 *  so scoping by raceId is exact where a string comparison would be fragile). The folded view of the
 *  race's progress logs: the header ([raceName], [raceDate], [course], [timingMethod]) and one
 *  [ProgressEntry] per registered runner. */
data class StoredProgress(
    val raceId: Long,
    val raceLabel: String,
    val generatedAt: String,
    val raceName: String,
    val raceDate: String,
    val course: String,
    val timingMethod: String,
    val entries: List<ProgressEntry>,
)

/** The progress logs this device holds for the ACTIVE race — what it reports as its cursor
 *  ([vector]) and pages out to other phones. [raceLabel] is carried so a downstream propagation
 *  decision (see [MulePullClient.readDeviceInfo]'s own progressToDeliver param) has something to
 *  compare against that other phone's own reported DeviceInfo.raceLabel, which is the one shared
 *  wire identity every phone in this protocol already agrees on (unlike a local raceId). */
class HeldProgress(val raceId: Long, val raceLabel: String, val logs: ProgressLogs) {
    val vector: ProgressVector = vectorOf(logs)
}

/** Folds [incoming] into whatever envelope is already waiting for the same device ([existing]), so
 *  two deliveries arriving before the first has been handed on don't lose the first one's pages (the
 *  inbox holds one row per target). A different adoption instruction is a different delivery
 *  altogether and simply replaces. */
fun mergeTargetedPayloads(existing: ProgressPayload?, incoming: ProgressPayload): ProgressPayload {
    if (existing == null ||
        existing.targetDeviceId != incoming.targetDeviceId ||
        existing.targetRaceLabel != incoming.targetRaceLabel ||
        existing.fromRaceLabel != incoming.fromRaceLabel ||
        existing.targetDeviceName != incoming.targetDeviceName
    ) return incoming
    return incoming.copy(pages = mergePages(existing.pages, incoming.pages), more = false)
}

/** The vector text a device reports in DeviceInfo / the local server's /status: the first
 *  [ProgressTuning.MAX_REPORTED_AUTHORS] authors in sorted order, so DeviceInfo stays inside one read
 *  — see that constant for why leaving the rest out is safe. */
internal fun reportedVectorText(vector: ProgressVector): String =
    encodeVector(vector.entries.sortedBy { it.key }.take(ProgressTuning.MAX_REPORTED_AUTHORS).associate { it.key to it.value })

/** What a peer holds, from the vector it reported and what this device remembered of it. A report
 *  that lists fewer than [ProgressTuning.MAX_REPORTED_AUTHORS] authors is complete, so it stands
 *  alone. A report at the cap may have been cut: [reportedVectorText] keeps the first authors in
 *  sorted order, so everything it left out sorts AFTER the last author it lists — those are the
 *  only remembered entries still believable. Without this a sender sees a peer holding a fourth
 *  author as holding none of it and re-sends that author's first 25 pages on every visit. Authors
 *  that sort before the last reported one are never carried over, so a peer that lost its logs
 *  (a wipe or a new race) is not credited with what it no longer has. */
internal fun peerVectorFrom(reported: ProgressVector, remembered: ProgressVector): ProgressVector {
    if (reported.size < ProgressTuning.MAX_REPORTED_AUTHORS) return reported
    val last = reported.keys.max()
    return reported + remembered.filterKeys { it > last }
}

/** In-memory (the hot path: DeviceInfo reporting and paging out — see [current]) AND Room-backed
 *  store (see [ProgressLogEntity], [ProgressEntity]) for a race's progress, however it arrived — a
 *  BLE write from the racemaster web app or another phone (see [PeripheralSyncService]'s
 *  PROGRESS_CHARACTERISTIC_UUID handling), the local WiFi server, or a direct HTTP fetch from the
 *  server (see [refreshFromServer]). All of them arrive as pages of the per-author logs and go
 *  through [receivePages].
 *
 *  This device — whenever it received progress this way at all — always acts as a Mule for the
 *  purpose of this data: whatever [current] holds is also paged out to every other phone it's itself
 *  pulling from, piggybacked onto the connection [MuleSyncEngine] already opens for its own periodic
 *  DeviceInfo refresh — see [MulePullClient.readDeviceInfo]'s own progressToDeliver param. No extra
 *  connection, and the peer's own freshly-read DeviceInfo.progressVector says exactly which pages it
 *  lacks, so an already-up-to-date peer costs nothing beyond the DeviceInfo read this connection was
 *  making anyway (see [shouldDeliverProgress]).
 *
 *  Exposes only the transport-agnostic [StoredProgress] view — nothing downstream (the Races page,
 *  bib validation) needs to know where a fact came from. */
class ProgressRepository(
    private val syncClient: MuleSyncClient,
    private val progressDao: ProgressDao,
    private val targetedProgressDao: TargetedProgressDao,
) {
    private val json = Json { ignoreUnknownKeys = true }

    // One writer at a time: applying a page is read-modify-write on an author's log.
    private val lock = Mutex()

    // ONLY the currently active race's logs — never a list, never history. This is what DeviceInfo
    // reporting and paging out read; the Races page reads observeStored()/getStored() below
    // instead, which survive a race switch this doesn't.
    private val _current = MutableStateFlow<HeldProgress?>(null)
    val current: StateFlow<HeldProgress?> = _current.asStateFlow()

    /** The cursor DeviceInfo.progressVector / the local server's `progressVector` report for
     *  [raceId]: "" if this repository holds nothing for that exact race (including "holds
     *  something, but for a different race"). Reads [current] only — deliberately not the Room
     *  table, which can hold a *different*, no-longer-active race's logs that must never leak into
     *  what this device claims to hold right now. Cheap and synchronous (it runs on a GATT read
     *  callback); [heldFor] is what loads [current] from disk after a restart. */
    fun vectorTextFor(raceId: Long?): String =
        _current.value?.takeIf { it.raceId == raceId }?.let { reportedVectorText(it.vector) }.orEmpty()

    /** [current] for [raceId]/[raceLabel], loaded from Room when this process hasn't touched that race
     *  yet (an app restart) — null if nothing is stored for it, or what is stored belongs to a
     *  different label. */
    suspend fun heldFor(raceId: Long, raceLabel: String): HeldProgress? = lock.withLock {
        _current.value?.takeIf { it.raceId == raceId && it.raceLabel == raceLabel }?.let { return@withLock it }
        val view = progressDao.getByRaceId(raceId) ?: return@withLock null
        if (view.raceLabel != raceLabel) return@withLock null
        val logs = readLogs(raceId)
        if (logs.isEmpty()) return@withLock null
        HeldProgress(raceId, raceLabel, logs).also { _current.value = it }
    }

    /** Called whenever the locally active race changes (see PeripheralSyncService's own
     *  observeServingState, which already clears its request-response cache on every serving state
     *  change for the same reason) — progress for a race that's no longer active must never leak into
     *  DeviceInfo/consumers for whatever race replaces it. Only clears [current] — the Room-persisted
     *  copy (see [observeStored]) is exactly what's supposed to survive this, so the Races page can
     *  still show it. */
    fun clearIfRaceChanged(activeRaceId: Long?) {
        if (_current.value != null && _current.value?.raceId != activeRaceId) _current.value = null
    }

    /** Applies pages of the race's logs received for [raceId] under [raceLabel], from any transport.
     *  Pages that fail validation or would leave a hole are rejected (see [applyPages]) — the
     *  sender's next look at this device's vector starts them again from where it really is.
     *
     *  A [raceLabel] that differs from the one this race's logs were stored under means the race was
     *  adopted into a new identity: those logs belong to a different race (different authors), so they
     *  are dropped first rather than mixed in. */
    suspend fun receivePages(raceId: Long, raceLabel: String, pages: List<ProgressPage>): ApplyOutcome = lock.withLock {
        val held = _current.value?.takeIf { it.raceId == raceId }
        val stored = progressDao.getByRaceId(raceId)
        var logs: ProgressLogs = when {
            held != null && held.raceLabel == raceLabel -> held.logs
            held != null || (stored != null && stored.raceLabel != raceLabel) -> {
                progressDao.deleteLogs(raceId)
                progressDao.deleteByRaceId(raceId)
                // The old identity's live copy must go even if every page below is rejected, or the
                // cursor would keep reporting logs that are no longer stored.
                _current.value = null
                emptyMap()
            }
            else -> readLogs(raceId)
        }
        val outcome = applyPages(logs, pages)
        logs = outcome.logs
        if (outcome.changedAuthors.isNotEmpty()) {
            progressDao.upsertLogs(outcome.changedAuthors.map { author -> logEntity(raceId, author, logs.getValue(author)) })
            val view = foldView(logs)
            progressDao.upsert(
                ProgressEntity(
                    raceId = raceId, raceLabel = raceLabel,
                    generatedAt = view.generatedAt, raceName = view.raceName, raceDate = view.raceDate,
                    course = view.course, timingMethod = view.timingMethod,
                    entriesJson = json.encodeToString(view.entries),
                    storedAtMillis = AppClock.nowMillis(),
                ),
            )
        }
        if (logs.isNotEmpty()) _current.value = HeldProgress(raceId, raceLabel, logs)
        outcome
    }

    /** Pulls [raceId]'s progress for [raceLabel] from the server a page at a time, each request
     *  naming this device's own vector so the server sends only what is missing, until it says
     *  nothing more is pending. Swallows any failure (unreachable server, etc.) the same best-effort
     *  way [MuleRepository]'s own server-facing calls do — what was applied so far stays applied, and
     *  the next poll carries on from there. */
    /** What a server fetch moved: records the replies carried, and how many of them were new here. */
    data class FetchSummary(val offered: Int, val applied: Int)

    suspend fun refreshFromServer(
        baseUrl: String,
        token: String,
        raceId: Long,
        raceLabel: String,
        // Told the records applied so far, but only once a reply says there is more to come — a
        // one-page refresh is not worth a transfer line of its own.
        onFetching: (appliedSoFar: Int) -> Unit = {},
    ): FetchSummary {
        var applied = 0
        var offered = 0
        repeat(ProgressTuning.SERVER_FETCH_MAX_ROUNDS) {
            val since = heldFor(raceId, raceLabel)?.let { encodeVector(it.vector) }.orEmpty()
            val response = runCatching { syncClient.getProgressPages(baseUrl, token, raceLabel, since) }.getOrNull()
                ?: return FetchSummary(offered, applied)
            if (response.pages.isEmpty()) return FetchSummary(offered, applied)
            val outcome = receivePages(raceId, raceLabel, response.pages)
            offered += response.pages.sumOf { it.records.size }
            applied += outcome.applied
            if (!response.more || outcome.applied == 0) return FetchSummary(offered, applied)
            onFetching(applied)
        }
        return FetchSummary(offered, applied)
    }

    private suspend fun readLogs(raceId: Long): ProgressLogs =
        progressDao.getLogs(raceId).associate { it.author to json.decodeFromString<List<ProgressRecord>>(it.recordsJson) }

    private fun logEntity(raceId: Long, author: String, records: List<ProgressRecord>) =
        ProgressLogEntity(raceId, author, json.encodeToString(records), records.lastOrNull()?.lineNumber ?: 0L)

    // The Room-persisted view, not [current] — correct even across an app restart or a race that
    // isn't the currently-active one.
    private suspend fun existingEntries(raceId: Long): List<ProgressEntry> =
        progressDao.getByRaceId(raceId)?.toStoredProgress()?.entries.orEmpty()

    /** The bib paired (at registration, server-side — see [ProgressEntry.beaconNumber]'s own doc)
     *  with a race beacon's own [beaconNumber], or null if nothing's paired to it (including "no
     *  progress stored for this race yet"). Reads the stored view, not just [current] — a beacon
     *  detection needs to resolve against whatever's stored for the active race regardless of
     *  whether this exact device happened to be the one that most recently received it. */
    suspend fun getBibForBeacon(raceId: Long, beaconNumber: Int): Int? =
        existingEntries(raceId).firstOrNull { it.beaconNumber == beaconNumber }?.bibNumber

    /** Every entry issued a beacon for [raceId] — backs Count/Close Mode's own "expected total" and
     *  outstanding lists. Emits a fresh list whenever Room's progress row for [raceId] actually
     *  changes (a page applied from any transport), not just once at subscription time — Count/Close
     *  Mode must read this reactively, not with a one-shot snapshot: a one-shot read taken at
     *  screen-open can race a pull landing a moment later (confirmed in the field — opening Count
     *  Mode right after Setup Race can beat the next poll tick), leaving totalIssued stuck at 0 for
     *  the rest of that ViewModel's life with nothing afterward ever noticing the data arrived. */
    fun observeIssuedBeacons(raceId: Long): Flow<List<ProgressEntry>> =
        observeEntries(raceId).map { entries -> entries.filter { it.beaconNumber != null } }

    /** Every runner of [raceId]'s progress, reactively — same reasoning as [observeIssuedBeacons]. */
    fun observeEntries(raceId: Long): Flow<List<ProgressEntry>> =
        progressDao.observeByRaceId(raceId).map { entity -> entity?.toStoredProgress()?.entries.orEmpty() }

    /** The timing method the web app put in [raceId]'s progress header ('Stopwatch', 'Dibbers' or 'Beacons'), reactively; null
     *  while nothing is stored for the race yet. */
    fun observeTimingMethod(raceId: Long): Flow<String?> =
        progressDao.observeByRaceId(raceId).map { entity -> entity?.timingMethod }

    /** Every race this device has ever stored progress for, newest-first — backs the Races page's own
     *  progress-file listing (see [mobile.racemaster.racehistory.RaceHistoryScreen]). Survives both a
     *  race switch and an app restart, unlike [current]. */
    fun observeStored(): Flow<List<StoredProgress>> = progressDao.observeAll().map { rows -> rows.map { it.toStoredProgress() } }

    /** One race's stored progress by [raceId] — backs the Races page's own "view" navigation (a
     *  dedicated detail screen listing every [ProgressEntry]). */
    suspend fun getStored(raceId: Long): StoredProgress? = progressDao.getByRaceId(raceId)?.toStoredProgress()

    /** Permanently removes [raceId]'s stored progress, logs and view — backs the Races page's own
     *  "delete" action. Also clears [current] if it happened to be the active race's own live copy,
     *  so a deleted-then-immediately-re-asked-for DeviceInfo read doesn't keep reporting a cursor for
     *  data that's no longer actually held anywhere. */
    suspend fun delete(raceId: Long) = lock.withLock {
        progressDao.deleteLogs(raceId)
        progressDao.deleteByRaceId(raceId)
        if (_current.value?.raceId == raceId) _current.value = null
    }

    private fun ProgressEntity.toStoredProgress(): StoredProgress =
        StoredProgress(raceId, raceLabel, generatedAt, raceName, raceDate, course, timingMethod, json.decodeFromString(entriesJson))

    // --- Phase 3: targeted-relay inbox — see TargetedProgressEntity's own doc -----------------

    /** [PeripheralSyncService]'s progress-write handler (and the WiFi relay route) calls this instead
     *  of [receivePages] when an inbound payload's own [ProgressPayload.targetDeviceId] names some
     *  OTHER device — cached rather than merged into any race, since this device has no race of its
     *  own to merge it into; it's purely in transit. One row per target, but a payload already
     *  waiting for the same target is folded into rather than overwritten — see
     *  [mergeTargetedPayloads] — because senders send a page at a time, and a page replaced before it
     *  was handed on would leave a hole at the target. */
    suspend fun cacheTargetedProgress(targetDeviceId: String, payload: ProgressPayload) {
        val waiting = targetedProgressDao.getByTarget(targetDeviceId)
            ?.let { runCatching { json.decodeFromString<ProgressPayload>(it.payloadJson) }.getOrNull() }
        putTargeted(targetDeviceId, mergeTargetedPayloads(waiting, payload))
    }

    /** Replaces what's waiting for [targetDeviceId] outright — used to keep just the part of a
     *  partly-delivered envelope that still needs handing on. */
    suspend fun replaceTargetedProgress(targetDeviceId: String, payload: ProgressPayload) = putTargeted(targetDeviceId, payload)

    private suspend fun putTargeted(targetDeviceId: String, payload: ProgressPayload) {
        targetedProgressDao.upsert(
            TargetedProgressEntity(
                targetDeviceId = targetDeviceId,
                payloadJson = json.encodeToString(payload),
                receivedAtMillis = AppClock.nowMillis(),
            ),
        )
    }

    /** Whatever this device is currently holding to forward on to [targetDeviceId] — null if nothing's
     *  cached, or what's cached is older than [maxAgeDays] (the same
     *  [SettingsRepository.raceStaleAfterDays] cutoff [PeripheralSyncService]'s own relay manifest
     *  freshness already uses — see [isRaceStale]). Read, not consumed: [evictTargetedProgress] is
     *  the caller's own job once a delivery genuinely succeeds, mirroring
     *  [mobile.racemaster.mule.PulledRecordEntity]'s own read-then-separately-confirm shape — see
     *  [mobile.racemaster.mule.MuleSyncEngine]'s own call sites for why a failed handoff
     *  deliberately leaves the entry alone instead (retried on the very next tick, no
     *  special-casing needed). */
    suspend fun pendingTargetedProgress(targetDeviceId: String, maxAgeDays: Int): ProgressPayload? {
        val row = targetedProgressDao.getByTarget(targetDeviceId) ?: return null
        if (isRaceStale(row.receivedAtMillis, maxAgeDays)) return null
        return runCatching { json.decodeFromString<ProgressPayload>(row.payloadJson) }.getOrNull()
    }

    /** Drops progress cached for the `<author>~via~<holder>` pseudo-devices an earlier build created (peer sync no longer stages the
     *  partner's rows as a source of its own); nothing ever collected it. Startup cleanup — remove in a later release. */
    suspend fun purgeViaTargets() = targetedProgressDao.deleteViaTargets()

    /** Clears a targeted-relay inbox entry once its own handoff genuinely succeeds — see
     *  [pendingTargetedProgress]'s own doc; the one place an entry actually leaves the inbox short of
     *  it simply going stale (handled by [pendingTargetedProgress]'s own filter, no separate sweep
     *  needed). */
    suspend fun evictTargetedProgress(targetDeviceId: String) {
        targetedProgressDao.deleteByTarget(targetDeviceId)
    }
}
