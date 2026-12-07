package mobile.racemaster.ui.racehistory

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import mobile.racemaster.data.db.entity.HistoryMode
import mobile.racemaster.data.db.entity.RaceEntity
import mobile.racemaster.data.db.dao.PeerOriginSummary
import mobile.racemaster.data.db.dao.PulledSourceSummary
import mobile.racemaster.data.localserver.AnnouncementSource
import mobile.racemaster.data.localserver.RaceAnnouncement
import mobile.racemaster.data.mule.BleConnectionLog
import mobile.racemaster.data.mule.BleLogStatus
import mobile.racemaster.data.mule.MuleRepository
import mobile.racemaster.data.mule.ProgressRepository
import mobile.racemaster.data.mule.StoredProgress
import mobile.racemaster.data.mule.isRaceStale
import mobile.racemaster.data.peersync.PeerGroupDetector
import mobile.racemaster.data.peersync.PeerSyncRepository
import mobile.racemaster.data.repository.RaceRepository
import mobile.racemaster.data.repository.activeModeLabels
import mobile.racemaster.data.repository.isRaceActive
import mobile.racemaster.data.settings.SettingsRepository
import mobile.racemaster.di.appContainer
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

sealed interface HistoryItemUi {
    // Always this device's own race — see RaceRepository.observeAllRaces, which only ever
    // returns races this installation itself created. Shown as "From {name} (self)" so it
    // reads consistently alongside a MuleSource entry's "From {name}" once both appear in the
    // same list. [isActive] is per isRaceActive — the centralized definition (see its own
    // doc) — not merely "this is the currently-selected race". RaceHistoryScreen disables
    // deleting it accordingly (see RaceRepository.deleteRace's own backstop, which uses the
    // same definition via isRaceCurrentlyActive).
    // [serverSyncSkippedAsStale] mirrors MuleRepository.pushToServer's own age cutoff for this
    // race, sourced from its own real activity (RaceRepository.observeLastActivityAtMillis),
    // not any sync bookkeeping — true once this race's history hasn't been touched recently
    // enough to still be checked against the server. false (never stale) for a race with no
    // history at all yet.
    data class LocalRace(
        val id: Long,
        val label: String,
        val createdByDeviceName: String,
        val isActive: Boolean,
        // Which mode(s) actually keep isActive true — see activeModeLabels' own doc for why
        // this is more than a formatting nicety: the operator may be looking at a screen for a
        // mode that's already fully reset, with no way to tell which *other* mode is really
        // still blocking deletion without this.
        val activeModeLabels: List<String>,
        val serverSyncSkippedAsStale: Boolean,
        // Total rows this race has ever written (RaceRepository.observeEntryCount) — shown as
        // "N entries from <device>" rather than a bare "From <device>".
        val entryCount: Int = 0,
        // This race's own most recent confirmed-synced moment, across every mode
        // (RaceRepository.observeLastSyncedAtMillis) — mirrors what Race History's own detail
        // screen already shows, one level up on the list row itself.
        val lastSyncedAtMillis: Long? = null,
        // Whether this race is the device's own current SettingsRepository.activeRaceId — a
        // race can be [isActive] (still has an un-Reset started mode) without being this any
        // more, e.g. after Setup Race created a fresh one while an older, still-un-Reset race sat
        // un-touched (see RaceRepository.switchActiveRace's own doc). That's exactly the "moved
        // on without resetting the old one, still runners on course there" case the "Resume"
        // action (see resumeRace below) exists to recover — offered only for a race that's
        // [isActive] but NOT this one, since resuming the already-current race is just what
        // pressing Start does. Defaults false so existing test call sites that construct this
        // directly don't need updating.
        val isCurrentActiveRace: Boolean = false,
        // Deleted here, but its deletion tombstone hasn't been acknowledged by the server or a
        // mule yet — see RaceRepository.requestDeleteRace. Removed automatically once it is.
        val isPendingDelete: Boolean = false,
    ) : HistoryItemUi
    // A race pulled via Mule from a genuinely different physical device — this device's own
    // data is never staged into that same table at all (see PulledRecordEntity's own doc), so
    // this can never be just an echo of a LocalRace entry above. [sourceDeviceId] (not just
    // [raceLabel]) identifies this entry, since more than one physical device can share a race
    // label — see PulledSourceSummary's own doc.
    // [serverSyncSkippedAsStale] — see LocalRace's own doc above for the exact rule.
    data class MuleSource(
        val raceLabel: String,
        val sourceDeviceId: String,
        val deviceName: String,
        val serverSyncSkippedAsStale: Boolean,
    ) : HistoryItemUi
    // Race-wide progress/bib-allocation data received for [raceId] (over BLE from the racemaster
    // web app, or fetched directly over HTTP) — see ProgressRepository's own doc. Independent of
    // whether a LocalRace entry for the same raceId still exists (ProgressEntity is deliberately
    // not foreign-keyed against RaceEntity — see its own doc), so this can outlive a deleted
    // race, or exist with no matching LocalRace entry at all. Always deletable (RaceHistoryScreen
    // offers no active-race-style guard for it, unlike LocalRace) — it's a received snapshot, not
    // this device's own live recording.
    data class ProgressFile(
        val raceId: Long,
        val raceLabel: String,
        val raceName: String,
        val generatedAt: String,
        val entryCount: Int,
    ) : HistoryItemUi
    // One same-mode peer's own cross-device activity for a race this device also knows (TODO.md:
    // "the activity history should be a separate item (one per device) on the race history/
    // progress page with the same dustbin for delete rather than embedded in the race history")
    // — the peer-sync counterpart of MuleSource above, one row per [PeerOriginSummary] whose
    // [raceGroupId] RaceHistoryViewModel managed to resolve back to a locally-known race (see
    // resolveRaceGroupLabel's own doc; an unresolvable one — e.g. the matching race has since
    // been deleted locally — is simply left off this list, same as a MuleSource row has nothing
    // to show for a race label this device has never heard of). [raceGroupId]/[mode]/
    // [originDeviceId] together are this item's own delete/detail-screen key (see
    // PeerSyncRepository.deleteGroupOrigin/observeOrigin).
    data class PeerActivity(
        val raceGroupId: String,
        val mode: HistoryMode,
        val originDeviceId: String,
        val originDeviceName: String,
        val raceLabel: String,
        val lineCount: Int,
        val lastSeenAtMillis: Long,
    ) : HistoryItemUi
    // TODO.md: "add a bluetooth logging option ... the log needs to be visible as an item on
    // the history files list with a delete option" — see BleConnectionLog's own doc. Not
    // tied to any one race (one file for the whole device), so unlike every other item above
    // there's exactly zero or one of these; absent entirely whenever BleConnectionLog.status
    // is null (nothing recorded yet, or already deleted).
    data class BleLogFile(val sizeBytes: Long, val lastModifiedAtMillis: Long) : HistoryItemUi
    // TODO.md: "need a way to see race announcements arriving ... what it is where it came from
    // and when, source is either via a mule or direct from the server or both" — one row per
    // announced [raceLabel], listing each [sources] entry (newest first) that has announced it
    // this session and when. Purely a received-announcements view, not this device's own data:
    // see AnnouncedRaceRepository's own doc for why it's in-memory only, which also means it
    // starts empty after a process restart. [raceName]/[raceDate] come from the newest arrival
    // that has them (a Mule-relayed entry can be a bare label).
    data class RaceAnnouncementItem(
        val raceLabel: String,
        val raceName: String,
        val raceDate: String,
        val sources: List<AnnouncementArrival>,
    ) : HistoryItemUi
}

