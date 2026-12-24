package mobile.racemaster.mule

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import mobile.racemaster.ble.AdvertisementDto
import mobile.racemaster.clocksync.AppClock

/** A single physical phone Mule has seen — keyed by its stable [deviceId] once known (a
 *  phone can advertise under more than one BLE address over time, e.g. address rotation or
 *  restarting Bluetooth, so address alone isn't a reliable identity), falling back to the
 *  raw BLE address as a placeholder key before the first successful [DeviceInfo] read. Which
 *  mode screen a phone currently has open is irrelevant here and deliberately not tracked at
 *  all — from a puller's point of view a device is just "how much pending data does it have"
 *  ([unsyncedCount]), a single whole-race count regardless of Time/Bibs, since both share one
 *  lineNumber sequence (see [DeviceInfo.lastLineNumber]'s own doc). An earlier version tracked
 *  that count per currently-reported role and summed the roles for display — which
 *  double-counted the moment the same phone was later read under a *different* role while the
 *  previous role's now-stale entry was still cached (confirmed in the field: the unsynced
 *  badge for a phone that switched from Bibs to Time roughly doubled instead of just
 *  reflecting its one true outstanding count).
 *
 *  This device's own unsynced data is folded into the same list as one more entry
 *  ([isSelf] = true) rather than shown separately — it's just as much a sync candidate as
 *  anything found over BLE, and [advertisement] is null for it since there's no actual
 *  radio involved in "pulling" from yourself.
 *
 *  [lastReachableAtMillis] and [unreachable] exist so the list's colour reflects *current*
 *  reachability rather than whatever was last successfully read — without them, a device
 *  that's gone out of range still shows the stale green/red from its last successful
 *  contact. A device stays listed (marked [unreachable]) rather than disappearing on the
 *  first failure, since a single missed BLE read is common and not worth losing the entry
 *  over — it's only dropped from [MuleSyncEngine]'s map once it's been continuously
 *  unreachable for [MuleSyncEngine.Companion.UNREACHABLE_DROP_THRESHOLD].
 *
 *  [consecutiveFailures] debounces [unreachable] itself: a *single* missed read is ordinary
 *  BLE noise (two radios doing central+peripheral duty at once — this phone scanning
 *  everyone else while also advertising and running its own GATT server — routinely drops
 *  the occasional connection attempt, especially on weaker chipsets), not a sign the device
 *  actually went anywhere. Flipping straight to red on every such blip made a device that
 *  was perfectly reachable flicker red "from time to time" for no real reason (confirmed in
 *  the field, worst on budget hardware). Only a run of consecutive failures now flips the
 *  colour — see [MuleSyncEngine.Companion.UNREACHABLE_FAILURE_THRESHOLD] — while a single
 *  miss still resets [lastReachableAtMillis]'s drop-timer contribution not at all (that
 *  timer only cares about the *last success*, so a debounced blip doesn't quietly extend a
 *  device's borrowed time either). Surfaced directly on the device's own row as a running
 *  "(missed N)" suffix below the threshold, then "(unreachable)" once it's crossed (see
 *  MuleModeScreen.NearbyDevicesSection) — not a shared banner naming only one device, which
 *  was misleading whenever more than one had actually dropped out.
 *
 *  [relayedViaDeviceName] is non-null exactly for a synthetic row representing an origin known
 *  only *transitively* — data this phone doesn't have direct BLE visibility of, only reachable
 *  because some other Mule ([relayedViaDeviceName]) is currently relaying it (see
 *  [MuleSyncEngine.relayDevices]). Such a row has no [advertisement] of its own (nothing to
 *  connect to directly) and doesn't participate in the [unreachable]/[consecutiveFailures]
 *  reachability tracking above — those describe *this phone's own* BLE link to a peer, which
 *  is meaningless for an origin it's never actually connected to.
 *
 *  [isStale] marks a synthetic row built from [MuleRepository.knownDevices] rather than a live
 *  BLE scan result — a device this phone has identified before but can't currently see (see
 *  [previouslySeenDevices]). It carries no real [advertisement], no live
 *  unreachable/consecutiveFailures tracking (nothing to track — there's no current connection
 *  attempt), and [lastReachableAtMillis] means "last resolved at all" rather than "last
 *  reachable this session". Folded into the same sorted list [mobile.racemaster.mule.MuleModeScreen] renders (rather
 *  than a separate section) so a device that's gone quiet sinks toward the bottom in place,
 *  differentiated visually by its own "last seen" text instead of a race label/sync status. */
