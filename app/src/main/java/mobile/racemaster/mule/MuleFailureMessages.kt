package mobile.racemaster.mule

import com.juul.kable.GattRequestRejectedException
import com.juul.kable.GattStatusException
import com.juul.kable.NotConnectedException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.first

/**
 * The status message (if any) a push attempt's outcome should surface, pulled out as a pure
 * function so it's directly testable without standing up MuleSyncEngine's full BLE/HTTP
 * dependency graph. A genuinely successful automatic push is surfaced too, not just failures
 * — previously an operator watching Mule Mode passively had no way to tell a successful
 * background push had happened at all, only ever seeing a message on a manual "Force sync
 * now" tap or on failure. Still suppressed (returns null) when there was genuinely nothing new
 * (n == 0) on an automatic tick, so this doesn't spam a message every 10s tick once a device
 * is fully caught up. A manual push (auto = false) always gets a message, including "Pushed 0
 * new records" so a no-op manual tap still confirms something happened.
 */
internal fun pushResultMessage(auto: Boolean, result: Result<Int>): String? = result.fold(
    onSuccess = { n ->
        if (!auto || n > 0) "Pushed $n new record${if (n == 1) "" else "s"} to the server" else null
    },
    onFailure = { e -> "Push failed: ${e.message}" },
)

/**
 * Classifies a failed [MulePullClient.readDeviceInfo] attempt into a short, operator-facing
 * label — shown alongside the "(missed N)"/"(unreachable)" suffix on a device's own row (see
 * [DiscoveredDevice.lastFailureReason]) so a repeat field occurrence (e.g. TODO.md's "Sony phone
 * claims they are unreachable" report) is diagnosable straight from the phone, without needing
 * `adb logcat`. Distinguishes the handful of causes this app's own BLE stack actually throws
 * (see MulePullClient.connectOrEvict/readDeviceInfoOnce and Kable's own exception hierarchy) —
 * most usefully [GattStatusException]'s numeric [GattStatusException.status], which is the one
 * piece of information that could actually tell "the peripheral's response never arrived" apart
 * from "the central's own GATT stack rejected something" the next time this happens. Pulled out
 * as a pure top-level function, matching this file's own [shouldConnect]/[relevantRelayEntries]
 * precedent, so it's directly testable without any real BLE plumbing.
 *
 * [MulePhaseTimeoutException] is checked ahead of the bare [TimeoutCancellationException] case —
 * it's the phase-tagged wrapper [MulePullClient.readDeviceInfoOnce] throws for exactly this kind
 * of failure (see that class's own doc), so a device whose reads keep timing out shows *which*
 * phase (connecting vs reading, most usefully) rather than just "timeout" — confirmed live as
 * the actual next question once "timeout" alone was already field-tested (TODO.md's Sony-Mule
 * report): every attempt reported plain "timeout", never a GATT status/rejection, which alone
 * doesn't say whether the connect handshake or the read response itself is what's not
 * completing. That phase tag is what then found the actual answer live: the Sony reported
 * "timeout (acking)" specifically — connect, MTU negotiation, and the real DeviceInfo read all
 * completed, only the trailing best-effort sink-confirmation ack write was hanging, which (before
 * MulePullClient.readDeviceInfoOnce's ack loop was made best-effort) was sinking the whole
 * already-successful read and re-marking a genuinely reachable device unreachable, every single
 * reconnect for as long as anything stayed owed to it.
 */
internal fun describeConnectFailure(cause: Throwable): String = when (cause) {
    is OversizedReadException -> "DeviceInfo too large (${cause.size} > ${cause.singleReadLimit} bytes)"
    is MulePhaseTimeoutException -> "timeout (${cause.phase})"
    is TimeoutCancellationException -> "timeout"
    is GattStatusException -> "GATT error ${cause.status}"
    is NotConnectedException -> "disconnected"
    is GattRequestRejectedException -> "rejected"
    // A failure reported by the BLE subprocess reaches here as a bare IllegalStateException carrying
    // only the subprocess's own error text (MulePullClient.connectTo), so the class name says nothing
    // — "IllegalStateException" is what the Mule list showed for every one of these. Classified by
    // message instead.
    else -> describeSubprocessFailureMessage(cause.message) ?: cause::class.simpleName ?: "unknown error"
}