data class AnnouncementArrival(val source: AnnouncementSource, val receivedAtMillis: Long)

// Groups AnnouncedRaceRepository.arrivals (already one entry per label+source) into one row per
// race label, rows ordered by their own newest arrival. Pure, like resolveRaceGroupLabel above,
// so it's directly testable.
internal fun groupAnnouncements(arrivals: List<RaceAnnouncement>): List<HistoryItemUi.RaceAnnouncementItem> =
    arrivals.groupBy { it.raceLabel }.map { (label, entries) ->
        val newestFirst = entries.sortedByDescending { it.receivedAtMillis }
        HistoryItemUi.RaceAnnouncementItem(
            raceLabel = label,
            raceName = newestFirst.firstOrNull { it.raceName.isNotBlank() }?.raceName.orEmpty(),
            raceDate = newestFirst.firstOrNull { it.raceDate.isNotBlank() }?.raceDate.orEmpty(),
            sources = newestFirst.map { AnnouncementArrival(it.source, it.receivedAtMillis) },
        )
    }.sortedByDescending { item -> item.sources.maxOf { it.receivedAtMillis } }

// PeerSeenRecordEntity.raceGroupId is an opaque hash (see PeerSyncRepository.groupKey's own doc)
// with no race label of its own baked in — resolved here by recomputing every locally-known
// race's own current group key for [mode] and matching, the same derivation
// CountModeViewModel.peerSeenBeaconsFlow/RaceHistoryDetailViewModel's own (now-removed) embedded
// section each already used for a single, already-known race. Null if no local race's current
// label/location still produces this key — e.g. the race was deleted locally, or (BIBS only,
// where location is part of the key) it's since been Relocated to a different station; the
// mode-forced-to-0 locationCode for every other mode (see PeerSyncRepository.groupKey) means this
// can never happen for Count/Time/Close just from a location change. A pure, directly-testable
// function (like isSkippedAsStale above), not an instance method, so it needs no ViewModel/Flow
// graph to exercise.
internal fun resolveRaceGroupLabel(races: List<RaceEntity>, peerGroupDetector: PeerGroupDetector, raceGroupId: String, mode: HistoryMode): String? =
    races.firstOrNull { peerGroupDetector.ownGroupKey(it.label, it.location, mode) == raceGroupId }?.label

