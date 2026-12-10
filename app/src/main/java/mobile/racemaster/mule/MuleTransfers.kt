package mobile.racemaster.mule

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What a Mule-mode transfer is doing, for the line the Mule screen shows while it runs. */
enum class TransferKind {
    /** Dialing / reading a peer, before (or between) the data phases of a visit. */
    VISIT,
    /** Pulling a peer's history records over Bluetooth. */
    PULL,
    /** A pull with no records outstanding, made only to hand a peer the confirmation it is owed. */
    CONFIRM,
    /** Writing race progress (the per-author logs) to a peer over Bluetooth. */
    SEND_PROGRESS,
    /** Handing a peer progress that was addressed to another device (the relay inbox). */
    RELAY_PROGRESS,
    /** Pushing history records to the server over HTTP. */
    SERVER_PUSH,
    /** Fetching a race's progress from the server over HTTP. */
    SERVER_FETCH,
}

/** One transfer in flight. [total] is null when it is not known up front (a server fetch only learns
 *  there is more as it goes); [done] and [total] count records. [peer] is a device name for the
 *  Bluetooth kinds and a race label for the server kinds. */
data class MuleTransfer(
    val kind: TransferKind,
    val peer: String,
    val done: Int = 0,
    val total: Int? = null,
) {
    /** 0f..1f when the total is known, null for an indeterminate bar. */
    val fraction: Float?
        get() = total?.takeIf { it > 0 }?.let { (done.toFloat() / it).coerceIn(0f, 1f) }

    /** The line shown on screen. */
    fun describe(): String {
        val of = if (total != null) "$done of $total records" else "$done records"
        return when (kind) {
            TransferKind.VISIT -> "Talking to $peer…"
            TransferKind.PULL -> "Pulling from $peer: $of"
            TransferKind.CONFIRM -> "Confirming delivery to $peer…"
            TransferKind.SEND_PROGRESS -> "Sending race progress to $peer: $of"
            TransferKind.RELAY_PROGRESS -> "Relaying progress to $peer: $of"
            TransferKind.SERVER_PUSH -> "Pushing $peer to the server: $of"
            TransferKind.SERVER_FETCH -> "Fetching progress for $peer from the server: $of"
        }
    }
}

/**
 * What is transferring right now, one slot per independent activity. A Bluetooth visit takes one
 * slot per peer (one visit runs at a time, see [MuleSyncEngine]'s visit gate, and its phases replace
 * each other in its slot); the server push and the server fetch take their own, so a Bluetooth pull
 * and a server push that run side by side show as two lines. Slots keep the order they first
 * appeared in. Safe to call from any thread.
 */
class TransferTracker {
    private var slots: Map<String, MuleTransfer> = emptyMap()

    private val _active = MutableStateFlow<List<MuleTransfer>>(emptyList())
    val active: StateFlow<List<MuleTransfer>> = _active.asStateFlow()

    @Synchronized
    fun set(slot: String, transfer: MuleTransfer) {
        slots = slots + (slot to transfer)
        _active.value = slots.values.toList()
    }

    @Synchronized
    fun clear(slot: String) {
        if (slot !in slots) return
        slots = slots - slot
        _active.value = slots.values.toList()
    }

    @Synchronized
    fun clearAll() {
        slots = emptyMap()
        _active.value = emptyList()
    }
}