/** Short reason for a connect failure the BLE subprocess reported as text, or null if unrecognised.
 *  "Disconnect detected" is what Kable raises when the link drops during connect — in practice a dial
 *  to an address the peer has already rotated away from (count phones change their random address
 *  about every 40s, so a stale one is dead within moments). */
internal fun describeSubprocessFailureMessage(message: String?): String? = when {
    message == null -> null
    "Disconnect detected" in message -> "disconnected (address may be stale)"
    "subprocess not bound" in message -> "Bluetooth service restarting"
    "Timed out waiting" in message -> "timeout"
    else -> null
}

/**
 * Decides whether [device] is worth a real, expensive GATT connect+[DeviceInfo] read this
 * tick, rather than doing that unconditionally for every visible device every
 * [MuleSyncEngine.Companion.AUTO_SYNC_INTERVAL] the way this engine used to — that
 * unconditional load (a full connect+read for every peer, every tick, whether or not anything
 * had actually changed) is what the field evidence motivating this whole redesign pointed at
 * (both this app's own PeripheralSyncService and the OS Bluetooth daemon crash-restarting under
 * it). [decoded] is [device]'s scan-response identity hint (see
 * [MuleGattProfile.AdvertisedIdentity]) for *this* tick — cheap to obtain (no BLE op, pure byte
 * parsing of an already-received advertisement), and connecting is only skipped when it's both
 * present and unchanged.
 *
 * Always true (never skips) for: [force] (an explicit "do it right now" bypass, e.g.
 * [MuleSyncEngine.forceSyncNow]); a device never yet resolved ([DiscoveredDevice.deviceId] or
 * [DiscoveredDevice.confirmedLineNumber] null — nothing to compare against yet); an undecodable
 * hint (missed scan window, or a peer running an older build that predates this payload
 * entirely — fail safe by connecting, exactly this device's pre-redesign behavior); or the
 * advertised counter having advanced past what was last confirmed.
 *
 * Otherwise gated on time since the last real read, against one of two intervals:
 * [verifyIntervalMillis] normally — the periodic backstop that also covers what the advertised
 * counter alone can't (relay-manifest changes; see [MuleSyncEngine.Companion.VERIFY_INTERVAL]'s
 * own doc) — or the shorter [confirmationRelayIntervalMillis] when [pendingConfirmation] is true
 * (this device already fully pulled, but owed a sink-confirmation relay it hasn't received
 * yet). Deliberately still an *interval*, not an unconditional "always true", even for a
 * pending confirmation: in a mesh of several phones each independently pulling from (and so
 * each independently owing a relay back to) the same source, forcing a reconnect on literally
 * every tick for as long as any confirmation stayed unrelayed caused a burst of simultaneous
 * reconnects converging on the same device right when the mesh was already busiest — confirmed
 * in the field as a regression, not an improvement, over just waiting for [verifyIntervalMillis].
 *
 * Pulled out as a pure top-level function (matching [relevantRelayEntries]/[dedupRelayRows]'s
 * own precedent) so this decision is directly testable without any BLE plumbing.
 */
/**
 * [devices] with a failed visit to [key] recorded against that entry, as it is NOW. Unchanged when
 * [key] is no longer there: a visit that was in flight when a concurrent first-sighting connect
 * resolved the same phone (merging the address key away) used to write its stale snapshot back
 * under the old key, resurrecting an unresolved "Discovering…" ghost for a phone that was already
 * resolved — which the next tick then dialed again, at an address that had usually rotated away.
 */
