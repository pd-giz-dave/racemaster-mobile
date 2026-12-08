package mobile.racemaster.entrylog

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import mobile.racemaster.race.RaceEntity

// Unified history table for both Time Mode and Bibs Mode — replaces the old separate
// finish_splits/bib_entries tables. A single race can legitimately hold rows of both `mode`s
// (nothing in the app prevents switching AppMode without starting a new race), and both
// families already shared one RaceEntity.nextLineNumber sequence even before this merge — this
// table just lets that shared sequence actually be queried/rendered as one true chronology
// instead of two separately-sorted lists.
@Entity(
    tableName = "history_lines",
    foreignKeys = [
        ForeignKey(
            entity = RaceEntity::class,
            parentColumns = ["id"],
            childColumns = ["raceId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("raceId")],
)
data class HistoryLineEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val raceId: Long,
    // Which family this row belongs to — see HistoryMode's doc.
    val mode: HistoryMode,
    val action: HistoryAction,
    // Non-null for a Bibs-family row whose action is in BIB_REQUIRED_ACTIONS, or for a Bibs
    // UNDO marker (copied from the root row it hides, purely so the marker itself can display
    // which bib got undone) — never meaningful for any other action.
    val bibNumber: Int? = null,
    // Null for a RETIRE row (never crosses any timing point — see
    // EntryLogModeEngine.NO_SPLIT_ACTIONS), or a STOP/RESET row in any mode (boundary markers
    // meant for the web app's own later segmentation, not real logged entries — see
    // TimeModeRepository.stopStopwatch/resetStopwatch and EntryLogModeEngine.stop/reset). None
    // of these get a splitNumber nor consume the shared counter, so the very next real crossing
    // still gets the number it would otherwise have gotten. Every other action, including the
    // fixed START/CLOCK start marker, still gets one — for a CP-mode PASS row in particular,
    // this is a plain running count ("how many have passed since Start/Reset"), not a real
    // timing split (CP's own checkpoint is never paired with a Time Mode device the way Bibs
    // Mode's finish line is).
    val splitNumber: Int?,
    // Permanent, ascending, race-wide history position — see RaceEntity.nextLineNumber.
    // Assigned once at insert, immutable afterward, never reused even if this row is deleted.
    // Doubles as this row's own sync/dedup identity once it leaves this device (see SyncRecord's
    // own doc): unique only within this device's own race (every phone starts its own sequence
    // at 1), which is exactly why a puller/relay/server always pairs it with whichever device
    // context it's already carrying (DeviceInfo.deviceName, PulledRecordEntity.sourceDeviceId,
    // or a server file already scoped to one device) rather than needing a separately-generated
    // globally-unique id on every row.
    val lineNumber: Long,
    // Non-null means this row is either an edit-echo (a full copy of an earlier row with the
    // edited field(s) changed) or an undo-marker (action == UNDO) hiding its target — in both
    // cases this always points at the original ROOT row's lineNumber, never at an intermediate
    // echo, so reconstructing "what's currently visible" only ever needs one level of grouping.
    // See HistoryFold.foldLatestVisible.
    val refLineNumber: Long? = null,
    // Operator free-text only, from now on — Time Mode's markers used to be smuggled through
    // this same column via reserved strings; they now live in `action` instead.
    val note: String? = null,
    val timestampMillis: Long,
    // HistoryAction.LOCATION rows only — what to restore this mode's own display split counter
    // and RaceEntity.location back to if this marker is ever undone. Local-only bookkeeping,
    // deliberately never sent on the wire (not part of SyncRecord/SyncRecordMapping.toSyncRecord)
    // — a relocation's own forward-facing location already travels via `note`, and no other
    // device/the web app ever needs to know what a phone's location used to be before a move it
    // may since have undone. Reusing `splitNumber` for priorSplitCounter would be unsafe: the web
    // app's own showDeviceModal groups Bibs/Time rows for display by splitNumber, and an
    // arbitrary restore-integer here could collide with a genuine bib/split entry sharing that
    // number and get wrongly paired into the same row there.
    val priorSplitCounter: Int? = null,
    val previousLocation: String? = null,
    // HistoryAction.LOCATION rows only — mirrors previousLocation, but for RaceEntity.mode: what
    // to restore it to if this marker (now always paired with the MODE_START right after it, see
    // RaceRepository.recordModeStart) is ever undone. Null for a brand-new race's very own first
    // LOCATION+MODE_START pair (nothing chosen yet before it) — restoring null is correct there
    // too, leaving the race back in "no mode chosen" state.
    val previousMode: String? = null,
    // Non-null once this line is confirmed at a genuine data sink — the racemaster server, or
    // a Bluetooth device that identifies as one (see LineSyncEntity.isSink) — the green
    // threshold. Deliberately NOT set just because some device (mule or otherwise) has taken a
    // relay copy of this line; that intermediate "relayed but not yet sink-confirmed" (orange)
    // state is instead read off whether any LineSyncEntity row exists at all for this line,
    // regardless of isSink — see RaceRepository.observeLineSyncs and each mode's own
    // ViewModel-level LineSyncState computation.
    val syncedAtMillis: Long? = null,
    // No per-row deviceName: every row in a race's local history was always written by this
    // same physical device (Mule-pulled records live in the wholly separate PulledRecordEntity
    // table, never merged back in) — see RaceEntity.createdByDeviceName, which is what outgoing
    // wire records source their deviceName from instead.
)
