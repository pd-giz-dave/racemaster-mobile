package mobile.racemaster.mule

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import mobile.racemaster.ble.AdvertisementDto
import mobile.racemaster.clocksync.AppClock
import mobile.racemaster.progress.ProgressVector

/**
 * Wraps a [TimeoutCancellationException] caught immediately at its own call site inside
 * [MulePullClient]'s connect/pull functions, tagged with which [phase] was still pending when
 * the timeout fired — see each call site's own doc for its exact phase names ("connecting",
 * "negotiating MTU", "reading", "requesting", "collecting the pulled data", "acking", ...).
 * Shared across [MulePullClient.readDeviceInfoOnce], [MulePullClient.pull], and
 * [MulePullClient.pullRelayManifest]/[MulePullClient.collectChunkedResponse] rather than each
 * inventing its own tagging scheme, since they're all diagnosing the exact same underlying
 * question — which specific GATT operation against a real device isn't completing. Deliberately
 * never thrown for [MulePullClient.readDeviceInfoOnce]'s own trailing ack-write phase — see that
 * phase's own doc for why a stuck ack is caught and swallowed there instead of failing the whole
 * call the way every other phase does. `internal`, not `private`, so [describeConnectFailure] in
 * MuleSyncEngine.kt (same package) can pattern-match on it to give a more specific label than
 * the bare "timeout" it falls back to for anything else that throws a plain, untagged
 * [TimeoutCancellationException].
 */
/** A [DeviceInfo] read that had to arrive in pieces (it was longer than one read response on this
 *  link — see [singleReadLimit]) and came back undecodable: the pieces were reassembled wrongly.
 *  Raised instead of the bare decode error, so the cause is named rather than showing up as
 *  garbage JSON. */
internal class OversizedReadException(val size: Int, val singleReadLimit: Int, cause: Throwable) :
    Exception("DeviceInfo is $size bytes but this connection carries only $singleReadLimit per read; it arrived in pieces and couldn't be decoded", cause)

internal fun decodeDeviceInfo(bytes: ByteArray, negotiatedMtu: Int?, json: Json): DeviceInfo {
    val limit = singleReadLimit(negotiatedMtu)
    return try {
        json.decodeFromString<DeviceInfo>(String(bytes, Charsets.UTF_8))
    } catch (e: SerializationException) {
        if (bytes.size >= limit) throw OversizedReadException(bytes.size, limit, e) else throw e
    } catch (e: IllegalArgumentException) {
        if (bytes.size >= limit) throw OversizedReadException(bytes.size, limit, e) else throw e
    }
}

internal class MulePhaseTimeoutException(val phase: String, cause: TimeoutCancellationException) : Exception("timed out $phase", cause)

/**
 * Whether progress held for [deliveryRaceLabel] is worth paging out to a peer whose own freshly-read
 * DeviceInfo reported [peerRaceLabel] — the gate behind [MulePullClient.readDeviceInfo]'s own
 * progressToDeliver param. False when the peer is tracking a different race entirely (delivering
 * here would be actively wrong, not just wasteful). Whether it already holds everything is decided
 * by paging from its reported vector: nothing to send means no write at all. Pulled out as a
 * top-level pure function, matching [computeRequestKey]/[ackBatches]'s own precedent, so this
 * decision is directly testable without a live BLE connection.
 */
internal fun shouldDeliverProgress(peerRaceLabel: String, deliveryRaceLabel: String): Boolean =
    peerRaceLabel == deliveryRaceLabel

/**
 * Deterministically identifies one "give me your data since X" ask so a responder that's
 * already answered it once — e.g. this same puller retrying after a dropped connection, or
 * this same auto-sync tick asking again before its own cursor has advanced — can recognize and
 * replay its cached answer (see PeripheralSyncService's request-response cache) instead of
 * redoing the work. Deliberately NOT a fresh random value per call: a random key could never
 * collide with itself, so could never actually get deduped. Scoped to [pullerDeviceId] so two
 * genuinely different requesters asking the same target for the same data always get their own
 * independent key — each still needs its own real stream + ack cycle regardless of how often
 * the underlying data happens to repeat; this is responder-side work-avoidance for repeats of
 * the *same* ask, not cross-requester data dedup (that's already fully handled elsewhere by
 * `lineNumber` + the per-origin `MuleRepository.lastPulledLineNumber` delta cursor).
 *
 * [maxRecords] is folded in too — two requests that differ only in page size are not the same
 * ask (a responder that cached an earlier, differently-capped answer for this exact key must
 * never replay it for a request now asking for a different page size). [countStatusOnly]
 * likewise — a count-status-filtered answer and a general, unfiltered one are never
 * interchangeable even for the same sinceLineNumber/maxRecords.
 */
