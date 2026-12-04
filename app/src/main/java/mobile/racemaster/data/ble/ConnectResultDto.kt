package mobile.racemaster.data.ble

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

/** Result of a composite [IBleHardwareCommands.connect] call — connect + service discovery +
 *  MTU negotiation + held-connection reuse, all performed inside
 *  [mobile.racemaster.data.ble.BleHardwareService] (mirrors today's in-process
 *  `MulePullClient.connectOrEvict`). [errorStatus]/[errorDescription] are populated only when
 *  [success] is false, for `BleConnectionLog`-style diagnostics in the main process without the
 *  main process needing to know anything about the underlying Kable/native exception type. */
@Parcelize
data class ConnectResultDto(
    val success: Boolean,
    val negotiatedMtu: Int?,
    val errorStatus: Int?,
    val errorDescription: String?,
) : Parcelable