data class DiscoveredDevice(
    val deviceKey: String,
    val advertisement: AdvertisementDto?,
    val deviceId: String? = null,
    val deviceName: String = "",
    val raceLabel: String = "",
    val unsyncedCount: Int = 0,
    val isSelf: Boolean = false,
    val lastReachableAtMillis: Long = AppClock.nowMillis(),
    val consecutiveFailures: Int = 0,
    val unreachable: Boolean = false,
    val relayedViaDeviceName: String? = null,
    // Internal bookkeeping only (not rendered — relayedViaDeviceName is what the UI shows) —
    // the relaying peer's own discoveredFlow key, so pullAllVisibleDevices can tell "this relay
    // row came from a peer skipped this tick under shouldConnect's gate, carry it forward
    // unchanged" apart from "this peer was actually re-checked this tick, replace its rows with
    // whatever it reports now" without needing a display-name match (two peers could share a
    // name). See pullAllVisibleDevices' own doc.
    val relayedViaDeviceKey: String? = null,
    val isStale: Boolean = false,
    // The [DeviceInfo.lastLineNumber] this device last actually confirmed via a real GATT
    // connect — as opposed to whatever the scan-response payload currently advertises, which
    // is only ever a cheap, non-authoritative hint (see MuleGattProfile.AdvertisedIdentity's
    // own doc). Null until the very first successful read; see [shouldConnect].
    val confirmedLineNumber: Long? = null,
    // When [confirmedLineNumber] was last actually confirmed — 0 (never) until the first
    // successful read. Deliberately left untouched by a failed read (see markUnreachable) so a
    // flaky/unreachable device keeps looking "due for a real check" every tick, exactly as
    // before this whole gating mechanism existed — the optimization below only ever applies to
    // a healthy, unchanged device.
    val lastRealReadAtMillis: Long = 0L,
    // When this device's data (its own race directly, or — for a relay row — whatever it's
    // relaying) was last actually pulled — as opposed to [lastRealReadAtMillis], which also
    // bumps on a real read that found nothing new to pull. Null until the first successful
    // pull, or for a row nothing has ever been pulled from at all (self; a stale/previously-seen
    // row — see [mobile.racemaster.mule.MuleModeViewModel]'s own doc on why those aren't
    // populated). Left for [mobile.racemaster.mule.MuleModeViewModel] to fill in from
    // [mobile.racemaster.mule.PulledSourceSummary] (see [withLastPulledAtMillis]) rather
    // than tracked here directly — MuleRepository.pullFrom is this engine's own single call
    // site for every pull, direct or relayed alike, and PulledSourceSummary already reports
    // this per origin from there with no extra bookkeeping needed in this class.
    val lastPulledAtMillis: Long? = null,
    // The most recent connect-attempt failure against this device, classified by
    // [describeConnectFailure] — "timeout", "GATT error 133", etc. — shown alongside the
    // "(missed N)"/"(unreachable)" suffix on its own row (see MuleModeScreen) so a repeat field
    // occurrence is diagnosable from the phone itself rather than needing a laptop+logcat.
    // Cleared (null) the moment a read actually succeeds — see [mergeDeviceInfo] — so it never
    // shows a stale reason once the device is genuinely reachable again.
    val lastFailureReason: String? = null,
    // Rows this Mule holds from this device (and race) that no sink has confirmed yet — filled in from [PulledSourceSummary] with
    // [lastPulledAtMillis]. Zero when nothing is held, or all of it has gone upstream. See [syncStage].
    val unpushedCount: Int = 0,
)

/** Where a device stands for the Mule operator, who needs to know when to move on from a phone and when everything is upstream:
 *  [BEHIND] (red) the device still has data this Mule has not pulled, or it cannot be reached; [PULLED] (orange) everything is
 *  pulled but some has not yet gone to a sink; [PUSHED] (green) everything pulled has been confirmed by a sink (or there was
 *  nothing to take). */
enum class DeviceSyncStage { BEHIND, PULLED, PUSHED }

internal val DiscoveredDevice.syncStage: DeviceSyncStage
    get() = when {
        unreachable || unsyncedCount > 0 -> DeviceSyncStage.BEHIND
        unpushedCount > 0 -> DeviceSyncStage.PULLED
        else -> DeviceSyncStage.PUSHED
    }

// discoveredFlow (see below) only ever holds devices that came from a live BLE scan result
// (see startScan()) — the self entry is added separately, purely at uiState's final merge
// step, and is never inserted into discoveredFlow itself. So every DiscoveredDevice reached
// through discoveredFlow — the only thing every BLE-specific call site below operates on —
// is guaranteed to carry a real advertisement, unlike the nullable-in-general field.
internal val DiscoveredDevice.requiredAdvertisement: AdvertisementDto
    get() = advertisement ?: error("Expected a BLE-scanned device, got the self entry")