internal fun computeRequestKey(
    pullerDeviceId: String,
    originDeviceId: String?,
    originRaceLabel: String?,
    sinceLineNumber: Long,
    maxRecords: Int? = null,
    countStatusOnly: Boolean = false,
): String =
    "$pullerDeviceId:${originDeviceId ?: "self"}:${originRaceLabel.orEmpty()}:$sinceLineNumber:${maxRecords ?: "-"}:$countStatusOnly"

/**
 * Splits [ackedOrigins] and [sinkConfirmedOrigins] across as many separate [AckPayload]s as
 * needed to keep every one of them under [maxEncodedBytes] once JSON-encoded. An
 * ack has no chunking of its own the way the (notify-based) DATA stream does, so an unbounded
 * line-number list has nowhere else to go. Each origin group's own lineNumbers can be split
 * across more than one batch if needed (flattened to individual (origin, lineNumber) entries and
 * regrouped per batch) — a single origin owing more confirmations than fit in one write is
 * exactly the large-backlog case this exists for. [sinkConfirmedOrigins] is kept bounded to a
 * genuine delta (see `PulledRecordDao.getUnrelayedSinkConfirmedLineNumbersForSource`'s own doc),
 * but a source that's been offline a while, or a mule freshly reconnecting after a large backlog
 * piled up (e.g. a 300-runner race), can still owe it more confirmations at once than fit in a
 * single write. Each resulting batch is a fully valid,
 * self-contained [AckPayload] — `PeripheralSyncService.markSynced` already applies every ack as
 * an independent, idempotent update, so sending N small acks instead of one changes nothing
 * about correctness, only how many separate GATT writes it costs. Batch sizing is done by
 * actually encoding each candidate (via [encode]) rather than guessing a safe fixed
 * entries-per-batch count, since device names have no enforced length limit (see
 * NameDeviceScreen) and are part of every batch's fixed overhead.
 *
 * [maxEncodedBytes] defaults to [MuleGattProfile.MAX_SAFE_CHUNK_SIZE_BYTES] (509) — Android
 * hard-caps a single GATT characteristic write at 512 bytes (`GATT_MAX_ATTR_LEN`; confirmed in
 * the field: a write past that throws `IllegalArgumentException`), so this is the one true
 * correctness ceiling for how big a single [AckPayload] batch is *allowed* to be. It says
 * nothing about how many over-the-air ATT packets a write of that size costs, though — that's
 * governed by whatever MTU the connection actually negotiated (REQUESTED_MTU is a request,
 * "Android doesn't guarantee it matches"), and a write whose encoded size exceeds (negotiated MTU
 * − 3) doesn't fail — it silently becomes a multi-PDU "prepared write" transaction instead
 * (`BluetoothGattServerCallback.onExecuteWrite`). TODO.md's Sony-Mule investigation traced a
 * real, 100%-reproducible "timed out acking" failure to exactly that path: an oversized ack (242
 * bytes — comfortably under this 509-byte ceiling, but over what a 247-MTU connection's single
 * PDU can carry) arrived at `PeripheralSyncService.onCharacteristicWriteRequest` as a partial
 * chunk it had no reassembly logic for, decoded as garbage, and the write's own GATT response
 * then simply never came — the central's `write()` call sat until its own MuleTuning.ACK_WRITE_TIMEOUT
 * (10s). The real fix was implementing proper prepared-write/onExecuteWrite reassembly on the
 * peripheral side (see that class's own `PendingWrite`/`onExecuteWrite` doc), not shrinking this
 * ceiling — a batch below the fixed per-payload JSON overhead (deviceId, deviceName, field names)
 * isn't achievable anyway, so artificially lowering this just fragments a large confirmation
 * backlog into needlessly many separate writes without preventing the multi-PDU path at all.
 */
