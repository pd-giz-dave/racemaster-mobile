package mobile.racemaster.data.ble

import android.os.ParcelUuid
import android.os.Parcelable
import kotlinx.parcelize.Parcelize

/** Cross-process stand-in for `com.juul.kable.Advertisement` — Kable's own concrete Android type
 *  is `internal`, built only by its own scanner, so it can't be reconstructed from raw fields
 *  delivered over AIDL from [mobile.racemaster.data.ble.BleHardwareService]. Confirmed (via a
 *  full repo-wide inventory of every call site that reads an `Advertisement`/`PlatformAdvertisement`
 *  field, see TODO.md's BLE-subprocess entry) to be a complete replacement for every field any
 *  in-scope consumer actually uses — `txPower`/`isConnectable`/`bondState`/`serviceData`/
 *  `peripheralName`/raw scan-record `bytes` are read nowhere outside the separate, out-of-scope
 *  `DxCp27Client` beacon-programmer stack, and are deliberately omitted here. */
@Parcelize
data class AdvertisementDto(
    val address: String,
    val name: String?,
    val rssi: Int,
    val uuids: List<ParcelUuid>,
    val manufacturerDataByCompanyId: Map<Int, ByteArray>,
    /** Whether the advertisement said the sender accepts connections (null when the platform did
     *  not say). Only used to explain failed dials in the BLE log: a dial to a phone whose last
     *  advertisement was non-connectable cannot succeed. */
    val isConnectable: Boolean? = null,
) : Parcelable
