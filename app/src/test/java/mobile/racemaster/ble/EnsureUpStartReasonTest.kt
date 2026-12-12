package mobile.racemaster.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class EnsureUpStartReasonTest {
    @Test
    fun `routine poll with everything up starts nothing`() {
        assertNull(ensureUpStartReason(freshActivation = false, gattServerUp = true, advertising = true))
    }

    @Test
    fun `fresh activation always rebuilds`() {
        assertNotNull(ensureUpStartReason(freshActivation = true, gattServerUp = true, advertising = true))
    }

    @Test
    fun `missing server or stopped advertiser is named`() {
        assertEquals("no GATT server", ensureUpStartReason(false, gattServerUp = false, advertising = false))
        assertEquals("not advertising", ensureUpStartReason(false, gattServerUp = true, advertising = false))
    }
}
