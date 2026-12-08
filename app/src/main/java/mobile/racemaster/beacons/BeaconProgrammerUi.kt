package mobile.racemaster.beacons

import com.juul.kable.Advertisement

/** This beacon advertises each of its configured slots as its own, separate advertisement packet
 *  (confirmed on real hardware: a device-name-slot packet with no manufacturer data interleaved
 *  with an iBeacon-slot packet that has no name — never both in the same packet) — so a single
 *  "latest advertisement" snapshot per beacon oscillates between the two rather than ever showing
 *  a complete picture. [frames] fixes that: one entry per distinct kind of advertisement seen
 *  from this beacon so far this scan, each refreshed in place as it re-appears, never dropped
 *  when a *different* kind arrives in between. Can legitimately be empty — e.g. every slot
 *  deleted/disabled, or this beacon's own identity frame hasn't arrived yet. */
data class ScannedBeaconUi(
    val advertisement: Advertisement,
    val address: String,
    val rssi: Int,
    val frames: List<ObservedAdvertFrame>,
) {
    /** Sticky once seen — the device-name frame, if any of [frames] is one, regardless of
     *  whether the *latest* packet received was that one or the iBeacon one instead. */
    val displayName: String?
        get() = frames.filterIsInstance<ObservedAdvertFrame.DeviceName>().firstOrNull()?.name
}

/** One distinct kind of advertisement this beacon has broadcast — see [ScannedBeaconUi.frames].
 *  [Unrecognized] exists so that verifying "this beacon is only transmitting iBeacon" is actually
 *  trustworthy: without it, any advertisement that's neither a name nor a decodable iBeacon frame
 *  (an Eddystone slot, say) would be silently dropped instead of showing up as a third line —
 *  making the other two look like the complete picture when they might not be. */
sealed interface ObservedAdvertFrame {
    /** Time between this frame kind's two most recent arrivals from this beacon, as a real
     *  measurement of its actual advertising interval rather than whatever value was configured —
     *  null until a second packet of this same kind has arrived this scan. See
     *  [BeaconProgrammerViewModel.recordArrivalAndEstimateInterval]. */
    val estimatedIntervalMillis: Long?

    data class DeviceName(val name: String, override val estimatedIntervalMillis: Long?) : ObservedAdvertFrame
    data class IBeacon(val beacon: DxCp27Protocol.AdvertisedIBeacon, override val estimatedIntervalMillis: Long?) : ObservedAdvertFrame
    // Keyed by subtype (UID/URL/TLM), not one shared slot — a factory-default beacon broadcasts
    // all three simultaneously, each as its own separate packet; collapsing them into one entry
    // would just recreate the original oscillation bug one level down.
    data class Eddystone(val subtype: Int, val label: String, override val estimatedIntervalMillis: Long?) : ObservedAdvertFrame

    /** A frame type recognized via [DxCp27Protocol.isUserFrameAdvertisement]/
     *  [DxCp27Protocol.isAccFrameAdvertisement] (confirmed ACC/User shapes) or
     *  [DxCp27Protocol.identityServiceFrameType]'s status-byte fallback (defensive only — see
     *  that function's own doc) — recognized as a type, but with no further fields to decode.
     *  Keyed by [frameType], same reasoning as [Eddystone]'s own `subtype` key: ACC and User are
     *  separate packets that can both be live from the same beacon at once. */
    data class OtherFrameType(val frameType: Int, val label: String, override val estimatedIntervalMillis: Long?) : ObservedAdvertFrame
    data class Unrecognized(val rawHex: String, override val estimatedIntervalMillis: Long?) : ObservedAdvertFrame

    /** A fixed display order, independent of arrival order — see [BeaconProgrammerViewModel.mergeObservedFrame]'s own doc. */
    val sortOrder: Int
        get() = when (this) {
            is DeviceName -> 0
            is IBeacon -> 1
            is Eddystone -> 2_000 + subtype
            is OtherFrameType -> 1_500 + frameType
            is Unrecognized -> Int.MAX_VALUE
        }
}

enum class ProgramOutcome { SUCCESS, FAILURE }

/** Shown next to the Program Beacon button for [BeaconProgrammerViewModel.PROGRAM_RESULT_DISPLAY_MILLIS],
 *  then self-clears — the log already records this, but it's easy to miss once the log has grown
 *  long enough to need scrolling. */
data class ProgramResultUi(val outcome: ProgramOutcome, val message: String)

data class BeaconUiState(
    val connectionPhase: BeaconConnectionPhase = BeaconConnectionPhase.IDLE,
    val connectedDeviceLabel: String? = null,
    val isScanning: Boolean = false,
    val scanResults: List<ScannedBeaconUi> = emptyList(),
    val config: BeaconConfig? = null,
    val showManualPasswordField: Boolean = false,
    val manualPasswordInput: String = "",
    val minorInput: String = "",
    val measuredPowerInput: String = "",
    val showProgramConfirm: Boolean = false,
    val showPowerOffConfirm: Boolean = false,
    val showFactoryResetConfirm: Boolean = false,
    val isBusy: Boolean = false,
    val isCalibrating: Boolean = false,
    val calibrationSampleCount: Int = 0,
    val log: List<BeaconLogEntry> = emptyList(),
    val programResult: ProgramResultUi? = null,
) {
    val minorError: String?
        get() = minorInput.takeIf { it.isNotEmpty() }?.toIntOrNull()?.let { if (it !in 0..999) "0-999 only" else null }
            ?: minorInput.takeIf { it.isNotEmpty() && it.toIntOrNull() == null }?.let { "Numbers only" }

    // Holds only a magnitude (0-90) — no sign is ever typed (see
    // BeaconProgrammerViewModel.updateMeasuredPowerInput) — the beacon's actual measured-power
    // dBm value is always this negated (0 stays 0), via measuredPowerDbm below.
    val measuredPowerError: String?
        get() = measuredPowerInput.takeIf { it.isNotEmpty() }?.toIntOrNull()?.let { if (it !in 0..90) "0-90 only" else null }
            ?: measuredPowerInput.takeIf { it.isNotEmpty() && it.toIntOrNull() == null }?.let { "Numbers only" }

    /** [measuredPowerInput]'s magnitude converted to the actual (always-non-positive) dBm value
     *  everything else in the app works with. */
    val measuredPowerDbm: Int?
        get() = measuredPowerInput.toIntOrNull()?.let { if (it == 0) 0 else -it }

    val canProgram: Boolean
        get() = connectionPhase == BeaconConnectionPhase.CONNECTED && !isBusy && !isCalibrating &&
            minorInput.isNotEmpty() && minorError == null &&
            measuredPowerInput.isNotEmpty() && measuredPowerError == null
}
