package mobile.racemaster.data.ble

/** The two Kable `WriteType` values, as plain `Int`s for [IBleHardwareCommands.writeCharacteristic]/
 *  [IBleHardwareCommands.writeChunksPaced]'s `writeType` parameter — AIDL has no binding for
 *  Kable's own enum, so [BleHardwareService] maps one of these back to it. Every current
 *  [mobile.racemaster.data.mule.MulePullClient] call site uses [WITH_RESPONSE]; [WITHOUT_RESPONSE]
 *  exists for completeness/future callers. */
const val BLE_WRITE_TYPE_WITH_RESPONSE = 0
const val BLE_WRITE_TYPE_WITHOUT_RESPONSE = 1
