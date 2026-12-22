# entrylog

The shared ledger. Time, Bibs, Count and Close modes all record into one append-only table of history
lines, so a race is one true chronology across devices and modes. Nothing is ever edited in place:
Undo and Edit append new rows that reference the row they affect, and the screens reconstruct what is
currently visible by folding the rows.

## Structure

**Data**

| File | Role |
|---|---|
| `HistoryLineEntity.kt`, `HistoryLineDao.kt` | The ledger table and its queries. |
| `GoNote.kt` | The `GO` row: what its note names (`GoTarget`), the actions GO may re-stamp, and the staged/GO'd state a row shows. |
| `HistoryAction.kt`, `HistoryMode.kt` | What a row records (split, bib, pass, retire, undo, count, close …) and which mode family it belongs to. |
| `LineSyncEntity.kt`, `LineSyncDao.kt` | Which device or server each line has been delivered to. |

**Logic**

| File | Role |
|---|---|
| `EntryLogModeEngine.kt` | Per-mode recording, undo, edit, stop and reset over the ledger; shared by Time and Bibs. |
| `HistoryFold.kt` | Reconstructs the current segment from the raw append-only rows. |
| `LineSyncState.kt` | The red / orange / green delivery cue for one line. |
| `HistoryActionLabels.kt` | The note text a row should display. |

**UI shared by the modes**

`EntryLogList.kt`, `EntryLogEditing.kt`, `EntryModeHeaderInfo.kt`, `HistoryLineRow.kt`,
`HistoryRowStyle.kt`, and the single-entry editor `EditEntryScreen.kt` / `EditEntryViewModel.kt`.

## Connections

Used by almost every feature. Depends on `race`, `settings`, `progress`, `uikit`, `util`.

Tests: `HistoryModeTest`, `HistoryFoldTest`, `LineSyncStateTest`, `HistoryLineRowTest`,
`HistoryActionLabelsTest`; instrumented `HistoryLineDaoTest`.
