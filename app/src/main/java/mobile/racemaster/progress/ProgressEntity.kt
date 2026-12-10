package mobile.racemaster.progress

import androidx.room.Entity
import androidx.room.PrimaryKey

// One row per LOCAL race — the readable view of the race's progress logs (see ProgressLogEntity and
// docs/progress-log.md): the header, plus one ProgressEntry per registered runner, folded from every
// author's log each time a page is applied. Persisted so it survives a race switch or app restart,
// unlike ProgressRepository's own in-memory `current` cache (which only ever holds the active race).
// This is what lets the Races page list/view/delete progress independently of which race happens to
// be active right now — see ProgressRepository.observeStored/delete.
//
// Deliberately NOT foreign-keyed/cascade-deleted against RaceEntity: a locally-recorded race and
// the server-side progress data pulled for it are two genuinely independent things (the same
// reasoning PulledRecordEntity's own doc gives for staying separate from a local race's own
// history) — deleting one must never silently take the other with it, and an operator who's
// already deleted their local race history may still want to keep the bib-allocations/progress
// snapshot around for reference.
//
// entriesJson is the entries list only (List<ProgressEntry>, via kotlinx.serialization), mirroring
// PulledRecordEntity.payloadJson's own "store the wire shape verbatim, decode back on read" pattern
// rather than needing a Room TypeConverter for the nested Map<String, String> inside each entry.
// [generatedAt] is the ISO time of the newest fact, [course]/[timingMethod] come from the header.
@Entity(tableName = "progress")
data class ProgressEntity(
    @PrimaryKey val raceId: Long,
    val raceLabel: String,
    val generatedAt: String,
    val raceName: String,
    val raceDate: String,
    val course: String,
    val timingMethod: String,
    val entriesJson: String,
    val storedAtMillis: Long,
)
