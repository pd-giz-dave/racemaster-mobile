package mobile.racemaster.bibsmode

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import mobile.racemaster.entrylog.GoState
import mobile.racemaster.entrylog.HistoryRowTrailingLines
import mobile.racemaster.entrylog.LineSyncState
import mobile.racemaster.entrylog.formatSplitRef
import mobile.racemaster.entrylog.historyRowModifier
import mobile.racemaster.entrylog.rowColorFor

/** One line per Bibs/CP Mode entry — split number, bib, type, note — the live screen's own
 *  current-segment view (Race History uses the separate, more detailed HistoryLineRow instead,
 *  since it needs to show every mode/segment together). Sync state is shown by coloring the row
 *  (see rowColorFor) rather than a separate status line, keeping rows compact enough that more
 *  fit on screen at once. [onClick] is left null in read-only contexts — the row just isn't
 *  clickable there. */
@Composable
fun BibEntryRow(
    splitNumber: Int?,
    bibNumber: Int?,
    typeLabel: String,
    note: String?,
    dupSplitRefs: List<Int?>,
    syncState: LineSyncState,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    syncedToLabel: String? = null,
    editedFromLineNumber: Long? = null,
    expectationWarning: String? = null,
    go: GoState? = null,
    compact: Boolean = false,
) {
    val rowColor = rowColorFor(syncState)
    val mainStyle = if (compact) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge
    Column(modifier = modifier.historyRowModifier(onClick)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(formatSplitRef(splitNumber), style = mainStyle, color = rowColor, modifier = Modifier.width(if (compact) 32.dp else 40.dp))
            Text(bibNumber?.toString() ?: "–", style = mainStyle, color = rowColor, modifier = Modifier.width(if (compact) 40.dp else 48.dp))
            if (compact) {
                // The narrow half of a two-column list: the type and GO label are never wrapped or cut; the note (for a reflected
                // entry, the other phone's name) goes on the line below, under the type, where it has the full width.
                Text(typeLabel, style = mainStyle, color = rowColor, maxLines = 1, softWrap = false)
                GoLabel(go, rowColor)
            } else {
                Text(typeLabel, style = mainStyle, color = rowColor, modifier = Modifier.weight(1f))
                GoLabel(go, rowColor)
                if (!note.isNullOrBlank()) {
                    Text(note, style = MaterialTheme.typography.bodySmall, color = rowColor, modifier = Modifier.weight(1f))
                }
            }
        }
        if (compact && !note.isNullOrBlank()) {
            // Indented to the type column: split (32) + bib (40) + the two 8 dp gaps.
            Text(
                note, style = MaterialTheme.typography.labelSmall, color = rowColor, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth().padding(start = 88.dp),
            )
        }
        HistoryRowTrailingLines(
            rowColor,
            dupSplitRefs = dupSplitRefs,
            expectationWarning = expectationWarning,
            editedFromLineNumber = editedFromLineNumber,
            syncedToLabel = syncedToLabel,
        )
    }
}

// Whether GO has landed on a start: "GO" once pressed (by this phone or its pair), "staged" until then. Nothing for any other row.
@Composable
private fun GoLabel(go: GoState?, color: androidx.compose.ui.graphics.Color) {
    when (go) {
        GoState.GOED -> Text("GO ✓", style = MaterialTheme.typography.labelMedium, color = color, maxLines = 1, softWrap = false)
        GoState.STAGED -> Text("staged", style = MaterialTheme.typography.labelSmall, color = color, maxLines = 1, softWrap = false)
        null -> Unit
    }
}
