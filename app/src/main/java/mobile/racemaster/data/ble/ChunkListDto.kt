package mobile.racemaster.data.ble

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

/** Wraps a `List<ByteArray>` as one Parcelable, rather than passing `List<byte[]>` directly as
 *  an AIDL method parameter — AIDL's built-in `List<T>` genericity doesn't cleanly cover a
 *  primitive-array element type, while a plain `@Parcelize` class's generated `Parcel.writeList`
 *  call handles `List<ByteArray>` without issue. Used both directions: a caller hands over a
 *  whole pre-framed chunk sequence in one call (`writeChunksPaced`/`sendNotifyChunksPaced`), and
 *  a chunked collect reports back everything it received in one event (`onObserveResult`) —
 *  see [IBleHardwareCommands]/[IBleHardwareCallback]'s own docs for why those collapse to one
 *  call each rather than one per physical BLE packet. */
@Parcelize
data class ChunkListDto(val chunks: List<ByteArray>) : Parcelable
