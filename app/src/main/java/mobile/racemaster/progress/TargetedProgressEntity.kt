package mobile.racemaster.progress

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

// Mule's targeted-relay inbox: a progress payload this device is holding only to forward on to
// some OTHER device ([targetDeviceId]), never its own race — the progress-delivery counterpart
// to [PulledRecordEntity]'s own pulled-records inbox for records (see that entity's own doc for
// the shape this deliberately mirrors: a flat holding table, not hung off a RaceEntity, since a
// pure relay hop has no race of its own). A phone receives one of these via
// PROGRESS_CHARACTERISTIC_UUID whenever the payload's own targetDeviceId doesn't match its own
// device id — see mobile.racemaster.mule.PeripheralSyncService.handleProgressPayload — which
// means "forward this on, don't adopt it" (a targetDeviceId that DOES match is the adoption
// trigger instead — see mobile.racemaster.race.RaceRepository.adoptRaceIdentity, no
// inbox row involved there at all). Unique on targetDeviceId: only the most recently received
// envelope for a given target is held — a newer one is folded into it (see mergePages) so pages
// that arrive before the first has been handed on are not lost.
@Entity(tableName = "targeted_progress", indices = [Index("targetDeviceId", unique = true)])
data class TargetedProgressEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val targetDeviceId: String,
    // The wire ProgressPayload (pages of the sender's log, already in delta form against whatever
    // vector the sender used), with its adoption fields — this device never interprets the pages,
    // only re-serves them, split into small pages, to whichever hop it hands off to next (see
    // MuleSyncEngine's own targeted-delivery call sites).
    val payloadJson: String,
    val receivedAtMillis: Long,
)