internal fun ackBatches(
    deviceId: String,
    deviceName: String,
    ackedOrigins: List<AckedOrigin>,
    sinkConfirmedOrigins: List<AckedOrigin>,
    maxEncodedBytes: Int = MuleGattProfile.MAX_SAFE_CHUNK_SIZE_BYTES,
    encode: (AckPayload) -> String,
): List<AckPayload> {
    // (originDeviceId, originRaceLabel, lineNumber) — flat so batching can split across origins
    // exactly the same way it used to split across a flat uuid list, regrouped back into
    // AckedOrigin groups (preserving each origin's own first-seen order) once a batch's own
    // membership is settled.
    fun regroup(flat: List<Triple<String?, String?, Long>>): List<AckedOrigin> {
        val grouped = LinkedHashMap<Pair<String?, String?>, MutableList<Long>>()
        for ((originDeviceId, originRaceLabel, lineNumber) in flat) {
            grouped.getOrPut(originDeviceId to originRaceLabel) { mutableListOf() }.add(lineNumber)
        }
        return grouped.map { (key, lineNumbers) -> AckedOrigin(key.first, key.second, lineNumbers) }
    }
    fun chunksOf(origins: List<AckedOrigin>, toPayload: (List<AckedOrigin>) -> AckPayload): List<AckPayload> {
        val flat = origins.flatMap { o -> o.lineNumbers.map { Triple(o.originDeviceId, o.originRaceLabel, it) } }
        if (flat.isEmpty()) return emptyList()
        val batches = mutableListOf<AckPayload>()
        var current: List<Triple<String?, String?, Long>> = emptyList()
        for (entry in flat) {
            val candidate = current + entry
            if (current.isNotEmpty() && encode(toPayload(regroup(candidate))).toByteArray(Charsets.UTF_8).size > maxEncodedBytes) {
                batches += toPayload(regroup(current))
                current = listOf(entry)
            } else {
                current = candidate
            }
        }
        batches += toPayload(regroup(current))
        return batches
    }
    return chunksOf(ackedOrigins) { AckPayload(deviceId = deviceId, ackedOrigins = it, deviceName = deviceName) } +
        chunksOf(sinkConfirmedOrigins) {
            AckPayload(deviceId = deviceId, ackedOrigins = emptyList(), deviceName = deviceName, sinkConfirmedOrigins = it)
        }
}

/** The advertisement a [MulePullClient.readDeviceInfo] retry should dial: [fresh] when the caller
 *  has one, else the one just tried. Pure so the choice is testable without a BLE stack. */
internal fun selectRetryAdvertisement(current: AdvertisementDto, fresh: AdvertisementDto?): AdvertisementDto = fresh ?: current

/** True when [address] was last connected to or finished with at [lastUsedAtMillis] and that was
 *  longer than [reuseWindowMillis] ago — long enough that the link BleHardwareService keeps open for
 *  reuse (see its `disconnect`) can no longer be assumed up, and with it the address no longer
 *  assumed valid. Within the window the address is still the one a live link is on (a tick's
 *  consecutive reads/pulls reuse it in ~3ms), so it isn't spent. Never used = not spent. */
internal fun isAddressSpent(lastUsedAtMillis: Long?, nowMillis: Long, reuseWindowMillis: Long): Boolean =
    lastUsedAtMillis != null && nowMillis - lastUsedAtMillis > reuseWindowMillis

/** Returns [current] unless it [isSpent], in which case waits up to [graceMillis] (polling [fresh]
 *  every [pollMillis]) for the peer to be seen under a different, unspent address, and returns that.
 *  If none arrives, returns the last candidate anyway — a peer that doesn't rotate, or a scan that
 *  has gone quiet, must still get dialed. [nowMillis]/[sleep] are injectable so the timing is
 *  testable without real time. */
internal suspend fun awaitUnspentAdvertisement(
    current: AdvertisementDto,
    fresh: suspend () -> AdvertisementDto?,
    isSpent: (String) -> Boolean,
    graceMillis: Long,
    pollMillis: Long,
    nowMillis: () -> Long = AppClock::nowMillis,
    sleep: suspend (Long) -> Unit = { delay(it) },
): AdvertisementDto {
    var candidate = current
    if (!isSpent(candidate.address)) return candidate
    val deadline = nowMillis() + graceMillis
    while (isSpent(candidate.address) && nowMillis() < deadline) {
        sleep(pollMillis)
        candidate = fresh() ?: candidate
    }
    return candidate
}

/** What this device knows of a peer's progress beyond the vector in its DeviceInfo, which is cut
 *  at [mobile.racemaster.progress.ProgressTuning.MAX_REPORTED_AUTHORS] authors (see
 *  [mobile.racemaster.progress.peerVectorFrom]). [reported] is called with each fresh DeviceInfo
 *  and returns the peer's best-known full vector; [delivered] is told the vector the peer holds
 *  after each page that was acknowledged, so the next visit does not send those pages again. */
interface PeerProgressMemory {
    fun reported(info: DeviceInfo): ProgressVector
    fun delivered(info: DeviceInfo, vector: ProgressVector)
}