// Thin, directly-testable name for this screen's own display badge — see isRaceStale's own
// doc for the actual rule, shared with MuleRepository.pushToServer and PeripheralSyncService's
// relay-manifest serving so all three agree on exactly the same cutoff.
internal fun isSkippedAsStale(lastTouchedAtMillis: Long?, maxAgeDays: Int): Boolean =
    isRaceStale(lastTouchedAtMillis, maxAgeDays)

// The bulk-delete counterpart to this screen's own per-item delete gating: a LocalRace is only
// swept up while active (RaceRepository.deleteRace's own isRaceCurrentlyActive backstop would
// silently no-op it anyway, same as single-item delete already defers to — see deleteAllStale's
// own doc for why bulk delete doesn't route an active race through force-reset the way the
// single-item delete button does); a MuleSource has no such guard, same as its own single-item
// delete.
internal fun HistoryItemUi.isStaleAndDeletable(): Boolean = when (this) {
    is HistoryItemUi.LocalRace -> serverSyncSkippedAsStale && !isActive
    is HistoryItemUi.MuleSource -> serverSyncSkippedAsStale
    // Not swept up by "Delete stale" — a progress file has no per-race activity timestamp of
    // its own to judge staleness by (it's a received snapshot, not something this device keeps
    // touching), and it's cheap enough (one small Room row) that there's no real clutter cost
    // to leaving that decision to its own individual delete button instead.
    is HistoryItemUi.ProgressFile -> false
    // Same reasoning as ProgressFile above — a diagnostic view, not a sync-staleness concern;
    // its own individual delete button is enough.
    is HistoryItemUi.PeerActivity -> false
    // Same reasoning again — a diagnostic file the operator deletes deliberately once they're
    // done with it, not something staleness sweeps up on its own.
    is HistoryItemUi.BleLogFile -> false
    // Not this device's data at all — a log of what others announced, with nothing to delete.
    is HistoryItemUi.RaceAnnouncementItem -> false
}

// What RaceHistoryScreen's "Delete stale" confirmation dialog shows — split by kind since the
// two have genuinely different consequences (a race's history is gone for good; a Mule source
// is just a local copy, safely re-pullable). Pulled out as a pure function, like
// isSkippedAsStale above, so it's directly testable without the ViewModel's full Flow graph.
internal data class StaleDeletionSummary(val localRaceCount: Int, val muleSourceCount: Int) {
    val total: Int get() = localRaceCount + muleSourceCount
}

internal fun staleDeletionSummary(items: List<HistoryItemUi>): StaleDeletionSummary {
    val deletable = items.filter { it.isStaleAndDeletable() }
    return StaleDeletionSummary(
        localRaceCount = deletable.count { it is HistoryItemUi.LocalRace },
        muleSourceCount = deletable.count { it is HistoryItemUi.MuleSource },
    )
}

