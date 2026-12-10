package mobile.racemaster.progress

import androidx.room.Entity

// One author's log for one LOCAL race, as received (and folded — see foldRecords): the source of truth
// for a race's progress. [ProgressEntity] is the readable view derived from these. Rows hold the
// records as JSON (a List<ProgressRecord>) in the same "store the wire shape, decode on read" way
// PulledRecordEntity.payloadJson does. [upTo] is the highest line held — this author's entry in the
// vector reported to senders — kept as a column so it is readable without decoding the log.
//
// Not foreign-keyed to RaceEntity, for the same reason ProgressEntity is not.
@Entity(tableName = "progress_log", primaryKeys = ["raceId", "author"])
data class ProgressLogEntity(
    val raceId: Long,
    val author: String,
    val recordsJson: String,
    val upTo: Long,
)
