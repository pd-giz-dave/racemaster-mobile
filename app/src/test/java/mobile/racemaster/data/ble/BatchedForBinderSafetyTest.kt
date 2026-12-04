package mobile.racemaster.data.ble

import org.junit.Assert.assertEquals
import org.junit.Test

class BatchedForBinderSafetyTest {

    @Test
    fun emptyInputProducesOneEmptyBatch() {
        // Preserves the pre-batching behavior of always making exactly one IPC call, even for a
        // zero-chunk transfer, rather than silently making none.
        assertEquals(listOf(emptyList<ByteArray>()), batchedForBinderSafety(emptyList()))
    }

    @Test
    fun aSmallTransferStaysInOneBatch() {
        val chunks = List(50) { ByteArray(509) }
        val batches = batchedForBinderSafety(chunks)
        assertEquals(1, batches.size)
        assertEquals(50, batches.single().size)
    }

    @Test
    fun aLargeTransferSplitsAcrossMultipleBatches() {
        // Mirrors a real Mule pull a long way behind: several thousand 509-byte chunks, well
        // past BINDER_SAFE_BATCH_BYTES (150_000) in one list.
        val chunkCount = 2000
        val chunks = List(chunkCount) { ByteArray(509) }
        val batches = batchedForBinderSafety(chunks)
        assertEquals(chunkCount, batches.sumOf { it.size })
        batches.forEach { batch -> assertEquals(true, batch.sumOf { it.size } <= BINDER_SAFE_BATCH_BYTES) }
        assertEquals(true, batches.size > 1)
    }

    @Test
    fun aSingleOversizedChunkIsNeverSplitItself() {
        // A chunk larger than the whole batch limit still rides alone in its own batch rather
        // than being torn apart — batching operates on the chunk list, never on chunk contents.
        val oversized = ByteArray(BINDER_SAFE_BATCH_BYTES * 2)
        val batches = batchedForBinderSafety(listOf(oversized, ByteArray(509)))
        assertEquals(2, batches.size)
        assertEquals(1, batches[0].size)
        assertEquals(oversized.size, batches[0][0].size)
    }

    @Test
    fun orderingIsPreservedAcrossBatches() {
        val chunks = (0 until 1000).map { i -> ByteArray(400) { (i % 128).toByte() } }
        val flattened = batchedForBinderSafety(chunks).flatten()
        assertEquals(chunks.size, flattened.size)
        for (i in chunks.indices) {
            assertEquals(chunks[i][0], flattened[i][0])
        }
    }
}