private data class HistorySources(
    val races: List<RaceEntity>,
    val sourceSummaries: List<PulledSourceSummary>,
    val lastTouchedAtMillis: Map<String, Long>,
    val maxAgeDays: Int,
    val progressFiles: List<StoredProgress>,
    val activeRaceId: Long?,
    val pendingDeleteIds: Set<Long>,
    val tombstonedSources: Set<Pair<String, String>>,
    val peerOriginSummaries: List<PeerOriginSummary>,
    val bleLogStatus: BleLogStatus?,
    val announcements: List<RaceAnnouncement>,
)

private data class ExtraSources(
    val progressFiles: List<StoredProgress>,
    val activeRaceId: Long?,
    val pendingDeleteIds: Set<Long>,
    val tombstonedSources: Set<Pair<String, String>>,
    val peerOriginSummaries: List<PeerOriginSummary>,
    val bleLogStatus: BleLogStatus?,
    val announcements: List<RaceAnnouncement>,
)

@OptIn(ExperimentalCoroutinesApi::class)
class RaceHistoryViewModel(
    private val raceRepository: RaceRepository,
    private val muleRepository: MuleRepository,
    private val progressRepository: ProgressRepository,
    private val settingsRepository: SettingsRepository,
    private val peerSyncRepository: PeerSyncRepository,
    private val peerGroupDetector: PeerGroupDetector,
    private val bleConnectionLog: BleConnectionLog,
) : ViewModel() {

    val historyItems: StateFlow<List<HistoryItemUi>> = combine(
        raceRepository.observeAllRaces(),
        muleRepository.sourceSummaries,
        muleRepository.raceLabelLastTouchedAtMillis,
        muleRepository.raceStaleAfterDays,
        // Paired rather than added as the combine's own 6th argument — kotlinx coroutines'
        // typed combine() overloads only go up to 5, same reason BibsModeViewModel's own
        // RaceContext combine already pairs theirs. peerOriginSummaries/bleLogStatus are
        // themselves paired a second time for the same reason, now that this inner combine is
        // also at 5.
        combine(
            progressRepository.observeStored(),
            settingsRepository.activeRaceId,
            raceRepository.observePendingDeleteRaceIds(),
            muleRepository.tombstonedSources,
            combine(
                peerSyncRepository.observeOriginSummaries(),
                bleConnectionLog.status,
                muleRepository.raceAnnouncements,
            ) { peerOriginSummaries, bleLogStatus, announcements ->
                Triple(peerOriginSummaries, bleLogStatus, announcements)
            },
        ) { progressFiles, activeRaceId, pendingDeleteIds, tombstonedSources, peerOriginSummariesAndBleLogStatus ->
            val (peerOriginSummaries, bleLogStatus, announcements) = peerOriginSummariesAndBleLogStatus
            ExtraSources(progressFiles, activeRaceId, pendingDeleteIds.toSet(), tombstonedSources, peerOriginSummaries, bleLogStatus, announcements)
        },
    ) { races, sourceSummaries, lastTouchedAtMillis, maxAgeDays, extra ->
        HistorySources(
            races, sourceSummaries, lastTouchedAtMillis, maxAgeDays,
            extra.progressFiles, extra.activeRaceId, extra.pendingDeleteIds, extra.tombstonedSources,
            extra.peerOriginSummaries, extra.bleLogStatus, extra.announcements,
        )
    }
        .flatMapLatest { (races, sourceSummaries, lastTouchedAtMillis, maxAgeDays, progressFiles, activeRaceId, pendingDeleteIds, tombstonedSources, peerOriginSummaries, bleLogStatus, announcements) ->
            // A relayed source held only as a deletion tombstone — its device deleted that race.
            val muleItems = sourceSummaries.filterNot { (it.sourceDeviceId to it.sourceRaceLabel) in tombstonedSources }.map {
                HistoryItemUi.MuleSource(
                    raceLabel = it.sourceRaceLabel,
                    sourceDeviceId = it.sourceDeviceId,
                    deviceName = it.deviceName,
                    serverSyncSkippedAsStale = isSkippedAsStale(lastTouchedAtMillis[it.sourceRaceLabel], maxAgeDays),
                )
            }
            val progressItems = progressFiles.map {
                HistoryItemUi.ProgressFile(
                    raceId = it.raceId,
                    raceLabel = it.raceLabel,
                    raceName = it.raceName,
                    generatedAt = it.generatedAt,
                    entryCount = it.entries.size,
                )
            }
            // TODO.md "the activity history should be a separate item (one per device)" — see
            // resolveRaceGroupLabel's own doc for why an unresolvable raceGroupId is simply left
            // off the list rather than shown with no usable title.
            val peerItems = peerOriginSummaries.mapNotNull { summary ->
                val raceLabel = resolveRaceGroupLabel(races, peerGroupDetector, summary.raceGroupId, summary.mode) ?: return@mapNotNull null
                HistoryItemUi.PeerActivity(
                    raceGroupId = summary.raceGroupId,
                    mode = summary.mode,
                    originDeviceId = summary.originDeviceId,
                    originDeviceName = summary.originDeviceName,
                    raceLabel = raceLabel,
                    lineCount = summary.lineCount,
                    lastSeenAtMillis = summary.lastSeenAtMillis,
                )
            }
            val announcementItems = groupAnnouncements(announcements)
            val bleLogItems = bleLogStatus?.let { listOf(HistoryItemUi.BleLogFile(it.sizeBytes, it.lastModifiedAtMillis)) } ?: emptyList()
            if (races.isEmpty()) {
                flowOf(muleItems + progressItems + peerItems + announcementItems + bleLogItems)
            } else {
                // One flow per race — its own last-activity timestamp (for staleness — a local
                // race's own real history, not any Mule-inbox bookkeeping; see
                // isSkippedAsStale's own doc). isActive itself is a plain read off the race's
                // own Time/Bibs/CP started-at fields (see isRaceActive), no separate query
                // needed for it.
                combine(
                    races.map { race ->
                        combine(
                            raceRepository.observeLastActivityAtMillis(race.id),
                            raceRepository.observeEntryCount(race.id),
                            raceRepository.observeLastSyncedAtMillis(race.id),
                        ) { lastActivityAtMillis, entryCount, lastSyncedAtMillis ->
                            HistoryItemUi.LocalRace(
                                id = race.id,
                                label = race.label,
                                createdByDeviceName = race.createdByDeviceName,
                                isActive = isRaceActive(race.timeModeStartedAtMillis, race.bibsModeStartedAtMillis, race.mode, race.location),
                                activeModeLabels = activeModeLabels(race.timeModeStartedAtMillis, race.bibsModeStartedAtMillis, race.mode, race.location),
                                serverSyncSkippedAsStale = isSkippedAsStale(lastActivityAtMillis, maxAgeDays),
                                entryCount = entryCount,
                                lastSyncedAtMillis = lastSyncedAtMillis,
                                isCurrentActiveRace = race.id == activeRaceId,
                                isPendingDelete = race.id in pendingDeleteIds,
                            )
                        }
                    },
                ) { localRaces -> localRaces.toList() + muleItems + progressItems + peerItems + announcementItems + bleLogItems }
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    init {
        // Opening this screen is the one moment the server's side of the announcements list can
        // be seen — nothing else asks the server for its race list outside Setup Race's picker.
        viewModelScope.launch { muleRepository.refreshServerRaceAnnouncements() }
    }

    // Switches this device's active race back to [raceId] — see
    // RaceRepository.switchActiveRace's own doc — for the "go back to a previously stopped race
    // and restart it" recovery path (TODO.md's phase 1: an accidental Stop with runners still
    // out on course). Whichever mode this race was recording in then resumes exactly where it
    // left off the next time that mode's own Start button is pressed (see each *ModeViewModel's
    // startXMode — the same in-place resume check an already-current race's Start already goes
    // through). Offered on Race History's LocalRace rows only when isActive && !isCurrentActiveRace
    // (see that field's own doc).
    fun resumeRace(raceId: Long) {
        viewModelScope.launch { raceRepository.switchActiveRace(raceId) }
    }

    // Permanently erases a local race — see RaceRepository.deleteRace's own doc. Irreversible;
    // RaceHistoryScreen only calls this after its own confirmation dialog (and never offers it
    // at all for an active race — see HistoryItemUi.LocalRace.isActive).
    fun deleteRace(raceId: Long) {
        viewModelScope.launch { raceRepository.deleteRace(raceId) }
    }

    // Deletes everywhere — see RaceRepository.requestDeleteRace. The row stays, marked pending
    // delete, until the tombstone is acknowledged; deleteRace above is the "delete locally now"
    // escape hatch for a pending one that may never sync.
    fun requestDeleteRace(raceId: Long) {
        viewModelScope.launch { raceRepository.requestDeleteRace(raceId) }
    }

    // See RaceRepository.forceResetActiveModes' own doc — un-sticks a race whose active mode(s)
    // are no longer reachable via that mode's own in-context Reset button, so it can then be
    // deleted through the normal deleteRace flow above.
    //
    // [onDone] runs once the reset has actually finished, so the caller can go straight on to the
    // delete confirmation knowing the race is no longer blocked by its active mode.
    fun forceResetActiveModes(raceId: Long, onDone: () -> Unit = {}) {
        viewModelScope.launch {
            raceRepository.forceResetActiveModes(raceId)
            onDone()
        }
    }

    // See MuleRepository.deleteSource's own doc for why a Mule source (a relayed copy, not the
    // one true record of a race) is always deletable, with no active-race guard like deleteRace
    // above has.
    fun deleteMuleSource(raceLabel: String, sourceDeviceId: String) {
        viewModelScope.launch { muleRepository.deleteSource(raceLabel, sourceDeviceId) }
    }

    // See ProgressRepository.delete's own doc — always deletable, no active-race guard, same
    // reasoning as deleteMuleSource above.
    fun deleteProgress(raceId: Long) {
        viewModelScope.launch { progressRepository.delete(raceId) }
    }

    // TODO.md "the same dustbin for delete" for a "Peers" list item — see
    // PeerSyncRepository.deleteGroupOrigin's own doc; always deletable, same reasoning as
    // deleteMuleSource/deleteProgress above (a diagnostic view of someone else's own reports, not
    // this device's own sync bookkeeping).
    fun deletePeerActivityOrigin(raceGroupId: String, mode: HistoryMode, originDeviceId: String) {
        viewModelScope.launch { peerSyncRepository.deleteGroupOrigin(raceGroupId, mode, originDeviceId) }
    }

    // See BleConnectionLog.delete's own doc — always deletable, same reasoning as
    // deleteMuleSource/deleteProgress/deletePeerActivityOrigin above. Not suspend (a plain file
    // delete), so no viewModelScope.launch needed, unlike those three.
    fun deleteBleLog() = bleConnectionLog.delete()

    // Null when there's nothing recorded yet — RaceHistoryScreen only shows this item's row (and
    // so only offers tapping it) once BleConnectionLog.status is non-null, but this stays
    // defensive against the file disappearing between that check and the tap landing.
    fun shareBleLogIntent() = bleConnectionLog.shareIntent()

    // Bulk counterpart to deleteRace/deleteMuleSource above, for RaceHistoryScreen's own
    // "Delete stale" action. Reads historyItems.value fresh at call time — not whatever
    // snapshot the confirmation dialog was opened against — so an item that changed state
    // (e.g. a race going active) while the dialog was up is decided correctly. An active
    // LocalRace is simply skipped rather than routed through forceResetActiveModes the way
    // the single-item delete button does — a bulk sweep isn't the moment to force-reset
    // someone's still-running race out from under them.
    fun deleteAllStale() {
        viewModelScope.launch {
            for (item in historyItems.value.filter { it.isStaleAndDeletable() }) {
                when (item) {
                    is HistoryItemUi.LocalRace -> raceRepository.deleteRace(item.id)
                    is HistoryItemUi.MuleSource -> muleRepository.deleteSource(item.raceLabel, item.sourceDeviceId)
                    // Never actually reached — isStaleAndDeletable() always returns false for
                    // either of these, so the filter above already excludes them; listed only so
                    // this stays an exhaustive `when` rather than needing an `else`.
                    is HistoryItemUi.ProgressFile -> Unit
                    is HistoryItemUi.PeerActivity -> Unit
                    is HistoryItemUi.BleLogFile -> Unit
                    is HistoryItemUi.RaceAnnouncementItem -> Unit
                }
            }
        }
    }

    companion object {
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val container = appContainer()
                RaceHistoryViewModel(
                    container.raceRepository,
                    container.muleRepository,
                    container.progressRepository,
                    container.settingsRepository,
                    container.peerSyncRepository,
                    container.peerGroupDetector,
                    container.bleConnectionLog,
                )
            }
        }
    }
}
