package mobile.racemaster.platformstatus

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import mobile.racemaster.serverstatus.ServerStatusLine
import mobile.racemaster.util.formatTimeOfDay

/** Shared "Last BT transaction: HH:MM" line for Time/Bibs/CP mode — any successful BT exchange,
 *  either direction (see [BluetoothStateRepository.lastPolledAtMillis]'s own doc), so it
 *  indicates BT is alive regardless of whether this device happens to be the one polling or the
 *  one being polled right now, mirroring [ServerStatusLine]'s own shape (one state object in,
 *  one line out). [BtPollingStatus.advertisingWarning] — a definite, actively-detected failure,
 *  not a bare elapsed time — takes over the whole line when present, since a device that isn't
 *  even advertising couldn't be polled by anyone regardless of what
 *  [BtPollingStatus.lastPolledAtMillis] last said. Otherwise plain, uncoloured text, same
 *  "operator judges staleness by eye" reasoning [mobile.racemaster.localserver.WifiWebAppStatusRepository]'s
 *  own doc establishes for the equivalent Mule Mode signal — deliberately no computed
 *  live "stopped" threshold here, which would need its own ticker to actually update once
 *  minutes pass with no further transaction, unlike this line, which already recomposes
 *  whenever a fresh one bumps the timestamp it's reading.
 *
 *  A second, separate warning line appears below whenever [BtPollingStatus.locationServicesEnabled]
 *  is false (see [mobile.racemaster.platformstatus.LocationStateRepository]'s own doc for why this
 *  silently blinds BLE scanning fleet-wide, unrelated to whether Bluetooth itself is on) —
 *  always shown alongside, never instead of, the line above: being unable to scan for others
 *  says nothing about whether this device's own advertising/polling is working.
 *
 *  [BtPollingStatus.bluetoothOff] instead appends a red " — Bluetooth off" suffix onto the same
 *  "Last BT transaction" line, rather than replacing it or adding a third line — direct feedback:
 *  a plain "Last BT transaction: never" on this line went unnoticed in the field (indistinguishable
 *  by eye from "nobody's nearby yet"), so the fix keeps the familiar line and makes the actual
 *  cause impossible to miss on it, instead of growing the line count further. */
@Composable
fun BtPollingStatusLine(status: BtPollingStatus, modifier: Modifier = Modifier) {
    Column(modifier = modifier) {
        // See ServerStatusLine's own identical reasoning for reading locale via
        // LocalConfiguration rather than Locale.getDefault().
        val locale = LocalConfiguration.current.locales[0]
        val lastPolledText = status.lastPolledAtMillis?.let { formatTimeOfDay(it, locale) } ?: "never"
        if (status.bluetoothOff) {
            Text(
                buildAnnotatedString {
                    append("Last BT transaction: $lastPolledText")
                    withStyle(SpanStyle(color = MaterialTheme.colorScheme.error)) {
                        append(" — Bluetooth off")
                    }
                },
                style = MaterialTheme.typography.labelMedium,
            )
        } else if (status.advertisingWarning != null) {
            Text(status.advertisingWarning, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error)
        } else {
            Text("Last BT transaction: $lastPolledText", style = MaterialTheme.typography.labelMedium)
        }
        DataTransferStatusLine(status.dataTransfers, locale)
        if (!status.locationServicesEnabled) {
            Text(
                "Location services off — nearby devices won't be found",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

/** Plain "Bluetooth: ON/OFF" line reflecting the OS radio itself (see
 *  [BtPollingStatus.radioEnabled]'s own doc) — a separate, standalone line from
 *  [BtPollingStatusLine] rather than folded into it, since that one's "Last polled by BT" text is
 *  about whether anyone's actually been seen polling, not about the radio's own on/off state; the
 *  two can and do diverge (a device polled minutes ago, then the operator background-toggled
 *  Bluetooth off, still shows a "last polled" time that was true when it happened). Same
 *  "ON"/"OFF" wording as Mule Mode's own ConnectivityStatusText, for consistency app-wide. */
@Composable
fun BluetoothRadioStatusLine(status: BtPollingStatus, modifier: Modifier = Modifier) {
    if (status.radioEnabled) {
        Text("Bluetooth: ON", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, modifier = modifier)
    } else {
        Text(
            "Bluetooth: OFF — turn on Bluetooth in system settings",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.error,
            modifier = modifier,
        )
    }
}

/** The text of the data-transfer line: the latest server or WiFi transfer, e.g.
 *  "Last WiFi transfer: 12:41 · 30 new". [repeated] is the part to colour as a warning (records that
 *  moved although the receiver held them): the latest transfer's own repeats, else the running total
 *  when an earlier one repeated, so a repeat is not hidden by the next clean transfer. */
internal data class DataTransferLineText(val plain: String, val repeated: String)

internal fun dataTransferLineText(state: DataTransferState, locale: java.util.Locale): DataTransferLineText {
    val last = state.last ?: return DataTransferLineText("Last server/WiFi transfer: never", "")
    val plain = "Last ${last.channel.label} transfer: ${formatTimeOfDay(last.atMillis, locale)} · ${describeTransfer(last)}"
    return when {
        last.repeated > 0 -> DataTransferLineText(plain, "")
        state.repeatedTotal > 0 -> DataTransferLineText(plain, " · ${state.repeatedTotal} repeated earlier")
        else -> DataTransferLineText(plain, "")
    }
}

/** One line under "Last BT transaction": whether data is moving by server or WiFi, how much of it
 *  was new, and (in the error colour) any that was a repeat. See [DataTransferLog]. */
@Composable
fun DataTransferStatusLine(state: DataTransferState, locale: java.util.Locale, modifier: Modifier = Modifier) {
    val text = dataTransferLineText(state, locale)
    val warn = state.last?.repeated?.let { it > 0 } == true
    Text(
        buildAnnotatedString {
            if (warn) {
                // The whole line carries the repeat, so the whole line takes the warning colour.
                withStyle(SpanStyle(color = MaterialTheme.colorScheme.error)) { append(text.plain) }
            } else {
                append(text.plain)
                if (text.repeated.isNotEmpty()) withStyle(SpanStyle(color = MaterialTheme.colorScheme.error)) { append(text.repeated) }
            }
        },
        style = MaterialTheme.typography.labelMedium,
        modifier = modifier,
    )
}
