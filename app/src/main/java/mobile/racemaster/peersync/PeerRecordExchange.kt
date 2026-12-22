package mobile.racemaster.peersync

import mobile.racemaster.entrylog.HistoryMode
import mobile.racemaster.mule.SyncRecord
import mobile.racemaster.mule.toSyncRecord
import mobile.racemaster.race.RaceRepository

/** The single place that decides what two paired phones tell each other and what they do with what they are told — used by both
 *  ends of the link ([PeerSyncEngine] as dialler, [mobile.racemaster.mule.PeripheralSyncService] as peripheral) and by every mode
 *  (Bibs at any location, Count, ...), so the two phones cannot drift apart.
 *
 *  Peer sync has one job: operator feedback. Each phone *reflects* the other's own rows, read-only, together with their sync state
 *  (so the partner's red/orange/green shows too). It is not an upstream route — each phone syncs its own rows to the mule, the web
 *  app or the server independently, and the web app de-duplicates — and one phone never acts on the other's entries (to change
 *  something the partner logged, the operator asks the author, and the change reflects back).
 *
 *  The two directions of one exchange are the same operation: [outbound] is what is sent, [inbound] what is done with what arrived. */
class PeerRecordExchange(
    private val raceRepository: RaceRepository,
    private val peerSyncRepository: PeerSyncRepository,
) {
    /** What to send the partner for [raceId]: this phone's own rows past [sinceLineNumber] (as of [raceStartedAtMillis], plus those
     *  already sent and confirmed since [syncedSinceMillis], which is how the partner's copy of their sync state stays current), and
     *  the rows it relays from third phones past [sinceByOrigin]. */
    suspend fun outbound(
        raceId: Long,
        groupKey: String,
        mode: HistoryMode,
        partnerDeviceId: String,
        raceStartedAtMillis: Long?,
        sinceLineNumber: Long,
        sinceByOrigin: Map<String, Long>,
        syncedSinceMillis: Long,
    ): List<SyncRecord> {
        val own = raceRepository.getPeerHistorySinceLineNumber(raceId, sinceLineNumber, syncedSinceMillis)
            .map { it.toSyncRecord(raceStartedAtMillis) }
        return own + peerSyncRepository.relayedRecordsSince(groupKey, mode, partnerDeviceId, sinceByOrigin)
    }

    /** Takes in [records] received from the partner [senderDeviceId]/[senderDeviceName]: merged for display, nothing more. */
    suspend fun inbound(
        groupKey: String,
        mode: HistoryMode,
        senderDeviceId: String,
        senderDeviceName: String,
        ownDeviceId: String,
        records: List<SyncRecord>,
    ) {
        if (records.isEmpty()) return
        peerSyncRepository.mergeRecords(groupKey, mode, senderDeviceId, senderDeviceName, ownDeviceId, records)
    }
}
