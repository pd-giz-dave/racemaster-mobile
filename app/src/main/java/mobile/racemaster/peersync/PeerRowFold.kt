package mobile.racemaster.peersync

import mobile.racemaster.entrylog.currentSegmentRows

// The wire spellings (HistoryAction.toServerAction) of the rows that shape a segment rather than being entries.
private const val WIRE_LOCATION = "Location"
private const val WIRE_RESET = "Reset"
private const val WIRE_UNDO = "Undo"
private val WIRE_DISPLAY_EXCLUDED = setOf("ModeStart", "NewRace", "Reset", "Ping")

/**
 * The peer rows that are currently in force: each origin's own rows folded the way this device's own are
 * ([currentSegmentRows]) — an edit echo (a retag, or a Bibs GO re-stamping a start time) replaces the row it refers to, an
 * undo hides it, and only the origin's current segment (after its latest relocation, minus what a Reset closed) is kept.
 * Without this a peer's edited start showed up twice and was flagged as a duplicate of itself.
 *
 * Done per origin because a row's line number and reference only mean something within its own origin's sequence (see
 * [PeerSeenRecordEntity.lineNumber]). Rows merged before schema 44 have no reference, so they fold to themselves.
 */
fun foldPeerRows(rows: List<PeerSeenRecordEntity>): List<PeerSeenRecordEntity> =
    rows.groupBy { it.originDeviceId }.values.flatMap { originRows ->
        currentSegmentRows(
            rawRows = originRows,
            lineNumberOf = { it.lineNumber },
            refLineNumberOf = { it.refLineNumber },
            noteOf = { it.note },
            isLocationMarker = { it.action == WIRE_LOCATION },
            isResetMarker = { it.action == WIRE_RESET },
            isUndoMarker = { it.action == WIRE_UNDO },
            isDisplayExcluded = { it.action in WIRE_DISPLAY_EXCLUDED },
        )
    }
