package mobile.racemaster.entrylog

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.text.style.TextOverflow
import mobile.racemaster.peersync.PeerSyncEngine
import mobile.racemaster.platformstatus.BtPollingStatus
import mobile.racemaster.race.RaceProgressSummary
import mobile.racemaster.serverstatus.ServerStatusState
import mobile.racemaster.util.formatBibsExpectedText

/** The device/race/location/progress/sync/duplicate/outstanding-bib info block for Bibs Mode's
 *  header — tracks the "first bib number + runner count" range and dup/outstanding logic (see
 *  `data/repository/BibValidation.kt`). CP Mode used to share this exact block too, before it
 *  was removed (see TODO.md: "A rationalisation"). Rendered directly into whatever Column the
 *  caller already has open (no Column of its own) — matches how these lines were laid out inline
 *  in BibsModeScreen before this was extracted. Wraps [RaceProgressSummary] for the prefix common
 *  to every mode's own header (and Mode Picker's own summary), appending the dup-count badge into
 *  its "Next" row and then this own extra bib-specific lines below it. */
@Composable
fun EntryModeHeaderInfo(
    deviceName: String?,
    nearbyPeerNames: List<String> = emptyList(),
    pairedPeerNames: List<String> = emptyList(),
    raceLabel: String,
    raceLocation: String,
    nextSplitNumber: Int,
    dupCount: Int,
    unsyncedCount: Int,
    lastSyncedAtMillis: Long?,
    // Each caller's own mode-appropriate "N so far" text (see RaceProgressSummary.progressText's
    // own doc) — e.g. `formatBibsSoFarText`/`formatCpSoFarText` from util/ExpectedRunnersText.kt —
    // passed in pre-formatted since this composable is shared by both modes and can't itself know
    // which noun ("bibs" vs "checkpoint entries") applies.
    soFarText: String,
    expectedCount: Int,
    outstandingCount: Int,
    duplicateBibNumbers: List<Int>,
    outstandingBibs: List<Int>,
    unexpectedBibNumbers: List<Int>,
    serverStatus: ServerStatusState,
    btPollingStatus: BtPollingStatus,
    otherOpenLocations: List<String> = emptyList(),
    onGoToLocation: ((String) -> Unit)? = null,
    peerChoices: List<PeerSyncEngine.SelectablePeer> = emptyList(),
    onPeerSelectedChanged: ((shortDeviceId: Long, selected: Boolean) -> Unit)? = null,
) {
    RaceProgressSummary(
        deviceName = deviceName,
        nearbyPeerNames = nearbyPeerNames,
        pairedPeerNames = pairedPeerNames,
        raceLabel = raceLabel,
        raceLocation = raceLocation,
        nextSplitNumber = nextSplitNumber,
        unsyncedCount = unsyncedCount,
        lastSyncedAtMillis = lastSyncedAtMillis,
        serverStatus = serverStatus,
        btPollingStatus = btPollingStatus,
        progressText = soFarText,
        otherOpenLocations = otherOpenLocations,
        onGoToLocation = onGoToLocation,
        peerChoices = peerChoices,
        onPeerSelectedChanged = onPeerSelectedChanged,
        nextRowTrailingContent = {
            if (dupCount > 0) {
                Text(
                    text = "$dupCount dup${if (dupCount == 1) "" else "s"}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        },
    )
    formatBibsExpectedText(expectedCount, outstandingCount)?.let { text ->
        Text(text = text, style = MaterialTheme.typography.labelMedium)
    }
    if (duplicateBibNumbers.isNotEmpty()) {
        Text(
            text = "Dups: ${duplicateBibNumbers.joinToString(", ")}",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.error,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
    if (unexpectedBibNumbers.isNotEmpty()) {
        Text(
            text = "Unexpected: ${unexpectedBibNumbers.joinToString(", ")}",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.error,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
    // Only worth listing individually once few enough are left that the list is more useful
    // than just the count above.
    if (outstandingBibs.isNotEmpty() && outstandingCount <= 10) {
        Text(
            text = "Missing: ${outstandingBibs.joinToString(", ")}",
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
