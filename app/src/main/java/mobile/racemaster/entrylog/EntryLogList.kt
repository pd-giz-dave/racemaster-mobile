package mobile.racemaster.entrylog

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import mobile.racemaster.bibsmode.BibEntryRow
import mobile.racemaster.uikit.ListClickGuard

/** One live-screen entry — Bibs Mode's own current-segment list shape (a split number acting as
 *  a running count since Start/Reset, an optional bib number, an action type, an optional note,
 *  duplicate flags, an expectation warning, and sync state). CP Mode used to share this exact
 *  shape too, before it was removed (see TODO.md: "A rationalisation"). */
data class EntryLogUi(
    val id: Long,
    val bibNumber: Int?,
    val splitNumber: Int?,
    val type: HistoryAction,
    val note: String?,
    val dupSplitRefs: List<Int?>,
    val syncState: LineSyncState,
    // See mobile.racemaster.bibsmode.unexpectedBibWarning — null unless this bib was
    // recorded outside this location's expected set, flagged rather than rejected.
    val expectationWarning: String? = null,
    // The other phone's name when this row was recorded by the paired peer and merely listed here (see
    // mobile.racemaster.bibsmode.peerEntries): read-only, so never clickable. Null for this phone's own rows.
    val origin: String? = null,
    // Null except for a start (or a mass-start marker) listed at the Start location: whether GO has been pressed for it yet.
    val go: GoState? = null,
)

/** Bibs Mode's own live current-segment entry list — auto-scrolls to the newest entry (list
 *  index 0, since entries are already newest-first) whenever one is added. Stop/Reset marker
 *  rows are never clickable/editable — retyping either one's own type/note would break every
 *  query keyed off it (the repository also refuses this as a backstop, but the UI shouldn't
 *  offer it at all). A Clock row (written by Bibs' own start — see
 *  BibsModeRepository.startBibsMode) stays clickable via its own dedicated time-only edit form
 *  (see [mobile.racemaster.entrylog.EditEntryScreen]). */
@Composable
fun EntryLogList(
    entries: List<EntryLogUi>,
    onEntryClick: (EntryLogUi) -> Unit,
    modifier: Modifier = Modifier,
    clickGuard: ListClickGuard? = null,
    // Smaller type for a list squeezed into half the width (see BibEntryRow's compact).
    compact: Boolean = false,
) {
    val listState = rememberLazyListState()
    LaunchedEffect(entries.firstOrNull()?.id) {
        if (entries.isNotEmpty()) listState.scrollToItem(0)
    }
    LazyColumn(
        state = listState,
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        items(entries, key = { it.id }) { entry ->
            val isMarkerRow = entry.type == HistoryAction.RESET || entry.type == HistoryAction.LOCATION
            BibEntryRow(
                splitNumber = entry.splitNumber,
                bibNumber = entry.bibNumber,
                typeLabel = entry.type.displayName(),
                note = entry.origin ?: entry.note,
                dupSplitRefs = entry.dupSplitRefs,
                syncState = entry.syncState,
                expectationWarning = entry.expectationWarning,
                go = entry.go,
                compact = compact,
                onClick = if (isMarkerRow || entry.origin != null || clickGuard?.isSuppressed == true) null else { { onEntryClick(entry) } },
            )
        }
    }
}
