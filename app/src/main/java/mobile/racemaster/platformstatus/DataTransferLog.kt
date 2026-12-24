package mobile.racemaster.platformstatus

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import mobile.racemaster.clocksync.AppClock

/** Where a data transfer went over. Bluetooth has its own record (see
 *  [BluetoothStateRepository.lastPolledAtMillis]); these are the other two. */
enum class DataChannel(val label: String) {
    SERVER("server"),
    WIFI("WiFi"),
}

/** One transfer that moved records, in either direction. [offered] is how many records the transfer
 *  carried; [newRecords] how many of them the receiver did not already hold, or null when this phone
 *  cannot tell (it only knows what it sent). Whatever is offered beyond [newRecords] is a repeat: data
 *  that moved again although the receiver had it, which the delta rule says should never happen. */
data class DataTransfer(
    val channel: DataChannel,
    val atMillis: Long,
    val offered: Int,
    val newRecords: Int?,
) {
    val repeated: Int get() = if (newRecords == null) 0 else (offered - newRecords).coerceAtLeast(0)
}

/** What the status line shows: the latest transfer on each channel, the latest of the two, and how
 *  many records have been repeated since the app started (kept so a repeat is not hidden by the next
 *  clean transfer). */
data class DataTransferState(
    val lastServer: DataTransfer? = null,
    val lastWifi: DataTransfer? = null,
    val repeatedTotal: Int = 0,
) {
    val last: DataTransfer? get() = listOfNotNull(lastServer, lastWifi).maxByOrNull { it.atMillis }
}

/** "12 new", "30 new, 500 repeated", or "12 sent" when the receiver's side is unknown. */
fun describeTransfer(transfer: DataTransfer): String = when {
    transfer.newRecords == null -> "${transfer.offered} sent"
    transfer.repeated == 0 -> "${transfer.newRecords} new"
    else -> "${transfer.newRecords} new, ${transfer.repeated} repeated"
}

/**
 * Every server and WiFi transfer, so what moves is visible and a transfer that carries data the
 * receiver already had stands out. Bluetooth transfers are shown by Mule Mode's transfer lines; the
 * Bluetooth timestamp line is separate. Zero-record exchanges (a status check, an empty reply) are
 * not transfers and are not recorded. Safe to call from any thread.
 */
class DataTransferLog(private val clock: () -> Long = AppClock::nowMillis) {
    private val _state = MutableStateFlow(DataTransferState())
    val state: StateFlow<DataTransferState> = _state.asStateFlow()

    private val _active = MutableStateFlow<List<String>>(emptyList())

    /** What is moving right now (WiFi requests being served), one text line each. */
    val active: StateFlow<List<String>> = _active.asStateFlow()

    fun record(channel: DataChannel, offered: Int, newRecords: Int?) {
        if (offered <= 0) return
        val transfer = DataTransfer(channel, clock(), offered, newRecords?.coerceIn(0, offered))
        _state.update { state ->
            val withLast = when (channel) {
                DataChannel.SERVER -> state.copy(lastServer = transfer)
                DataChannel.WIFI -> state.copy(lastWifi = transfer)
            }
            withLast.copy(repeatedTotal = state.repeatedTotal + transfer.repeated)
        }
    }

    /** Shows [description] while [block] runs. Several can run at once. */
    suspend fun <T> whileActive(description: String, block: suspend () -> T): T {
        _active.update { it + description }
        try {
            return block()
        } finally {
            _active.update { current ->
                val at = current.indexOf(description)
                if (at < 0) current else current.toMutableList().also { it.removeAt(at) }
            }
        }
    }
}
